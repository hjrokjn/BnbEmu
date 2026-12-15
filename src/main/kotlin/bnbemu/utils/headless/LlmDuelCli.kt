package bnbemu.utils.headless

import bnbemu.data.ActiveItemKind
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.MapCatalog
import bnbemu.data.TileKind
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.model.BotHazardModel
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimMatchOutcome
import bnbemu.server.sim.SimSlotSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 供 LLM / 人工逐段步进与 1..N 个 Bot 对打的可复用无头 CLI 入口。
 *
 * 特点：
 * - 100% 确定性：基于 `(mapName, seed, botCount, dtMs)` + 历史输入序列重放恢复现场，思考期间虚拟时钟完全冻结；
 * - 支持 `1v1` / `1v3` 等多对手对战（我方 `slot=0, team=0`，敌方 `slot=1..botCount, team=1`）；
 * - 支持 `step`（单段微操）与 `plan`（短连招序列，遇危险/受困/击杀/结束自动早停）。
 */
object LlmDuelCli {

    @Serializable
    data class ActionSegment(
        val dir: String = "NONE",
        val placeBomb: Boolean = false,
        val useActiveItem: Boolean = false,
        val activeItemDir: String = "NONE",
        val ticks: Int = 1,
    )

    @Serializable
    data class DuelSession(
        val mapName: String = "Village10",
        val seed: Int = 2026,
        val botBrainId: String = "tactical",
        val botCount: Int = 1,
        val dtMs: Long = 30L,
        val segments: List<ActionSegment> = emptyList(),
    )

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            printUsage()
            return
        }
        val cmd = args[0].lowercase()
        val opts = parseOpts(args.drop(1))
        val sessionFile = File(opts["session"] ?: "logs/llm-duel.json")

        when (cmd) {
            "new" -> {
                val mapName = opts["map"] ?: "Village10"
                val seed = opts["seed"]?.toIntOrNull() ?: 2026
                val botId = opts["bot"] ?: "tactical"
                val botCount = (opts["bots"]?.toIntOrNull() ?: 1).coerceIn(1, 7)
                val dtMs = opts["dt"]?.toLongOrNull()?.coerceIn(10L, 100L) ?: 30L
                val session = DuelSession(
                    mapName = mapName,
                    seed = seed,
                    botBrainId = botId,
                    botCount = botCount,
                    dtMs = dtMs,
                )
                saveSession(sessionFile, session)
                val (sim, _) = replaySession(session)
                printState(sim, session, stopReason = "NEW_MATCH")
            }

            "show" -> {
                val session = loadSession(sessionFile)
                val (sim, _) = replaySession(session)
                printState(sim, session, stopReason = "SHOW")
            }

            "step" -> {
                val session = loadSession(sessionFile)
                val dir = parseDir((opts["dir"] ?: "NONE").uppercase())
                val placeBomb = opts["bomb"]?.toBooleanStrictOrNull()
                    ?: (opts.containsKey("bomb") && opts["bomb"] != "false")
                val useActiveItem = opts["item"]?.toBooleanStrictOrNull() ?: false
                val itemDir = parseDir((opts["item-dir"] ?: "NONE").uppercase())
                val maxTicks = (opts["ticks"]?.toIntOrNull() ?: 12).coerceIn(1, 300)
                val stopOnCell = opts["stop-on-cell"]?.toBooleanStrictOrNull() ?: true
                val stopOnBomb = opts["stop-on-bomb"]?.toBooleanStrictOrNull() ?: true

                val (sim, bots) = replaySession(session)
                if (sim.isFinished) {
                    printState(sim, session, stopReason = "ALREADY_FINISHED")
                    return
                }
                val (executedTicks, stopReason) = executeSegment(
                    sim = sim,
                    bots = bots,
                    dtMs = session.dtMs,
                    dir = dir,
                    placeBomb = placeBomb,
                    useActiveItem = useActiveItem,
                    itemDir = itemDir,
                    maxTicks = maxTicks,
                    stopOnCell = stopOnCell,
                    stopOnBomb = stopOnBomb,
                    stopOnDangerMs = 650,
                )
                val updated = session.copy(
                    segments = session.segments + ActionSegment(
                        dir = dir.name,
                        placeBomb = placeBomb,
                        useActiveItem = useActiveItem,
                        activeItemDir = itemDir.name,
                        ticks = executedTicks,
                    )
                )
                saveSession(sessionFile, updated)
                printState(sim, updated, stopReason = "$stopReason (ran $executedTicks ticks)")
            }

            "plan" -> {
                // 短连招格式：--moves "B+R:8,U:8,W:20" (B+表示本段首帧放泡，I+表示用主动道具，L/R/U/D/W + :ticks)
                val session = loadSession(sessionFile)
                val movesRaw = opts["moves"] ?: error("Missing --moves, e.g. --moves \"B+R:8,U:8\"")
                val stopOnDangerMs = (opts["danger-ms"]?.toIntOrNull() ?: 550).coerceIn(0, 3000)
                val (sim, bots) = replaySession(session)
                if (sim.isFinished) {
                    printState(sim, session, stopReason = "ALREADY_FINISHED")
                    return
                }
                val newSegs = mutableListOf<ActionSegment>()
                var totalRan = 0
                var lastReason = "PLAN_DONE"
                val tokens = movesRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                for (tok in tokens) {
                    if (sim.isFinished) break
                    var s = tok.uppercase()
                    var bomb = false
                    var item = false
                    while (true) {
                        when {
                            s.startsWith("B+") -> { bomb = true; s = s.substring(2) }
                            s.startsWith("I+") -> { item = true; s = s.substring(2) }
                            else -> break
                        }
                    }
                    val parts = s.split(':')
                    val dir = parseDir(parts[0])
                    val ticks = (parts.getOrNull(1)?.toIntOrNull() ?: 8).coerceIn(1, 200)
                    val (ran, reason) = executeSegment(
                        sim = sim,
                        bots = bots,
                        dtMs = session.dtMs,
                        dir = dir,
                        placeBomb = bomb,
                        useActiveItem = item,
                        itemDir = dir,
                        maxTicks = ticks,
                        stopOnCell = false,
                        stopOnBomb = false,
                        stopOnDangerMs = stopOnDangerMs,
                    )
                    if (ran > 0) {
                        newSegs += ActionSegment(dir = dir.name, placeBomb = bomb, useActiveItem = item, activeItemDir = dir.name, ticks = ran)
                        totalRan += ran
                    }
                    lastReason = reason
                    if (reason != "MAX_TICKS") break
                }
                val updated = session.copy(segments = session.segments + newSegs)
                saveSession(sessionFile, updated)
                printState(sim, updated, stopReason = "$lastReason (plan ran $totalRan ticks)")
            }

            else -> printUsage()
        }
    }

    private fun executeSegment(
        sim: BattleSimulation,
        bots: List<BotBrain>,
        dtMs: Long,
        dir: BotMoveDirection,
        placeBomb: Boolean,
        useActiveItem: Boolean,
        itemDir: BotMoveDirection,
        maxTicks: Int,
        stopOnCell: Boolean,
        stopOnBomb: Boolean,
        stopOnDangerMs: Int,
    ): Pair<Int, String> {
        val initSelfCell = sim.slots[0].gridRow * sim.width + sim.slots[0].gridCol
        val initSelfTrapped = sim.slots[0].isTrapped
        val initRiding = sim.slots[0].isRiding
        val initBombCount = sim.activeBombCount
        val initOppTrappedMask = oppTrappedMask(sim, bots.size)
        val initOppAliveMask = oppAliveMask(sim, bots.size)
        val hazard = BotHazardModel()
        val initDangerMs = if (stopOnDangerMs > 0 && hazard.build(sim.observationView(0))) {
            hazard.firstHitboxUnsafeMs(sim.slots[0].posX, sim.slots[0].posY, 0, stopOnDangerMs)
        } else {
            BotHazardModel.INF_TIME
        }

        var executedTicks = 0
        var stopReason = "MAX_TICKS"

        while (executedTicks < maxTicks && !sim.isFinished) {
            val onlyPlaceFirstTick = placeBomb && executedTicks == 0
            val onlyItemFirstTick = useActiveItem && executedTicks == 0
            sim.setIntent(0, dir, onlyPlaceFirstTick, onlyItemFirstTick, itemDir)

            stepBots(sim, bots)
            sim.step(dtMs)
            executedTicks++

            if (sim.isFinished) {
                stopReason = "MATCH_FINISHED"
                break
            }
            val s0 = sim.slots[0]
            val curCell = s0.gridRow * sim.width + s0.gridCol
            if (s0.isTrapped != initSelfTrapped) {
                stopReason = if (s0.isTrapped) "SELF_TRAPPED" else "SELF_RESCUED"
                break
            }
            if (oppAliveMask(sim, bots.size) != initOppAliveMask) {
                stopReason = "OPP_DIED"
                break
            }
            if (oppTrappedMask(sim, bots.size) != initOppTrappedMask) {
                stopReason = "OPP_TRAP_CHANGED"
                break
            }
            if (s0.isRiding != initRiding) {
                stopReason = if (s0.isRiding) "MOUNTED" else "DISMOUNTED"
                break
            }
            if (stopOnBomb && sim.activeBombCount > initBombCount + (if (placeBomb) 1 else 0)) {
                stopReason = "NEW_BOMB_ON_BOARD"
                break
            }
            if (stopOnDangerMs > 0 && hazard.build(sim.observationView(0))) {
                val curDanger = hazard.firstHitboxUnsafeMs(s0.posX, s0.posY, 0, stopOnDangerMs)
                if (initDangerMs == BotHazardModel.INF_TIME && curDanger != BotHazardModel.INF_TIME) {
                    stopReason = "ENTERED_DANGER_${curDanger}ms"
                    break
                }
            }
            if (stopOnCell && curCell != initSelfCell && executedTicks >= 1) {
                stopReason = "REACHED_NEW_CELL"
                break
            }
        }
        return executedTicks to stopReason
    }

    private fun stepBots(sim: BattleSimulation, bots: List<BotBrain>) {
        for (i in bots.indices) {
            val slotId = i + 1
            val botSlot = sim.slots[slotId]
            if (!botSlot.isAlive || botSlot.isRideAnimLocked(sim.nowMs) || botSlot.isSpringJumping(sim.nowMs)) continue
            if (botSlot.isTrapped && botSlot.stats.activeItemKind != ActiveItemKind.NEEDLE) continue
            sim.setIntent(slotId, bots[i].decideBattle(sim.observationView(slotId)))
        }
    }

    private fun oppTrappedMask(sim: BattleSimulation, botCount: Int): Int {
        var mask = 0
        for (i in 1..botCount) {
            if (sim.slots[i].isAlive && sim.slots[i].isTrapped) mask = mask or (1 shl i)
        }
        return mask
    }

    private fun oppAliveMask(sim: BattleSimulation, botCount: Int): Int {
        var mask = 0
        for (i in 1..botCount) {
            if (sim.slots[i].isAlive) mask = mask or (1 shl i)
        }
        return mask
    }

    private fun replaySession(session: DuelSession): Pair<BattleSimulation, List<BotBrain>> {
        val tpl = MapCatalog.byName[session.mapName]
            ?: error("Unknown map '${session.mapName}'. Example: Village10, Patrit14, Patrit10")
        val mapId = MapCatalog.refByName(session.mapName)?.mapId ?: 0
        val cfg = SimConfig(matchTimeoutMs = 90_000L, gameOverDelayMs = 0L)
        val sim = BattleSimulation(width = tpl.width, height = tpl.height, mapId = mapId, config = cfg)
        val bots = List(session.botCount) { BotBrainRegistry.create(session.botBrainId).also { it.reset() } }

        val slotSpecs = ArrayList<SimSlotSpec>(session.botCount + 1)
        slotSpecs += SimSlotSpec(slotId = 0, teamId = 0, isSimulated = true)
        for (i in 1..session.botCount) {
            slotSpecs += SimSlotSpec(slotId = i, teamId = 1, isSimulated = true)
        }

        sim.resetFromMapTemplate(
            template = tpl,
            slotSpecs = slotSpecs,
            randomSeed = session.seed,
            mapId = mapId,
            config = cfg,
            startNowMs = 0L,
        )

        for (seg in session.segments) {
            val dir = parseDir(seg.dir)
            val itemDir = parseDir(seg.activeItemDir)
            for (t in 0 until seg.ticks) {
                if (sim.isFinished) break
                val onlyPlaceFirst = seg.placeBomb && t == 0
                val onlyItemFirst = seg.useActiveItem && t == 0
                sim.setIntent(0, dir, onlyPlaceFirst, onlyItemFirst, itemDir)
                stepBots(sim, bots)
                sim.step(session.dtMs)
            }
        }
        return sim to bots
    }

    private fun printState(sim: BattleSimulation, session: DuelSession, stopReason: String) {
        val obs0 = sim.observationView(0)
        val hazard = BotHazardModel().also { it.build(obs0) }
        val totalTicks = session.segments.sumOf { it.ticks }

        val outcomeStr = when (val o = sim.outcome ?: sim.pendingOutcome) {
            is SimMatchOutcome.TeamWin -> if (o.teamId == 0) "ME_WIN" else "BOT_WIN"
            SimMatchOutcome.Draw -> "DRAW"
            null -> "RUNNING"
        }

        println("=== LLM DUEL | map=${session.mapName} seed=${session.seed} 1v${session.botCount}(${session.botBrainId}) | tick=$totalTicks (${sim.elapsedMs}ms) | status=$outcomeStr | stop=$stopReason ===")

        val s0 = sim.slots[0]
        val d0 = hazard.firstHitboxUnsafeMs(s0.posX, s0.posY, 0, 5000)
        println(
            "ME  (slot=0): alive=${s0.isAlive} trap=${s0.isTrapped} cell=(${s0.gridRow},${s0.gridCol}) pos=(${s0.posX},${s0.posY}) " +
                "spd=${s0.stats.effectiveSpeedLevel}(base=${s0.stats.speedLevel}) bomb=${sim.activeBombCountForSlot(0)}/${s0.stats.bombCapacity} pow=${s0.stats.bombPower} " +
                "item=${s0.stats.activeItemKind}(${s0.stats.activeItemCount}) ride=${s0.isRiding}(${s0.vehicleItemType}) danger=${if (d0 == BotHazardModel.INF_TIME) "SAFE" else "${d0}ms"}"
        )
        for (i in 1..session.botCount) {
            val s = sim.slots[i]
            val d = if (s.isAlive) hazard.firstHitboxUnsafeMs(s.posX, s.posY, 0, 5000) else BotHazardModel.INF_TIME
            println(
                "BOT (slot=$i): alive=${s.isAlive} trap=${s.isTrapped} cell=(${s.gridRow},${s.gridCol}) pos=(${s.posX},${s.posY}) " +
                    "spd=${s.stats.effectiveSpeedLevel} bomb=${sim.activeBombCountForSlot(i)}/${s.stats.bombCapacity} pow=${s.stats.bombPower} " +
                    "ride=${s.isRiding}(${s.vehicleItemType}) danger=${if (d == BotHazardModel.INF_TIME) "SAFE" else "${d}ms"}"
            )
        }

        val sb = StringBuilder()
        sb.append("   ")
        for (c in 0 until sim.width) sb.append(c % 10)
        sb.append('\n')
        for (r in 0 until sim.height) {
            sb.append(r.toString().padStart(2, ' ')).append(' ')
            for (c in 0 until sim.width) {
                var actorChar = '\u0000'
                if (s0.isAlive && s0.gridRow == r && s0.gridCol == c) {
                    actorChar = if (s0.isTrapped) '@' else '0'
                } else {
                    for (i in 1..session.botCount) {
                        val bs = sim.slots[i]
                        if (bs.isAlive && bs.gridRow == r && bs.gridCol == c) {
                            actorChar = if (bs.isTrapped) ('a' + i - 1) else ('0' + i)
                            break
                        }
                    }
                }
                val hasBomb = obs0.hasBombAt(r, c)
                val onFlame = obs0.flameRemainingMsAt(r, c) > 0
                val ch = when {
                    actorChar != '\u0000' -> actorChar
                    onFlame -> '*'
                    hasBomb -> 'b'
                    obs0.isMovableBox(r, c) -> 'M'
                    obs0.tileKindAt(r, c) == TileKind.WALL -> '#'
                    obs0.tileKindAt(r, c) == TileKind.BOX -> {
                        val hp = obs0.tileHpAt(r, c)
                        if (hp in 2..9) ('0' + hp) else 'B'
                    }
                    obs0.tileKindAt(r, c) == TileKind.BARBED_WIRE -> '~'
                    obs0.hasItemAt(r, c) -> 'I'
                    else -> '.'
                }
                sb.append(ch)
            }
            sb.append('\n')
        }
        print(sb.toString())

        if (obs0.bombCount > 0) {
            val bombs = (0 until obs0.bombCount).joinToString(" | ") { i ->
                "(${obs0.bombRowAt(i)},${obs0.bombColAt(i)}) own=${obs0.bombOwnerAt(i)} pow=${obs0.bombPowerAt(i)} rem=${obs0.bombRemainingMsAt(i)}ms"
            }
            println("BOMBS: $bombs")
        }

        val items = mutableListOf<String>()
        for (r in 0 until sim.height) {
            for (c in 0 until sim.width) {
                val t = obs0.itemTypeAt(r, c)
                if (t >= 0) {
                    val name = BattleAttrCatalog.itemSpec(t)?.name?.removePrefix("Item/") ?: "$t"
                    items += "($r,$c):$name($t)"
                }
            }
        }
        if (items.isNotEmpty()) {
            println("ITEMS: ${items.joinToString(" | ")}")
        }
    }

    private fun parseDir(s: String): BotMoveDirection = when (s) {
        "LEFT", "L", "0" -> BotMoveDirection.LEFT
        "UP", "U", "1" -> BotMoveDirection.UP
        "RIGHT", "R", "2" -> BotMoveDirection.RIGHT
        "DOWN", "D", "3" -> BotMoveDirection.DOWN
        else -> BotMoveDirection.NONE
    }

    private fun parseOpts(args: List<String>): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a.startsWith("--")) {
                val k = a.substring(2).lowercase()
                val v = if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
                    i++
                    args[i]
                } else {
                    "true"
                }
                map[k] = v
            }
            i++
        }
        return map
    }

    private fun saveSession(file: File, session: DuelSession) {
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(session))
    }

    private fun loadSession(file: File): DuelSession {
        require(file.exists()) { "Session file not found: ${file.path}. Run 'new' first." }
        return json.decodeFromString(file.readText())
    }

    private fun printUsage() {
        println(
            """
            Usage:
              LlmDuelCli new --map <Patrit10|Village10|Patrit14> [--bots 1..7] [--seed 2026] [--bot tactical] [--session logs/llm-duel.json]
              LlmDuelCli step --dir <NONE|LEFT|UP|RIGHT|DOWN> [--bomb true|false] [--ticks 12] [--stop-on-cell true|false] [--session logs/llm-duel.json]
              LlmDuelCli plan --moves "B+R:8,U:8,W:20" [--danger-ms 550] [--session logs/llm-duel.json]
              LlmDuelCli show [--session logs/llm-duel.json]
            """.trimIndent()
        )
    }
}
