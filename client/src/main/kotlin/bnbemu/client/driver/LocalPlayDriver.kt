package bnbemu.client.driver

import bnbemu.data.ActiveItemKind
import bnbemu.data.MapCatalog
import bnbemu.data.MapTemplate
import bnbemu.domain.CharacterType
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.TacticalBotBrain
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimSlotSpec
import kotlin.random.Random

/**
 * 本地可玩对局驱动器（单机版，不依赖网络协议）：
 * - 槽位 0 由本地玩家通过实时键盘输入控制（放泡键按下瞬间立即触发一次，持续按住达到初始延迟后连发——常规模式每 tick 尝试放泡，坦克骑乘模式按 [tankBombRepeatIntervalMs] 限频连发；支持快速点按边沿锁存）；
 * - 槽位 1..[botCount] 由服务端同源 [BotBrain] 驱动；
 * - 直接推进 [BattleSimulation]，保证碰撞、炸弹、道具、受困与胜负规则与服务端完全一致。
 */
class LocalPlayDriver(
    mapName: String = DEFAULT_MAP_NAME,
    botCount: Int = DEFAULT_BOT_COUNT,
    val botBrainId: String = DEFAULT_BOT_BRAIN_ID,
    private val fixedSeed: Int? = null,
    matchTimeoutMs: Long = DEFAULT_MATCH_TIMEOUT_MS,
    dtMs: Long = SimConfig.CLIENT_TICK_MS,
    val playerBomberId: Int = DEFAULT_PLAYER_BOMBER_ID,
    val botBomberId: Int = DEFAULT_BOT_BOMBER_ID,
    bombRepeatDelayMs: Long = DEFAULT_BOMB_REPEAT_DELAY_MS,
    tankBombRepeatIntervalMs: Long = DEFAULT_TANK_BOMB_REPEAT_INTERVAL_MS,
) : BattleDriver {

    val botCount: Int = botCount.coerceIn(1, 7)

    /** 长按放泡键在首次触发后、开始连发前的初始延迟（毫秒，对齐 Windows 按键重复延迟）。 */
    val bombRepeatDelayMs: Long = bombRepeatDelayMs.coerceAtLeast(0L)

    /** 坦克骑乘模式下长按放泡键连发的最小间隔（毫秒）；0 表示不限频。 */
    val tankBombRepeatIntervalMs: Long = tankBombRepeatIntervalMs.coerceAtLeast(0L)

    override val mapTemplate: MapTemplate = resolveMapTemplate(mapName)

    private val mapId: Int = MapCatalog.refByName(mapTemplate.name)?.mapId ?: 0
    private val simConfig: SimConfig = SimConfig(
        matchTimeoutMs = matchTimeoutMs,
        gameOverDelayMs = 0L,
    )

    override val sim: BattleSimulation = BattleSimulation(
        width = mapTemplate.width,
        height = mapTemplate.height,
        mapId = mapId,
        config = simConfig,
    )

    override val tickDtMs: Long = dtMs.coerceIn(10L, 100L)

    override var currentTick: Int = 0
        private set

    override val totalTicks: Int? = null

    override val isSeekable: Boolean = false

    var activeSeed: Int = fixedSeed ?: nextRandomSeed()
        private set

    override val modeLabel: String
        get() = "LOCAL | ${mapTemplate.name} | 1v$botCount($botBrainId)"

    override var currentIntentDir: BotMoveDirection = BotMoveDirection.NONE
        private set

    override var currentSegmentSummary: String = "Arrows/WASD Space:Bomb Ctrl:Item"
        private set

    val matchTimeoutMs: Long
        get() = simConfig.matchTimeoutMs

    private var bots: List<BotBrain> = emptyList()
    private var heldMoveDir: BotMoveDirection = BotMoveDirection.NONE
    private var heldPlaceBomb: Boolean = false
    private var bombHoldElapsedMs: Long = 0L
    private var tankBombRepeatCooldownMs: Long = 0L
    private var pendingPlaceBomb: Boolean = false
    private var pendingUseActiveItem: Boolean = false
    private var pendingActiveItemDir: BotMoveDirection = BotMoveDirection.NONE

    init {
        reset()
    }

    /** 更新本地玩家当前按住的移动方向（由屏幕层每帧同步）。 */
    fun setMoveDirection(dir: BotMoveDirection) {
        heldMoveDir = dir
    }

    /**
     * 更新本地玩家当前是否按住放水泡键：
     * - 按下瞬间立即触发一次；
     * - 持续按住达到 [bombRepeatDelayMs] 后进入连发（常规模式每 tick 尝试放泡，坦克骑乘模式受 [tankBombRepeatIntervalMs] 频率限制）；
     * - 松开按键立即清空按住与延迟/限频计时状态，下次按下重新即时触发。
     */
    fun setPlaceBombHeld(held: Boolean) {
        if (held && !heldPlaceBomb) {
            pendingPlaceBomb = true
            bombHoldElapsedMs = 0L
            tankBombRepeatCooldownMs = 0L
        } else if (!held && heldPlaceBomb) {
            bombHoldElapsedMs = 0L
            tankBombRepeatCooldownMs = 0L
        }
        heldPlaceBomb = held
    }

    /** 锁存一次放水泡请求，保证在 30ms tick 间隔内快速点按不会漏触发。 */
    fun queuePlaceBomb() {
        pendingPlaceBomb = true
    }

    /** 锁存一次主动道具使用请求（如针扎破水泡、护盾、飞镖等）。 */
    fun queueUseActiveItem(dir: BotMoveDirection = BotMoveDirection.NONE) {
        pendingUseActiveItem = true
        pendingActiveItemDir = dir
    }

    override fun reset() {
        activeSeed = fixedSeed ?: nextRandomSeed()
        bots = List(botCount) {
            BotBrainRegistry.create(botBrainId).also { it.reset() }
        }
        val slotSpecs = ArrayList<SimSlotSpec>(botCount + 1)
        slotSpecs += SimSlotSpec(slotId = 0, teamId = 0, bomberId = playerBomberId, isSimulated = true)
        for (i in 1..botCount) {
            slotSpecs += SimSlotSpec(slotId = i, teamId = 1, bomberId = botBomberId, isSimulated = true)
        }
        sim.resetFromMapTemplate(
            template = mapTemplate,
            slotSpecs = slotSpecs,
            randomSeed = activeSeed,
            mapId = mapId,
            config = simConfig,
            startNowMs = 0L,
        )
        currentTick = 0
        heldMoveDir = BotMoveDirection.NONE
        heldPlaceBomb = false
        bombHoldElapsedMs = 0L
        tankBombRepeatCooldownMs = 0L
        pendingPlaceBomb = false
        pendingUseActiveItem = false
        pendingActiveItemDir = BotMoveDirection.NONE
        currentIntentDir = BotMoveDirection.NONE
        currentSegmentSummary = "seed=$activeSeed"
    }

    override fun stepOneTick(sink: BattleEventSink?): Boolean {
        if (sim.isFinished) return false

        val move = heldMoveDir
        val isTankRiding = sim.slots[0].stats.activeShipSpec?.isTank == true
        val tankRepeatReady = !isTankRiding || tankBombRepeatIntervalMs <= 0L || tankBombRepeatCooldownMs <= 0L
        val repeatFire = heldPlaceBomb && bombHoldElapsedMs >= bombRepeatDelayMs && tankRepeatReady
        val placeBomb = pendingPlaceBomb || repeatFire
        val useItem = pendingUseActiveItem
        val itemDir = if (pendingActiveItemDir != BotMoveDirection.NONE) pendingActiveItemDir else move
        pendingPlaceBomb = false
        pendingUseActiveItem = false
        pendingActiveItemDir = BotMoveDirection.NONE

        if (heldPlaceBomb && bombHoldElapsedMs < bombRepeatDelayMs) {
            bombHoldElapsedMs += tickDtMs
        }
        if (placeBomb) {
            tankBombRepeatCooldownMs = (tankBombRepeatIntervalMs - tickDtMs).coerceAtLeast(0L)
        } else if (tankBombRepeatCooldownMs > 0L) {
            tankBombRepeatCooldownMs = (tankBombRepeatCooldownMs - tickDtMs).coerceAtLeast(0L)
        }

        currentIntentDir = move
        currentSegmentSummary = buildString {
            append("P0: ")
            append(move.name)
            if (placeBomb) append(" +BOMB")
            if (useItem) append(" +ITEM")
        }

        sim.setIntent(
            slotId = 0,
            move = move,
            placeBomb = placeBomb,
            useActiveItem = useItem,
            activeItemDir = itemDir,
        )
        stepBots()
        sim.step(tickDtMs, sink)
        currentTick++
        return !sim.isFinished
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
        const val DEFAULT_MAP_NAME: String = "Patrit14"
        const val DEFAULT_BOT_COUNT: Int = 3
        const val DEFAULT_BOT_BRAIN_ID: String = TacticalBotBrain.BRAIN_ID
        const val DEFAULT_MATCH_TIMEOUT_MS: Long = 180_000L
        /** 默认长按放泡初始重复延迟（对齐 Windows 最短按键重复延迟 250ms）。 */
        const val DEFAULT_BOMB_REPEAT_DELAY_MS: Long = 250L
        /** 默认坦克骑乘模式下长按放泡连发间隔（ms）。 */
        const val DEFAULT_TANK_BOMB_REPEAT_INTERVAL_MS: Long = 200L
        val DEFAULT_PLAYER_BOMBER_ID: Int = CharacterType.Sue.value
        val DEFAULT_BOT_BOMBER_ID: Int = CharacterType.PoshEvie.value

        private fun nextRandomSeed(): Int = Random.nextInt(1, 1_000_000_000)

        fun resolveMapTemplate(mapName: String): MapTemplate {
            MapCatalog.byName[mapName]?.let { return it }
            MapCatalog.byName.entries.firstOrNull { it.key.equals(mapName, ignoreCase = true) }?.let { return it.value }
            error("Unknown map '$mapName'. Available sample: ${MapCatalog.byName.keys.take(10).joinToString()}")
        }
    }
}
