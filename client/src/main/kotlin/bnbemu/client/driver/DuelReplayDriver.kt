package bnbemu.client.driver

import bnbemu.data.ActiveItemKind
import bnbemu.data.MapCatalog
import bnbemu.data.MapTemplate
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimSlotSpec
import bnbemu.utils.headless.LlmDuelCli
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 基于 [LlmDuelCli.DuelSession] 的确定性回放驱动器。
 *
 * 与 `LlmDuelCli.replaySession` 保持 100% 相同的初始化参数、输入展开语义与 Bot 决策过滤逻辑，
 * 支持逐 tick 步进、重置以及任意 tick 快速 Seek。
 */
class DuelReplayDriver(
    val session: LlmDuelCli.DuelSession,
    val sourceName: String = session.mapName,
) : BattleDriver {

    private data class TickInput(
        val segmentIndex: Int,
        val dir: BotMoveDirection,
        val placeBomb: Boolean,
        val useActiveItem: Boolean,
        val activeItemDir: BotMoveDirection,
    )

    override val mapTemplate: MapTemplate = MapCatalog.byName[session.mapName]
        ?: error("Unknown map '${session.mapName}' in replay '$sourceName'")

    private val mapId: Int = MapCatalog.refByName(session.mapName)?.mapId ?: 0
    private val simConfig: SimConfig = SimConfig(matchTimeoutMs = 90_000L, gameOverDelayMs = 0L)

    override val sim: BattleSimulation = BattleSimulation(
        width = mapTemplate.width,
        height = mapTemplate.height,
        mapId = mapId,
        config = simConfig,
    )

    private var bots: List<BotBrain> = emptyList()

    private val tickInputs: List<TickInput> = buildList {
        session.segments.forEachIndexed { segIdx, seg ->
            val dir = parseDir(seg.dir)
            val itemDir = parseDir(seg.activeItemDir)
            for (t in 0 until seg.ticks.coerceAtLeast(0)) {
                add(
                    TickInput(
                        segmentIndex = segIdx,
                        dir = dir,
                        placeBomb = seg.placeBomb && t == 0,
                        useActiveItem = seg.useActiveItem && t == 0,
                        activeItemDir = itemDir,
                    )
                )
            }
        }
    }

    override val tickDtMs: Long = session.dtMs.coerceIn(10L, 100L)

    override var currentTick: Int = 0
        private set

    override val totalTicks: Int = tickInputs.size

    override val isSeekable: Boolean = true

    override val modeLabel: String =
        "REPLAY | ${session.mapName} | 1v${session.botCount}(${session.botBrainId}) | seed=${session.seed}"

    override var currentIntentDir: BotMoveDirection = BotMoveDirection.NONE
        private set

    override var currentSegmentSummary: String = "READY"
        private set

    init {
        reset()
    }

    override fun reset() {
        bots = List(session.botCount) {
            BotBrainRegistry.create(session.botBrainId).also { it.reset() }
        }
        val slotSpecs = ArrayList<SimSlotSpec>(session.botCount + 1)
        slotSpecs += SimSlotSpec(slotId = 0, teamId = 0, bomberId = session.playerBomberId, isSimulated = true)
        for (i in 1..session.botCount) {
            slotSpecs += SimSlotSpec(slotId = i, teamId = 1, bomberId = session.botBomberId, isSimulated = true)
        }
        sim.resetFromMapTemplate(
            template = mapTemplate,
            slotSpecs = slotSpecs,
            randomSeed = session.seed,
            mapId = mapId,
            config = simConfig,
            startNowMs = 0L,
        )
        currentTick = 0
        currentIntentDir = BotMoveDirection.NONE
        currentSegmentSummary = if (tickInputs.isEmpty()) "EMPTY" else "READY (0/${session.segments.size} segs)"
    }

    override fun stepOneTick(sink: BattleEventSink?): Boolean {
        if (sim.isFinished || currentTick >= tickInputs.size) return false
        val input = tickInputs[currentTick]
        currentIntentDir = input.dir
        val flags = buildString {
            if (input.placeBomb) append("B+")
            if (input.useActiveItem) append("I+")
            append(input.dir.name)
        }
        currentSegmentSummary = "seg #${input.segmentIndex + 1}/${session.segments.size} [$flags]"

        sim.setIntent(
            slotId = 0,
            move = input.dir,
            placeBomb = input.placeBomb,
            useActiveItem = input.useActiveItem,
            activeItemDir = input.activeItemDir,
        )
        stepBots()
        sim.step(tickDtMs, sink)
        currentTick++
        return !sim.isFinished && currentTick < tickInputs.size
    }

    override fun seekToTick(targetTick: Int) {
        val clamped = targetTick.coerceIn(0, tickInputs.size)
        if (clamped == currentTick) return
        if (clamped < currentTick) {
            reset()
        }
        while (currentTick < clamped && !sim.isFinished) {
            stepOneTick(sink = null)
        }
    }

    private fun stepBots() {
        for (i in bots.indices) {
            val slotId = i + 1
            val botSlot = sim.slots[slotId]
            if (!botSlot.isAlive || botSlot.isRideAnimLocked(sim.nowMs) || botSlot.isSpringJumping(sim.nowMs)) {
                continue
            }
            if (botSlot.isTrapped && botSlot.stats.activeItemKind != ActiveItemKind.NEEDLE) {
                continue
            }
            sim.setIntent(slotId, bots[i].decideBattle(sim.observationView(slotId)))
        }
    }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
        }

        fun fromFile(file: File): DuelReplayDriver {
            require(file.isFile) { "Replay session file not found: ${file.absolutePath}" }
            val session = json.decodeFromString<LlmDuelCli.DuelSession>(file.readText())
            return DuelReplayDriver(session = session, sourceName = file.name)
        }

        fun parseDir(raw: String): BotMoveDirection = when (raw.uppercase()) {
            "LEFT", "L", "0" -> BotMoveDirection.LEFT
            "UP", "U", "1" -> BotMoveDirection.UP
            "RIGHT", "R", "2" -> BotMoveDirection.RIGHT
            "DOWN", "D", "3" -> BotMoveDirection.DOWN
            else -> BotMoveDirection.NONE
        }
    }
}
