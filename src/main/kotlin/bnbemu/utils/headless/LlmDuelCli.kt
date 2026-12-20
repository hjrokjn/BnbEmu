package bnbemu.utils.headless

import bnbemu.data.ActiveItemKind
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.MapCatalog
import bnbemu.data.TileKind
import bnbemu.domain.CharacterType
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.model.BotHazardModel
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimKinematicCursor
import bnbemu.server.sim.SimMatchOutcome
import bnbemu.server.sim.SimSlotSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.abs
import kotlin.math.max

/**
 * 供 LLM / 人工逐段步进与 1..N 个 Bot 对打的可复用无头 CLI 入口。
 *
 * 特点：
 * - 100% 确定性：基于 `(mapName, seed, botCount, dtMs)` + 历史输入序列重放恢复现场，思考期间虚拟时钟完全冻结；
 * - 支持 `1v1` / `1v3` 等多对手对战（我方 `slot=0, team=0`，敌方 `slot=1..botCount, team=1`）；
 * - 支持 `step`（单段微操）、`plan`（连招序列：格步 `R@1`、归心 `ALIGN`、独立道具方向 `I(U)+L:6`、
 *   原子推箱 `PUSH:R`、受控半身避险 `DODGE`、等火消 `W@CLEAR:R`、等硬直解 `W@UNLOCK`）以及快捷子命令 `align` / `push` / `dodge`；
 * - 所有高级原语均自动展开为标准 [ActionSegment] 序列，与 `DuelSession` JSON 及 `DuelReplayDriver` 100% 兼容。
 */
object LlmDuelCli {

    val DEFAULT_PLAYER_BOMBER_ID: Int = CharacterType.Sue.value
    val DEFAULT_BOT_BOMBER_ID: Int = CharacterType.PoshEvie.value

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
        val seed: Int = 1001,
        val botBrainId: String = "tactical",
        val botCount: Int = 1,
        val dtMs: Long = 30L,
        val playerBomberId: Int = DEFAULT_PLAYER_BOMBER_ID,
        val botBomberId: Int = DEFAULT_BOT_BOMBER_ID,
        val segments: List<ActionSegment> = emptyList(),
    )

    /** 采集单段执行期间的关键对局事件，供输出末尾打印单行 `EVENTS:` 摘要。 */
    private class SegmentEventLog : BattleEventSink {
        val events = mutableListOf<String>()

        private fun slotTag(slotId: Int): String = if (slotId == 0) "ME" else "BOT$slotId"

        private fun dirTag(dirIndex: Int): String = when (dirIndex) {
            0 -> "L"
            1 -> "U"
            2 -> "R"
            3 -> "D"
            else -> "?"
        }

        override fun onActorThrewDart(
            slotId: Int,
            startX: Int,
            startY: Int,
            dirIndex: Int,
            rangePx: Int,
            targetBombId: Int,
            delayMs: Int,
        ) {
            val hit = if (targetBombId >= 0) "->hitBomb(${delayMs}ms)" else ""
            events += "${slotTag(slotId)} DART(${dirTag(dirIndex)})$hit"
        }

        override fun onActorTrapped(slotId: Int, posX: Int, posY: Int, attackerSlotId: Int) {
            val by = when {
                attackerSlotId == slotId -> "(self)"
                attackerSlotId >= 0 -> " by ${slotTag(attackerSlotId)}"
                else -> ""
            }
            events += "${slotTag(slotId)} trapped$by"
        }

        override fun onActorDied(slotId: Int, killerSlotId: Int) {
            val by = if (killerSlotId >= 0 && killerSlotId != slotId) " by ${slotTag(killerSlotId)}" else ""
            events += "${slotTag(slotId)} died$by"
        }

        override fun onActorRescued(slotId: Int, saverSlotId: Int, posX: Int, posY: Int) {
            events += "${slotTag(slotId)} rescued by ${slotTag(saverSlotId)}"
        }

        override fun onActorUsedNeedle(slotId: Int, posX: Int, posY: Int) {
            events += "${slotTag(slotId)} used NEEDLE"
        }

        override fun onActorDismounted(slotId: Int, posX: Int, posY: Int) {
            events += "${slotTag(slotId)} dismounted"
        }

        override fun onActorSpringJumped(
            slotId: Int,
            fromX: Int,
            fromY: Int,
            dstRow: Int,
            dstCol: Int,
            jumpCount: Int,
            dirIndex: Int,
        ) {
            events += "${slotTag(slotId)} spring->($dstRow,$dstCol)"
        }

        override fun onActorShieldActivated(slotId: Int, durationMs: Long) {
            events += "${slotTag(slotId)} SHIELD(${durationMs}ms)"
        }

        override fun onActorShieldBroken(slotId: Int, remainingMs: Long) {
            events += "${slotTag(slotId)} shieldBroken"
        }

        override fun onItemPicked(slotId: Int, row: Int, col: Int, itemSeq: Int, itemType: Int) {
            val name = BattleAttrCatalog.itemSpec(itemType)?.name?.removePrefix("Item/") ?: "$itemType"
            events += "${slotTag(slotId)} picked $name"
        }

        override fun onBoxPushed(slotId: Int, boxSeq: Int, fromRow: Int, fromCol: Int, toRow: Int, toCol: Int) {
            events += "${slotTag(slotId)} pushed($fromRow,$fromCol)->($toRow,$toCol)"
        }
    }

    /** 将逐帧原子动作自动合并为紧凑的 [ActionSegment] 列表，保持与 [DuelReplayDriver] 100% 逐 tick 等价。 */
    private class SegmentRecorder {
        val segments = mutableListOf<ActionSegment>()
        val eventLog = SegmentEventLog()
        var totalTicks: Int = 0
            private set

        fun record(
            dir: BotMoveDirection,
            placeBomb: Boolean = false,
            useActiveItem: Boolean = false,
            activeItemDir: BotMoveDirection = BotMoveDirection.NONE,
        ) {
            totalTicks++
            val dirName = dir.name
            val itemDirName = if (useActiveItem) activeItemDir.name else "NONE"
            val last = segments.lastOrNull()
            if (last != null && !placeBomb && !useActiveItem && last.dir == dirName) {
                segments[segments.lastIndex] = last.copy(ticks = last.ticks + 1)
            } else {
                segments += ActionSegment(
                    dir = dirName,
                    placeBomb = placeBomb,
                    useActiveItem = useActiveItem,
                    activeItemDir = itemDirName,
                    ticks = 1,
                )
            }
        }
    }

    private data class EventSnapshot(
        val initSelfTrapped: Boolean,
        val initRiding: Boolean,
        val initLocked: Boolean,
        val initBombCount: Int,
        val initOppTrappedMask: Int,
        val initOppAliveMask: Int,
        var prevDangerMs: Int,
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
                val seed = opts["seed"]?.toIntOrNull() ?: 1001
                val botId = opts["bot"] ?: "tactical"
                val botCount = (opts["bots"]?.toIntOrNull() ?: 1).coerceIn(1, 7)
                val dtMs = opts["dt"]?.toLongOrNull()?.coerceIn(10L, 100L) ?: 30L
                val playerBomberId = parseBomberId(opts["player-bomber"], DEFAULT_PLAYER_BOMBER_ID)
                val botBomberId = parseBomberId(opts["bot-bomber"], DEFAULT_BOT_BOMBER_ID)
                val session = DuelSession(
                    mapName = mapName,
                    seed = seed,
                    botBrainId = botId,
                    botCount = botCount,
                    dtMs = dtMs,
                    playerBomberId = playerBomberId,
                    botBomberId = botBomberId,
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
                val placeBomb = parseBoolFlag(opts, "bomb", default = false)
                val useActiveItem = parseBoolFlag(opts, "item", default = false)
                val itemDir = parseDir((opts["item-dir"] ?: "NONE").uppercase())
                val maxTicks = (opts["ticks"]?.toIntOrNull() ?: 16).coerceIn(1, 300)
                val hasStopOnCell = opts.containsKey("stop-on-cell")
                val hasStopOnCenter = opts.containsKey("stop-on-center")
                val stopOnCellExplicit = opts["stop-on-cell"]?.toBooleanStrictOrNull()
                val stopOnCenter = when {
                    hasStopOnCenter -> opts["stop-on-center"]?.toBooleanStrictOrNull() ?: true
                    hasStopOnCell && stopOnCellExplicit == false -> false
                    hasStopOnCell && stopOnCellExplicit == true -> false
                    else -> true // 默认走到新格格心再停，避免停在垂直假安全带
                }
                val stopOnCell = if (stopOnCenter) false else (stopOnCellExplicit ?: false)
                val stopOnBomb = opts["stop-on-bomb"]?.toBooleanStrictOrNull() ?: true
                val stopOnDangerMs = (opts["danger-ms"]?.toIntOrNull() ?: 650).coerceIn(0, 5000)

                val (sim, bots) = replaySession(session)
                if (sim.isFinished) {
                    printState(sim, session, stopReason = "ALREADY_FINISHED")
                    return
                }
                val rec = SegmentRecorder()
                val stopReason = executeSegment(
                    sim = sim,
                    bots = bots,
                    dtMs = session.dtMs,
                    dir = dir,
                    placeBomb = placeBomb,
                    useActiveItem = useActiveItem,
                    itemDir = itemDir,
                    maxTicks = maxTicks,
                    stopOnCell = stopOnCell,
                    stopOnCenter = stopOnCenter,
                    stopOnBomb = stopOnBomb,
                    stopOnDangerMs = stopOnDangerMs,
                    recorder = rec,
                )
                val updated = session.copy(segments = session.segments + rec.segments)
                saveSession(sessionFile, updated)
                printState(sim, updated, stopReason = "$stopReason (ran ${rec.totalTicks} ticks)", events = rec.eventLog.events)
            }

            "align" -> {
                val session = loadSession(sessionFile)
                val stopOnDangerMs = (opts["danger-ms"]?.toIntOrNull() ?: 650).coerceIn(0, 5000)
                val stopOnBomb = opts["stop-on-bomb"]?.toBooleanStrictOrNull() ?: true
                val (sim, bots) = replaySession(session)
                if (sim.isFinished) {
                    printState(sim, session, stopReason = "ALREADY_FINISHED")
                    return
                }
                val rec = SegmentRecorder()
                val reason = executeAlign(
                    sim = sim,
                    bots = bots,
                    dtMs = session.dtMs,
                    placeBomb = parseBoolFlag(opts, "bomb", default = false),
                    useActiveItem = parseBoolFlag(opts, "item", default = false),
                    itemDir = parseDir((opts["item-dir"] ?: "NONE").uppercase()),
                    stopOnBomb = stopOnBomb,
                    stopOnDangerMs = stopOnDangerMs,
                    recorder = rec,
                )
                val updated = session.copy(segments = session.segments + rec.segments)
                saveSession(sessionFile, updated)
                printState(sim, updated, stopReason = "$reason (ran ${rec.totalTicks} ticks)", events = rec.eventLog.events)
            }

            "push" -> {
                val session = loadSession(sessionFile)
                val dir = parseDir((opts["dir"] ?: error("Missing --dir <LEFT|UP|RIGHT|DOWN>")).uppercase())
                val stopOnDangerMs = (opts["danger-ms"]?.toIntOrNull() ?: 650).coerceIn(0, 5000)
                val stopOnBomb = opts["stop-on-bomb"]?.toBooleanStrictOrNull() ?: true
                val (sim, bots) = replaySession(session)
                if (sim.isFinished) {
                    printState(sim, session, stopReason = "ALREADY_FINISHED")
                    return
                }
                val rec = SegmentRecorder()
                val reason = executePushBox(
                    sim = sim,
                    bots = bots,
                    dtMs = session.dtMs,
                    dir = dir,
                    stopOnBomb = stopOnBomb,
                    stopOnDangerMs = stopOnDangerMs,
                    recorder = rec,
                )
                val updated = session.copy(segments = session.segments + rec.segments)
                saveSession(sessionFile, updated)
                printState(sim, updated, stopReason = "$reason (ran ${rec.totalTicks} ticks)", events = rec.eventLog.events)
            }

            "dodge" -> {
                val session = loadSession(sessionFile)
                val maxTicks = (opts["ticks"]?.toIntOrNull() ?: 6).coerceIn(1, 12)
                val (sim, bots) = replaySession(session)
                if (sim.isFinished) {
                    printState(sim, session, stopReason = "ALREADY_FINISHED")
                    return
                }
                val rec = SegmentRecorder()
                val reason = executeHalfBodyDodge(
                    sim = sim,
                    bots = bots,
                    dtMs = session.dtMs,
                    maxDodgeTicks = maxTicks,
                    recorder = rec,
                )
                val updated = session.copy(segments = session.segments + rec.segments)
                saveSession(sessionFile, updated)
                printState(sim, updated, stopReason = "$reason (ran ${rec.totalTicks} ticks)", events = rec.eventLog.events)
            }

            "plan" -> {
                // 支持语法：
                // - 固定 tick：B+R:8, U:6, W:12, I(U)+L:6, I+R:4
                // - 格步自动归心：B+R@1, U@2, I(U)+L@1
                // - 原子微操：ALIGN, PUSH:R, DODGE[:6], W@CLEAR:R[:80], W@UNLOCK[:60]
                val session = loadSession(sessionFile)
                val movesRaw = opts["moves"] ?: error("Missing --moves, e.g. --moves \"B+R@1,U@1\"")
                val stopOnDangerMs = (opts["danger-ms"]?.toIntOrNull() ?: 550).coerceIn(0, 5000)
                val stopOnBomb = opts["stop-on-bomb"]?.toBooleanStrictOrNull() ?: true
                val (sim, bots) = replaySession(session)
                if (sim.isFinished) {
                    printState(sim, session, stopReason = "ALREADY_FINISHED")
                    return
                }
                val rec = SegmentRecorder()
                var lastReason = "PLAN_DONE"
                val tokens = movesRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                for (tok in tokens) {
                    if (sim.isFinished) break
                    val (reason, completedNormally) = executePlanToken(
                        rawToken = tok,
                        sim = sim,
                        bots = bots,
                        dtMs = session.dtMs,
                        stopOnBomb = stopOnBomb,
                        stopOnDangerMs = stopOnDangerMs,
                        recorder = rec,
                    )
                    lastReason = reason
                    if (!completedNormally) break
                }
                val updated = session.copy(segments = session.segments + rec.segments)
                saveSession(sessionFile, updated)
                printState(sim, updated, stopReason = "$lastReason (plan ran ${rec.totalTicks} ticks)", events = rec.eventLog.events)
            }

            else -> printUsage()
        }
    }

    /**
     * 解析并执行单个 `plan` token。
     * @return `(stopReason, completedNormally)`：`completedNormally == true` 时继续执行后续 token。
     */
    private fun executePlanToken(
        rawToken: String,
        sim: BattleSimulation,
        bots: List<BotBrain>,
        dtMs: Long,
        stopOnBomb: Boolean,
        stopOnDangerMs: Int,
        recorder: SegmentRecorder,
    ): Pair<String, Boolean> {
        var s = rawToken.trim().uppercase()
        var bomb = false
        var item = false
        var explicitItemDir: BotMoveDirection? = null

        while (true) {
            when {
                s.startsWith("B+") -> {
                    bomb = true
                    s = s.substring(2)
                }
                s.startsWith("I(") -> {
                    val closeIdx = s.indexOf(')')
                    require(closeIdx > 2) { "Invalid item prefix in token '$rawToken', expected I(DIR)+..." }
                    item = true
                    explicitItemDir = parseDir(s.substring(2, closeIdx))
                    s = s.substring(closeIdx + 1)
                    if (s.startsWith("+")) {
                        s = s.substring(1)
                    } else if (s.isEmpty() || s.startsWith(":")) {
                        // 允许单独写 I(U) 或 I(U):1
                        s = "W$s"
                    }
                }
                s.startsWith("I+") -> {
                    item = true
                    s = s.substring(2)
                }
                else -> break
            }
        }

        // 1) ALIGN
        if (s == "ALIGN") {
            val reason = executeAlign(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                placeBomb = bomb,
                useActiveItem = item,
                itemDir = explicitItemDir ?: BotMoveDirection.NONE,
                stopOnBomb = stopOnBomb,
                stopOnDangerMs = stopOnDangerMs,
                recorder = recorder,
            )
            return reason to (reason == "ALIGNED")
        }

        // 2) PUSH:<DIR>
        if (s.startsWith("PUSH:")) {
            val dir = parseDir(s.substring(5))
            val reason = executePushBox(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                dir = dir,
                stopOnBomb = stopOnBomb,
                stopOnDangerMs = stopOnDangerMs,
                recorder = recorder,
            )
            return reason to (reason == "PUSH_DONE")
        }

        // 3) DODGE[:maxTicks]
        if (s == "DODGE" || s.startsWith("DODGE:")) {
            val maxTicks = s.substringAfter(':', "").toIntOrNull()?.coerceIn(1, 12) ?: 6
            val reason = executeHalfBodyDodge(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                maxDodgeTicks = maxTicks,
                recorder = recorder,
            )
            return reason to (reason == "DODGE_SAFE" || reason == "ALREADY_SAFE")
        }

        // 4) W@CLEAR[:DIR[:maxTicks]]
        if (s == "W@CLEAR" || s.startsWith("W@CLEAR:")) {
            val rest = s.removePrefix("W@CLEAR").removePrefix(":")
            val parts = if (rest.isEmpty()) emptyList() else rest.split(':')
            val watchDir = parts.getOrNull(0)?.let { parseDir(it) } ?: BotMoveDirection.NONE
            val maxTicks = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 200) ?: 100
            val reason = executeWaitClear(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                watchDir = watchDir,
                placeBomb = bomb,
                useActiveItem = item,
                itemDir = explicitItemDir ?: watchDir,
                maxTicks = maxTicks,
                stopOnBomb = stopOnBomb,
                stopOnDangerMs = stopOnDangerMs,
                recorder = recorder,
            )
            return reason to (reason == "CELL_CLEARED")
        }

        // 5) W@UNLOCK[:maxTicks]
        if (s == "W@UNLOCK" || s.startsWith("W@UNLOCK:")) {
            val maxTicks = s.substringAfter(':', "").toIntOrNull()?.coerceIn(1, 200) ?: 60
            val reason = executeWaitUnlock(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                maxTicks = maxTicks,
                stopOnBomb = stopOnBomb,
                stopOnDangerMs = stopOnDangerMs,
                recorder = recorder,
            )
            return reason to (reason == "UNLOCKED" || reason == "ALREADY_UNLOCKED")
        }

        // 6) 格步自动归心：<DIR>@<N>（如 R@1, U@2）
        if ('@' in s) {
            val parts = s.split('@')
            val dir = parseDir(parts[0])
            val cells = (parts.getOrNull(1)?.toIntOrNull() ?: 1).coerceIn(1, 15)
            val reason = executeGridSteps(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                dir = dir,
                cells = cells,
                placeBomb = bomb,
                useActiveItem = item,
                itemDir = explicitItemDir ?: dir,
                stopOnBomb = stopOnBomb,
                stopOnDangerMs = stopOnDangerMs,
                recorder = recorder,
            )
            return reason to (reason == "REACHED_GRID_TARGET")
        }

        // 7) 常规固定 tick：<DIR>[:ticks]
        val parts = s.split(':')
        val dir = parseDir(parts[0])
        val ticks = (parts.getOrNull(1)?.toIntOrNull() ?: 8).coerceIn(1, 200)
        val reason = executeSegment(
            sim = sim,
            bots = bots,
            dtMs = dtMs,
            dir = dir,
            placeBomb = bomb,
            useActiveItem = item,
            itemDir = explicitItemDir ?: dir,
            maxTicks = ticks,
            stopOnCell = false,
            stopOnCenter = false,
            stopOnBomb = stopOnBomb,
            stopOnDangerMs = stopOnDangerMs,
            recorder = recorder,
        )
        return reason to (reason == "MAX_TICKS")
    }

    // ========================================================================
    // 原子执行器与早停逻辑
    // ========================================================================

    private fun captureSnapshot(
        sim: BattleSimulation,
        botCount: Int,
        hazard: BotHazardModel,
        stopOnDangerMs: Int,
    ): EventSnapshot {
        val s0 = sim.slots[0]
        val obs0 = sim.observationView(0)
        val invulnEnd = obs0.slotInvulnRemainingMs(0).toInt()
        val initDanger = if (stopOnDangerMs > 0 && hazard.build(obs0)) {
            hazard.firstHitboxUnsafeMs(s0.posX, s0.posY, invulnEnd, 5000)
        } else {
            BotHazardModel.INF_TIME
        }
        return EventSnapshot(
            initSelfTrapped = s0.isTrapped,
            initRiding = s0.isRiding,
            initLocked = obs0.slotRideAnimLockRemainingMs(0) > 0L || obs0.slotIsSpringJumping(0),
            initBombCount = sim.activeBombCount,
            initOppTrappedMask = oppTrappedMask(sim, botCount),
            initOppAliveMask = oppAliveMask(sim, botCount),
            prevDangerMs = initDanger,
        )
    }

    /** 执行单帧仿真并检查全局中断事件（死亡/受困/骑乘/解锁/新泡/更紧迫危险）。 */
    private fun stepAndCheckEvents(
        sim: BattleSimulation,
        bots: List<BotBrain>,
        dtMs: Long,
        dir: BotMoveDirection,
        placeBomb: Boolean,
        useActiveItem: Boolean,
        itemDir: BotMoveDirection,
        placedBombInAction: Boolean,
        stopOnBomb: Boolean,
        stopOnDangerMs: Int,
        hazard: BotHazardModel,
        snap: EventSnapshot,
        recorder: SegmentRecorder,
    ): String? {
        sim.setIntent(0, dir, placeBomb, useActiveItem, itemDir)
        stepBots(sim, bots)
        sim.step(dtMs, recorder.eventLog)
        recorder.record(dir, placeBomb, useActiveItem, itemDir)

        if (sim.isFinished) return "MATCH_FINISHED"
        val s0 = sim.slots[0]
        val obs0 = sim.observationView(0)
        if (s0.isTrapped != snap.initSelfTrapped) {
            return if (s0.isTrapped) "SELF_TRAPPED" else "SELF_RESCUED"
        }
        if (oppAliveMask(sim, bots.size) != snap.initOppAliveMask) return "OPP_DIED"
        if (oppTrappedMask(sim, bots.size) != snap.initOppTrappedMask) return "OPP_TRAP_CHANGED"
        if (s0.isRiding != snap.initRiding) {
            return if (s0.isRiding) "MOUNTED" else "DISMOUNTED"
        }
        val curLocked = obs0.slotRideAnimLockRemainingMs(0) > 0L || obs0.slotIsSpringJumping(0)
        if (snap.initLocked && !curLocked) return "UNLOCKED"

        if (stopOnBomb && sim.activeBombCount > snap.initBombCount + (if (placedBombInAction) 1 else 0)) {
            return "NEW_BOMB_ON_BOARD"
        }

        if (stopOnDangerMs > 0 && hazard.build(obs0)) {
            val invulnEnd = obs0.slotInvulnRemainingMs(0).toInt()
            val curDanger = hazard.firstHitboxUnsafeMs(s0.posX, s0.posY, invulnEnd, 5000)
            val steppedIntoActiveFlame = curDanger == 0 && invulnEnd <= 0
            val enteredFromSafe = snap.prevDangerMs == BotHazardModel.INF_TIME && curDanger <= stopOnDangerMs
            val steppedIntoEarlierHazard = snap.prevDangerMs != BotHazardModel.INF_TIME &&
                curDanger <= stopOnDangerMs &&
                curDanger + dtMs.toInt() + 100 < snap.prevDangerMs
            snap.prevDangerMs = curDanger
            if (steppedIntoActiveFlame || enteredFromSafe || steppedIntoEarlierHazard) {
                return "ENTERED_DANGER_${curDanger}ms"
            }
        }
        return null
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
        stopOnCenter: Boolean,
        stopOnBomb: Boolean,
        stopOnDangerMs: Int,
        recorder: SegmentRecorder,
    ): String {
        val s0 = sim.slots[0]
        val initSelfCell = s0.gridRow * sim.width + s0.gridCol
        val hazard = BotHazardModel()
        val snap = captureSnapshot(sim, bots.size, hazard, stopOnDangerMs)

        var executedTicks = 0
        var enteredNewCell = false
        var newCellTargetX = 0
        var newCellTargetY = 0

        while (executedTicks < maxTicks && !sim.isFinished) {
            val onlyPlaceFirst = placeBomb && executedTicks == 0
            val onlyItemFirst = useActiveItem && executedTicks == 0
            val prevX = s0.posX
            val prevY = s0.posY

            val interrupt = stepAndCheckEvents(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                dir = dir,
                placeBomb = onlyPlaceFirst,
                useActiveItem = onlyItemFirst,
                itemDir = itemDir,
                placedBombInAction = placeBomb,
                stopOnBomb = stopOnBomb,
                stopOnDangerMs = stopOnDangerMs,
                hazard = hazard,
                snap = snap,
                recorder = recorder,
            )
            executedTicks++
            if (interrupt != null) return interrupt

            val curCell = s0.gridRow * sim.width + s0.gridCol
            if (stopOnCell && curCell != initSelfCell) {
                return "REACHED_NEW_CELL"
            }
            if (stopOnCenter && dir != BotMoveDirection.NONE) {
                if (!enteredNewCell && curCell != initSelfCell) {
                    enteredNewCell = true
                    newCellTargetX = BotHazardModel.cellCenterX(s0.gridCol)
                    newCellTargetY = BotHazardModel.cellCenterY(s0.gridRow)
                }
                if (enteredNewCell) {
                    if (isAtOrBestCenterOnAxis(sim, s0.posX, s0.posY, newCellTargetX, newCellTargetY, dir, dtMs)) {
                        return "REACHED_CELL_CENTER"
                    }
                    if (s0.posX == prevX && s0.posY == prevY) {
                        return "BLOCKED"
                    }
                }
            }
        }
        return "MAX_TICKS"
    }

    /** 格步自动归心：先将正交轴收敛到当前格心轨道，再沿主方向走到目标格的格心停下。 */
    private fun executeGridSteps(
        sim: BattleSimulation,
        bots: List<BotBrain>,
        dtMs: Long,
        dir: BotMoveDirection,
        cells: Int,
        placeBomb: Boolean,
        useActiveItem: Boolean,
        itemDir: BotMoveDirection,
        stopOnBomb: Boolean,
        stopOnDangerMs: Int,
        recorder: SegmentRecorder,
    ): String {
        if (dir == BotMoveDirection.NONE) return "REACHED_GRID_TARGET"
        val s0 = sim.slots[0]
        val startRow = s0.gridRow
        val startCol = s0.gridCol
        val targetRow = (startRow + dir.dy * cells).coerceIn(0, sim.height - 1)
        val targetCol = (startCol + dir.dx * cells).coerceIn(0, sim.width - 1)
        val targetX = BotHazardModel.cellCenterX(targetCol)
        val targetY = BotHazardModel.cellCenterY(targetRow)

        val hazard = BotHazardModel()
        val snap = captureSnapshot(sim, bots.size, hazard, stopOnDangerMs)
        var bombPending = placeBomb
        var itemPending = useActiveItem
        val maxTicks = (cells * 20 + 16).coerceAtMost(240)
        var ticks = 0
        var stalledTicks = 0

        while (ticks < maxTicks && !sim.isFinished) {
            val curRow = s0.gridRow
            val curCol = s0.gridCol
            val railX = BotHazardModel.cellCenterX(curCol)
            val railY = BotHazardModel.cellCenterY(curRow)

            // 1) 正交轴先归心（Center-Rail Invariant，杜绝跨轴时滑入垂直假安全带）
            val stepDir: BotMoveDirection = if (dir.dx != 0) {
                val dyToRail = railY - s0.posY
                val alignDir = if (dyToRail < 0) BotMoveDirection.UP else if (dyToRail > 0) BotMoveDirection.DOWN else BotMoveDirection.NONE
                if (alignDir != BotMoveDirection.NONE && wouldStepGetCloserOnAxis(sim, alignDir, railX, railY, dtMs)) {
                    alignDir
                } else {
                    if (isAtOrBestCenterOnAxis(sim, s0.posX, s0.posY, targetX, targetY, dir, dtMs)) {
                        return "REACHED_GRID_TARGET"
                    }
                    dir
                }
            } else {
                val dxToRail = railX - s0.posX
                val alignDir = if (dxToRail < 0) BotMoveDirection.LEFT else if (dxToRail > 0) BotMoveDirection.RIGHT else BotMoveDirection.NONE
                if (alignDir != BotMoveDirection.NONE && wouldStepGetCloserOnAxis(sim, alignDir, railX, railY, dtMs)) {
                    alignDir
                } else {
                    if (isAtOrBestCenterOnAxis(sim, s0.posX, s0.posY, targetX, targetY, dir, dtMs)) {
                        return "REACHED_GRID_TARGET"
                    }
                    dir
                }
            }

            val prevX = s0.posX
            val prevY = s0.posY
            val interrupt = stepAndCheckEvents(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                dir = stepDir,
                placeBomb = bombPending,
                useActiveItem = itemPending,
                itemDir = itemDir,
                placedBombInAction = placeBomb,
                stopOnBomb = stopOnBomb,
                stopOnDangerMs = stopOnDangerMs,
                hazard = hazard,
                snap = snap,
                recorder = recorder,
            )
            bombPending = false
            itemPending = false
            ticks++
            if (interrupt != null) return interrupt

            if (s0.posX == prevX && s0.posY == prevY) {
                stalledTicks++
                if (stalledTicks >= 2) return "BLOCKED"
            } else {
                stalledTicks = 0
            }

            if (stepDir == dir && isAtOrBestCenterOnAxis(sim, s0.posX, s0.posY, targetX, targetY, dir, dtMs)) {
                return "REACHED_GRID_TARGET"
            }
        }
        return "MAX_TICKS"
    }

    /** 将角色对齐到当前格格心 `(40c, 40r+39)`。 */
    private fun executeAlign(
        sim: BattleSimulation,
        bots: List<BotBrain>,
        dtMs: Long,
        placeBomb: Boolean,
        useActiveItem: Boolean,
        itemDir: BotMoveDirection,
        stopOnBomb: Boolean,
        stopOnDangerMs: Int,
        recorder: SegmentRecorder,
    ): String {
        val s0 = sim.slots[0]
        val cx = BotHazardModel.cellCenterX(s0.gridCol)
        val cy = BotHazardModel.cellCenterY(s0.gridRow)
        val hazard = BotHazardModel()
        val snap = captureSnapshot(sim, bots.size, hazard, stopOnDangerMs)
        var bombPending = placeBomb
        var itemPending = useActiveItem

        for (t in 0 until 20) {
            if (sim.isFinished) return "MATCH_FINISHED"
            val dx = cx - s0.posX
            val dy = cy - s0.posY
            val dirX = if (dx < 0) BotMoveDirection.LEFT else if (dx > 0) BotMoveDirection.RIGHT else BotMoveDirection.NONE
            val dirY = if (dy < 0) BotMoveDirection.UP else if (dy > 0) BotMoveDirection.DOWN else BotMoveDirection.NONE
            val canX = dirX != BotMoveDirection.NONE && wouldStepGetCloserOnAxis(sim, dirX, cx, cy, dtMs)
            val canY = dirY != BotMoveDirection.NONE && wouldStepGetCloserOnAxis(sim, dirY, cx, cy, dtMs)
            val chosen = when {
                canX && canY -> if (abs(dx) >= abs(dy)) dirX else dirY
                canX -> dirX
                canY -> dirY
                else -> BotMoveDirection.NONE
            }
            if (chosen == BotMoveDirection.NONE) {
                if (bombPending || itemPending) {
                    val interrupt = stepAndCheckEvents(
                        sim, bots, dtMs, BotMoveDirection.NONE, bombPending, itemPending, itemDir,
                        placeBomb, stopOnBomb, stopOnDangerMs, hazard, snap, recorder,
                    )
                    if (interrupt != null) return interrupt
                }
                return "ALIGNED"
            }
            val prevX = s0.posX
            val prevY = s0.posY
            val interrupt = stepAndCheckEvents(
                sim, bots, dtMs, chosen, bombPending, itemPending, itemDir,
                placeBomb, stopOnBomb, stopOnDangerMs, hazard, snap, recorder,
            )
            bombPending = false
            itemPending = false
            if (interrupt != null) return interrupt
            if (s0.posX == prevX && s0.posY == prevY) return "BLOCKED"
        }
        return "ALIGNED"
    }

    /** 原子推箱：校验前方可移动箱子 → 自动对正 → 持续顶满 180ms 推动直到箱子开始滑行/移出即停。 */
    private fun executePushBox(
        sim: BattleSimulation,
        bots: List<BotBrain>,
        dtMs: Long,
        dir: BotMoveDirection,
        stopOnBomb: Boolean,
        stopOnDangerMs: Int,
        recorder: SegmentRecorder,
    ): String {
        if (dir == BotMoveDirection.NONE) return "PUSH_INVALID_DIR"
        val s0 = sim.slots[0]
        val obs0 = sim.observationView(0)
        val boxRow = s0.gridRow + dir.dy
        val boxCol = s0.gridCol + dir.dx
        if (boxRow !in 0 until sim.height || boxCol !in 0 until sim.width || !obs0.isMovableBox(boxRow, boxCol)) {
            return "PUSH_NO_BOX"
        }
        if (!obs0.canPushMovableBox(0, boxRow, boxCol, dir)) {
            return "PUSH_BLOCKED"
        }

        val standRow = s0.gridRow
        val standCol = s0.gridCol
        val cx = BotHazardModel.cellCenterX(standCol)
        val cy = BotHazardModel.cellCenterY(standRow)
        val hazard = BotHazardModel()
        val snap = captureSnapshot(sim, bots.size, hazard, stopOnDangerMs)

        // 推箱最多预留：归心(<=10 ticks) + 蓄力(180ms/dtMs ≈ 6 ticks) + 容错
        val maxTicks = 28
        for (t in 0 until maxTicks) {
            if (sim.isFinished) return "MATCH_FINISHED"
            val curObs = sim.observationView(0)
            if (!curObs.isMovableBox(boxRow, boxCol)) {
                return "PUSH_DONE"
            }

            // 正交轴未精确对正且远离格心时先拉近（近距离时 SimKinematics.tryAlignTowardMovableBox 会自动滑齐）
            val stepDir = if (dir.dx != 0 && abs(cy - s0.posY) > s0.stats.effectiveSpeedLevel) {
                if (cy < s0.posY) BotMoveDirection.UP else BotMoveDirection.DOWN
            } else if (dir.dy != 0 && abs(cx - s0.posX) > s0.stats.effectiveSpeedLevel) {
                if (cx < s0.posX) BotMoveDirection.LEFT else BotMoveDirection.RIGHT
            } else {
                dir
            }

            val interrupt = stepAndCheckEvents(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                dir = stepDir,
                placeBomb = false,
                useActiveItem = false,
                itemDir = BotMoveDirection.NONE,
                placedBombInAction = false,
                stopOnBomb = stopOnBomb,
                stopOnDangerMs = stopOnDangerMs,
                hazard = hazard,
                snap = snap,
                recorder = recorder,
            )
            if (interrupt != null) return interrupt

            if (!sim.observationView(0).isMovableBox(boxRow, boxCol)) {
                return "PUSH_DONE"
            }
        }
        return "PUSH_TIMEOUT"
    }

    /**
     * 受控半身避险（`DODGE`）：复用 [BotHazardModel] 精确 `32×15` 受火模型与 [SimKinematics]，
     * 在 `1..maxDodgeTicks` 内寻找能最快脱险（优先完全安全 `INF_TIME`，次选最大延迟受火时间）的最短微步序列
     * （支持单轴半身回拉与 1 次拐弯脱险），落位安全后立刻停下。
     */
    private fun executeHalfBodyDodge(
        sim: BattleSimulation,
        bots: List<BotBrain>,
        dtMs: Long,
        maxDodgeTicks: Int,
        recorder: SegmentRecorder,
    ): String {
        val s0 = sim.slots[0]
        val obs0 = sim.observationView(0)
        val hazard = BotHazardModel()
        if (!hazard.build(obs0)) return "ALREADY_SAFE"

        val invulnEnd = obs0.slotInvulnRemainingMs(0).toInt()
        val curUnsafe = hazard.firstHitboxUnsafeMs(s0.posX, s0.posY, invulnEnd, 5000)
        if (curUnsafe == BotHazardModel.INF_TIME) return "ALREADY_SAFE"

        val speed = s0.stats.effectiveSpeedLevel
        val canPassBox = s0.stats.canPassBox
        val dirs = arrayOf(BotMoveDirection.LEFT, BotMoveDirection.UP, BotMoveDirection.RIGHT, BotMoveDirection.DOWN)
        val cursor = SimKinematicCursor()
        val cursor2 = SimKinematicCursor()

        var bestSafe = false
        var bestUnsafeMs = curUnsafe
        var bestArea = Int.MAX_VALUE
        var bestTotalTicks = Int.MAX_VALUE
        var bestDir1 = BotMoveDirection.NONE
        var bestTicks1 = 0
        var bestDir2 = BotMoveDirection.NONE
        var bestTicks2 = 0

        fun consider(safe: Boolean, unsafeMs: Int, area: Int, totalTicks: Int, d1: BotMoveDirection, t1: Int, d2: BotMoveDirection, t2: Int) {
            if (!safe && unsafeMs <= curUnsafe) return
            val better = when {
                safe && !bestSafe -> true
                !safe && bestSafe -> false
                safe && bestSafe -> totalTicks < bestTotalTicks || (totalTicks == bestTotalTicks && area < bestArea)
                else -> unsafeMs > bestUnsafeMs ||
                    (unsafeMs == bestUnsafeMs && (area < bestArea || (area == bestArea && totalTicks < bestTotalTicks)))
            }
            if (better) {
                bestSafe = safe
                bestUnsafeMs = unsafeMs
                bestArea = area
                bestTotalTicks = totalTicks
                bestDir1 = d1
                bestTicks1 = t1
                bestDir2 = d2
                bestTicks2 = t2
            }
        }

        // 1) 单轴半身回拉（1..maxDodgeTicks）
        for (d1 in dirs) {
            cursor.set(s0.posX, s0.posY, s0.moveRemainderSubPx)
            var alive = true
            for (t1 in 1..maxDodgeTicks) {
                val timeMs = (t1 * dtMs).toInt()
                hazard.stepKinematics(cursor, d1, speed, dtMs, timeMs - dtMs.toInt(), canPassBox)
                if (timeMs >= invulnEnd && hazard.isHitboxUnsafeAtMs(cursor.posX, cursor.posY, timeMs)) {
                    alive = false
                    break
                }
                val afterUnsafe = hazard.firstHitboxUnsafeMs(cursor.posX, cursor.posY, max(timeMs, invulnEnd), 5000)
                val area = hazard.hitboxFlameAreaAtMs(cursor.posX, cursor.posY, timeMs)
                consider(afterUnsafe == BotHazardModel.INF_TIME, afterUnsafe, area, t1, d1, t1, BotMoveDirection.NONE, 0)
                if (afterUnsafe == BotHazardModel.INF_TIME) break

                // 2) 若单轴尚未完全脱险且有剩余步数，尝试 1 次正交拐弯脱险
                val remTicks = (maxDodgeTicks - t1).coerceAtMost(3)
                if (remTicks > 0 && t1 <= 3) {
                    for (d2 in dirs) {
                        if (d2 == d1 || (d2.dx == -d1.dx && d2.dy == -d1.dy)) continue
                        cursor2.copyFrom(cursor)
                        for (t2 in 1..remTicks) {
                            val totalT = t1 + t2
                            val t2Ms = (totalT * dtMs).toInt()
                            hazard.stepKinematics(cursor2, d2, speed, dtMs, t2Ms - dtMs.toInt(), canPassBox)
                            if (t2Ms >= invulnEnd && hazard.isHitboxUnsafeAtMs(cursor2.posX, cursor2.posY, t2Ms)) {
                                break
                            }
                            val u2 = hazard.firstHitboxUnsafeMs(cursor2.posX, cursor2.posY, max(t2Ms, invulnEnd), 5000)
                            val a2 = hazard.hitboxFlameAreaAtMs(cursor2.posX, cursor2.posY, t2Ms)
                            consider(u2 == BotHazardModel.INF_TIME, u2, a2, totalT, d1, t1, d2, t2)
                            if (u2 == BotHazardModel.INF_TIME) break
                        }
                    }
                }
            }
            if (!alive) continue
        }

        if (bestTicks1 <= 0) return "DODGE_NO_SAFE_MOVE"

        val snap = captureSnapshot(sim, bots.size, hazard, stopOnDangerMs = 0)
        for (i in 0 until bestTicks1) {
            val interrupt = stepAndCheckEvents(
                sim, bots, dtMs, bestDir1, false, false, BotMoveDirection.NONE,
                placedBombInAction = false, stopOnBomb = false, stopOnDangerMs = 0,
                hazard = hazard, snap = snap, recorder = recorder,
            )
            if (interrupt != null) return interrupt
        }
        for (i in 0 until bestTicks2) {
            val interrupt = stepAndCheckEvents(
                sim, bots, dtMs, bestDir2, false, false, BotMoveDirection.NONE,
                placedBombInAction = false, stopOnBomb = false, stopOnDangerMs = 0,
                hazard = hazard, snap = snap, recorder = recorder,
            )
            if (interrupt != null) return interrupt
        }
        return if (bestSafe) "DODGE_SAFE" else "DODGE_DELAYED_${bestUnsafeMs}ms"
    }

    /** 原地等待直到目标邻格（或当前格）火焰熄灭且无水泡阻挡的当帧立刻返回。 */
    private fun executeWaitClear(
        sim: BattleSimulation,
        bots: List<BotBrain>,
        dtMs: Long,
        watchDir: BotMoveDirection,
        placeBomb: Boolean,
        useActiveItem: Boolean,
        itemDir: BotMoveDirection,
        maxTicks: Int,
        stopOnBomb: Boolean,
        stopOnDangerMs: Int,
        recorder: SegmentRecorder,
    ): String {
        val s0 = sim.slots[0]
        val watchRow = (s0.gridRow + watchDir.dy).coerceIn(0, sim.height - 1)
        val watchCol = (s0.gridCol + watchDir.dx).coerceIn(0, sim.width - 1)

        fun isCleared(): Boolean {
            val obs = sim.observationView(0)
            return obs.flameRemainingMsAt(watchRow, watchCol) <= 0 && !obs.hasBombAt(watchRow, watchCol)
        }
        if (isCleared() && !placeBomb && !useActiveItem) return "CELL_CLEARED"

        val hazard = BotHazardModel()
        val snap = captureSnapshot(sim, bots.size, hazard, stopOnDangerMs)
        for (t in 0 until maxTicks) {
            if (sim.isFinished) return "MATCH_FINISHED"
            val interrupt = stepAndCheckEvents(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                dir = BotMoveDirection.NONE,
                placeBomb = placeBomb && t == 0,
                useActiveItem = useActiveItem && t == 0,
                itemDir = itemDir,
                placedBombInAction = placeBomb,
                stopOnBomb = stopOnBomb,
                stopOnDangerMs = stopOnDangerMs,
                hazard = hazard,
                snap = snap,
                recorder = recorder,
            )
            if (interrupt != null) return interrupt
            if (isCleared()) return "CELL_CLEARED"
        }
        return "WAIT_TIMEOUT"
    }

    /** 原地等待直到自身上下马硬直/弹簧滞空结束，或受困对手的 480ms 碰触保护锁解除。 */
    private fun executeWaitUnlock(
        sim: BattleSimulation,
        bots: List<BotBrain>,
        dtMs: Long,
        maxTicks: Int,
        stopOnBomb: Boolean,
        stopOnDangerMs: Int,
        recorder: SegmentRecorder,
    ): String {
        fun anyRelevantLock(): Boolean {
            val obs = sim.observationView(0)
            if (obs.slotRideAnimLockRemainingMs(0) > 0L || obs.slotIsSpringJumping(0)) return true
            for (i in 1..bots.size) {
                val bs = sim.slots[i]
                if (bs.isAlive && bs.isBubbleTouchLocked(sim.nowMs, sim.config.bubbleTouchLockMs)) return true
            }
            return false
        }
        if (!anyRelevantLock()) return "ALREADY_UNLOCKED"

        val hazard = BotHazardModel()
        val snap = captureSnapshot(sim, bots.size, hazard, stopOnDangerMs)
        for (t in 0 until maxTicks) {
            if (sim.isFinished) return "MATCH_FINISHED"
            val interrupt = stepAndCheckEvents(
                sim = sim,
                bots = bots,
                dtMs = dtMs,
                dir = BotMoveDirection.NONE,
                placeBomb = false,
                useActiveItem = false,
                itemDir = BotMoveDirection.NONE,
                placedBombInAction = false,
                stopOnBomb = stopOnBomb,
                stopOnDangerMs = stopOnDangerMs,
                hazard = hazard,
                snap = snap,
                recorder = recorder,
            )
            if (interrupt != null) return interrupt
            if (!anyRelevantLock()) return "UNLOCKED"
        }
        return "WAIT_TIMEOUT"
    }

    /** 预测再走 1 帧 `dir` 是否严格拉近到目标格心坐标 `(targetX, targetY)` 的轴向距离。 */
    private fun wouldStepGetCloserOnAxis(
        sim: BattleSimulation,
        dir: BotMoveDirection,
        targetX: Int,
        targetY: Int,
        dtMs: Long,
    ): Boolean {
        if (dir == BotMoveDirection.NONE) return false
        val s0 = sim.slots[0]
        val curDist = if (dir.dx != 0) abs(s0.posX - targetX) else abs(s0.posY - targetY)
        if (curDist == 0) return false
        val stepPx = ((s0.moveRemainderSubPx + s0.stats.effectiveSpeedLevel.coerceIn(1, 12).toLong() * dtMs) /
            SimConfig.CLIENT_TICK_MS).toInt().coerceAtLeast(1)
        val nextDist = if (dir.dx != 0) abs((s0.posX + dir.dx * stepPx) - targetX) else abs((s0.posY + dir.dy * stepPx) - targetY)
        return nextDist < curDist
    }

    /** 判断角色沿 `dir` 是否已到达或处于离 `(targetX, targetY)` 最近的可达像素位置（避免高速步长过冲来回震荡）。 */
    private fun isAtOrBestCenterOnAxis(
        sim: BattleSimulation,
        posX: Int,
        posY: Int,
        targetX: Int,
        targetY: Int,
        dir: BotMoveDirection,
        dtMs: Long,
    ): Boolean {
        val curDist = if (dir.dx != 0) abs(posX - targetX) else abs(posY - targetY)
        if (curDist == 0) return true
        val signedDiff = if (dir.dx != 0) (targetX - posX) * dir.dx else (targetY - posY) * dir.dy
        if (signedDiff <= 0) return true // 已经越过目标格心
        return !wouldStepGetCloserOnAxis(sim, dir, targetX, targetY, dtMs)
    }

    private fun stepBots(sim: BattleSimulation, bots: List<BotBrain>) {
        for (i in bots.indices) {
            val slotId = i + 1
            val botSlot = sim.slots[slotId]
            if (!botSlot.isAlive || botSlot.isRideAnimLocked(sim.nowMs) || botSlot.isReleaseAnimLocked(sim.nowMs) || botSlot.isSpringJumping(sim.nowMs)) continue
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
        slotSpecs += SimSlotSpec(slotId = 0, teamId = 0, bomberId = session.playerBomberId, isSimulated = true)
        for (i in 1..session.botCount) {
            slotSpecs += SimSlotSpec(slotId = i, teamId = 1, bomberId = session.botBomberId, isSimulated = true)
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

    private fun formatBotMoveArrow(action: Int, lastMoveDir: BotMoveDirection, isAlive: Boolean): String {
        if (!isAlive) return "-"
        val isMoving = action in BotMoveDirection.WALK_MOVE_BASE..(BotMoveDirection.WALK_MOVE_BASE + 3) ||
            action in BotMoveDirection.RIDE_MOVE_BASE..(BotMoveDirection.RIDE_MOVE_BASE + 3)
        if (!isMoving) return "-"
        return when (lastMoveDir) {
            BotMoveDirection.LEFT -> "<"
            BotMoveDirection.UP -> "^"
            BotMoveDirection.RIGHT -> ">"
            BotMoveDirection.DOWN -> "v"
            BotMoveDirection.NONE -> "-"
        }
    }

    private fun printState(
        sim: BattleSimulation,
        session: DuelSession,
        stopReason: String,
        events: List<String> = emptyList(),
    ) {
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
        val offX0 = s0.posX - BotHazardModel.cellCenterX(s0.gridCol)
        val offY0 = s0.posY - BotHazardModel.cellCenterY(s0.gridRow)
        val meExtras = buildString {
            if (offX0 != 0 || offY0 != 0) append(" off=($offX0,$offY0)")
            val area0 = hazard.hitboxFlameAreaAtMs(s0.posX, s0.posY, 0)
            if (area0 > 0) append(" area=$area0/320")
            val inv0 = obs0.slotInvulnRemainingMs(0)
            if (inv0 > 0L) append(" inv=${inv0}ms")
            val lock0 = obs0.slotRideAnimLockRemainingMs(0)
            if (lock0 > 0L) append(" lock=${lock0}ms")
            val jump0 = obs0.slotSpringJumpRemainingMs(0)
            if (jump0 > 0L) append(" jump=${jump0}ms")
            if (s0.isTrapped) {
                val trapRem = obs0.slotTrappedRemainingMs(0)
                if (trapRem > 0L) append(" trapRem=${trapRem}ms")
                if (s0.isBubbleTouchLocked(sim.nowMs, sim.config.bubbleTouchLockMs)) {
                    val tl = (sim.config.bubbleTouchLockMs - (sim.nowMs - s0.trappedAtMs)).coerceAtLeast(0L)
                    if (tl > 0L) append(" touchLock=${tl}ms")
                }
            }
        }
        println(
            "ME  (slot=0): alive=${s0.isAlive} trap=${s0.isTrapped} cell=(${s0.gridRow},${s0.gridCol}) pos=(${s0.posX},${s0.posY}) " +
                "spd=${s0.stats.effectiveSpeedLevel}(base=${s0.stats.speedLevel}) bomb=${sim.activeBombCountForSlot(0)}/${s0.stats.effectiveBombCapacity} pow=${s0.stats.effectiveBombPower} " +
                "item=${s0.stats.activeItemKind}(${s0.stats.activeItemCount}) ride=${s0.isRiding}(${s0.vehicleItemType}) danger=${if (d0 == BotHazardModel.INF_TIME) "SAFE" else "${d0}ms"}$meExtras"
        )
        for (i in 1..session.botCount) {
            val s = sim.slots[i]
            val d = if (s.isAlive) hazard.firstHitboxUnsafeMs(s.posX, s.posY, 0, 5000) else BotHazardModel.INF_TIME
            val botExtras = buildString {
                if (s.stats.activeItemKind != ActiveItemKind.NONE && s.stats.activeItemCount > 0) {
                    append(" item=${s.stats.activeItemKind}(${s.stats.activeItemCount})")
                }
                val inv = obs0.slotInvulnRemainingMs(i)
                if (inv > 0L) append(" inv=${inv}ms")
                val lock = obs0.slotRideAnimLockRemainingMs(i)
                if (lock > 0L) append(" lock=${lock}ms")
                if (s.isTrapped) {
                    val trapRem = obs0.slotTrappedRemainingMs(i)
                    if (trapRem > 0L) append(" trapRem=${trapRem}ms")
                    if (s.isBubbleTouchLocked(sim.nowMs, sim.config.bubbleTouchLockMs)) {
                        val tl = (sim.config.bubbleTouchLockMs - (sim.nowMs - s.trappedAtMs)).coerceAtLeast(0L)
                        if (tl > 0L) append(" touchLock=${tl}ms")
                    }
                }
            }
            val moveArrow = formatBotMoveArrow(s.action, s.lastMoveDir, s.isAlive)
            println(
                "BOT (slot=$i): alive=${s.isAlive} trap=${s.isTrapped} cell=(${s.gridRow},${s.gridCol}) pos=(${s.posX},${s.posY}) dir=$moveArrow " +
                    "spd=${s.stats.effectiveSpeedLevel} bomb=${sim.activeBombCountForSlot(i)}/${s.stats.effectiveBombCapacity} pow=${s.stats.effectiveBombPower} " +
                    "ride=${s.isRiding}(${s.vehicleItemType}) danger=${if (d == BotHazardModel.INF_TIME) "SAFE" else "${d}ms"}$botExtras"
            )
        }

        val sb = StringBuilder()
        sb.append("   ")
        for (c in 0 until sim.width) sb.append(c % 10)
        sb.append('\n')
        for (r in 0 until sim.height) {
            sb.append(r.toString().padStart(2, ' ')).append(' ')
            for (c in 0 until sim.width) {
                val hasBomb = obs0.hasBombAt(r, c)
                var actorChar = '\u0000'
                if (s0.isAlive && s0.gridRow == r && s0.gridCol == c) {
                    actorChar = when {
                        s0.isTrapped -> '@'
                        hasBomb -> 'O'
                        else -> '0'
                    }
                } else {
                    for (i in 1..session.botCount) {
                        val bs = sim.slots[i]
                        if (bs.isAlive && bs.gridRow == r && bs.gridCol == c) {
                            actorChar = when {
                                bs.isTrapped -> ('a' + i - 1)
                                hasBomb -> '!'
                                else -> ('0' + i)
                            }
                            break
                        }
                    }
                }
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
                    obs0.tileKindAt(r, c) == TileKind.BREAKING_BOX -> ':'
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
                val br = obs0.bombRowAt(i)
                val bc = obs0.bombColAt(i)
                val rawRem = obs0.bombRemainingMsAt(i)
                val cellIdx = br * sim.width + bc
                val hIdx = if (cellIdx in 0 until hazard.cellCount) hazard.bombAtCell[cellIdx] else -1
                val effMs = if (hIdx in 0 until hazard.bombCount) hazard.bombExplodeMs[hIdx] else -1
                val effTag = if (effMs >= 0 && effMs < rawRem - 5L) "(eff=${effMs}ms)" else ""
                val flags = buildString {
                    if (obs0.bombIsMovingAt(i)) append("[MOV]")
                    if (obs0.bombIsRemoteAt(i)) append("[REM]")
                }
                "($br,$bc) own=${obs0.bombOwnerAt(i)} pow=${obs0.bombPowerAt(i)} rem=${rawRem}ms$effTag$flags"
            }
            println("BOMBS: $bombs")
        }

        val flames = mutableListOf<String>()
        for (r in 0 until sim.height) {
            for (c in 0 until sim.width) {
                val fRem = obs0.flameRemainingMsAt(r, c)
                if (fRem > 0) flames += "($r,$c):${fRem}ms"
            }
        }
        if (flames.isNotEmpty()) {
            println("FLAMES: ${flames.joinToString(" | ")}")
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

        if (events.isNotEmpty()) {
            val maxEvents = 12
            val shown = events.take(maxEvents).joinToString(" | ")
            val suffix = if (events.size > maxEvents) " | +${events.size - maxEvents} more" else ""
            println("EVENTS: $shown$suffix")
        }
    }

    private fun parseBoolFlag(opts: Map<String, String>, key: String, default: Boolean): Boolean {
        val raw = opts[key] ?: return default
        return raw.toBooleanStrictOrNull() ?: (raw != "false")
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

    private fun parseBomberId(raw: String?, defaultId: Int): Int {
        if (raw.isNullOrBlank()) return defaultId
        raw.toIntOrNull()?.let { id ->
            require(id in 0..31) { "Bomber id must be in 0..31, got $id" }
            return id
        }
        return CharacterType.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }?.value
            ?: error("Unknown bomber '$raw'. Use id 0..31 or CharacterType name (e.g. Sue, PoshEvie, Dao).")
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
              LlmDuelCli new --map <Patrit10|Village10|Patrit14> [--bots 1..7] [--seed 1001] [--bot tactical] [--player-bomber Sue] [--bot-bomber PoshEvie] [--session logs/llm-duel.json]
              LlmDuelCli step --dir <NONE|LEFT|UP|RIGHT|DOWN> [--bomb] [--item] [--item-dir <DIR>] [--ticks 16] [--stop-on-center true|false] [--stop-on-cell true|false] [--stop-on-bomb true|false] [--danger-ms 650] [--session logs/llm-duel.json]
              LlmDuelCli align [--bomb] [--danger-ms 650] [--session logs/llm-duel.json]
              LlmDuelCli push --dir <LEFT|UP|RIGHT|DOWN> [--danger-ms 650] [--session logs/llm-duel.json]
              LlmDuelCli dodge [--ticks 6] [--session logs/llm-duel.json]
              LlmDuelCli plan --moves "B+R@1,U@1,I(U)+L:6,PUSH:R,DODGE,W@CLEAR:R,W@UNLOCK" [--danger-ms 550] [--stop-on-bomb true|false] [--session logs/llm-duel.json]
              LlmDuelCli show [--session logs/llm-duel.json]
            """.trimIndent()
        )
    }
}
