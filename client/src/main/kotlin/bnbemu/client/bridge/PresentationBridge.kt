package bnbemu.client.bridge

import bnbemu.client.assets.NexonBinSpriteRepository
import bnbemu.client.audio.BattleAudio
import bnbemu.client.audio.NoOpBattleAudio
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.ObjectTableCatalog
import bnbemu.data.ShipSpec
import bnbemu.data.TileKind
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimMatchOutcome
import kotlin.math.abs

sealed interface VisualEffect {
    var elapsedMs: Float
    val durationMs: Float
    val isFinished: Boolean get() = elapsedMs >= durationMs

    data class BoxBreak(
        val row: Int,
        val col: Int,
        val blockTileId: Int = -1,
        override var elapsedMs: Float = 0f,
        override val durationMs: Float = PresentationBridge.DEFAULT_BOX_BREAK_MS,
    ) : VisualEffect

    /** 多血量强力箱受击但未毁时的震动过渡动画（对齐 CA.exe `sub_476E27`/`sub_4770DE` 14 tick = 420ms）。 */
    data class BoxDamageShake(
        var row: Int,
        var col: Int,
        val blockTileId: Int,
        val hpBeforeHit: Int,
        override var elapsedMs: Float = 0f,
        override val durationMs: Float = PresentationBridge.BOX_DAMAGE_SHAKE_MS,
    ) : VisualEffect

    /** 草丛/帐篷等 `PASSABLE_HIDE` 方块在角色进入或退出时播放的抖动动画（对齐 `ShakenHorz`/`ShakenVert`）。 */
    data class TileShake(
        val row: Int,
        val col: Int,
        val blockTileId: Int,
        val horizontalMove: Boolean,
        override var elapsedMs: Float = 0f,
        override val durationMs: Float = PresentationBridge.DEFAULT_TILE_SHAKE_MS,
    ) : VisualEffect

    data class RingPulse(
        val worldX: Float,
        val worldY: Float,
        val r: Float,
        val g: Float,
        val b: Float,
        val maxRadius: Float = 26f,
        val placeholderOnly: Boolean = false,
        override var elapsedMs: Float = 0f,
        override val durationMs: Float = 360f,
    ) : VisualEffect

    /** 原版 `Bomb/Bubble` 破裂动画：`killed=true` 播 `02 ExpKill`，`killed=false` 播 `01 ExpLive`（12 tick = 360ms）。 */
    data class BubblePop(
        val posX: Float,
        val posY: Float,
        val killed: Boolean,
        override var elapsedMs: Float = 0f,
        override val durationMs: Float = NexonBinSpriteRepository.BUBBLE_POP_MS,
    ) : VisualEffect

    /** 原版 `01 Die` 角色被杀动画（92 tick = 2760ms）：挣扎 -> 倒地 -> 躺地闪烁后消失。 */
    data class ActorDie(
        val slotId: Int,
        val bomberId: Int,
        val posX: Float,
        val posY: Float,
        override var elapsedMs: Float = 0f,
        override val durationMs: Float = NexonBinSpriteRepository.ACTOR_DIE_DURATION_MS,
    ) : VisualEffect

    /**
     * 原版 `CGODart`（`CA.exe sub_44CBC9 / sub_452BC3`）飞镖飞行动画：
     * - 起始锚点 `(40 * col, 40 * (row + 1) - 20)`；
     * - 速度对齐原版每 30ms tick 推进 30px（`1.0 px/ms`），总时长为 `rangePx / 1.0f`。
     */
    data class DartShot(
        val startX: Float,
        val startY: Float,
        val dirIndex: Int,
        val rangePx: Int,
        override var elapsedMs: Float = 0f,
        override val durationMs: Float =
            rangePx.coerceAtLeast(SimConfig.CELL_PX).toFloat() / PresentationBridge.DART_SPEED_PX_PER_MS,
    ) : VisualEffect

    data class BoxSlide(
        val fromRow: Int,
        val fromCol: Int,
        val toRow: Int,
        val toCol: Int,
        override var elapsedMs: Float = 0f,
        override val durationMs: Float = SimConfig.DEFAULT_BOX_SLIDE_MS.toFloat(),
    ) : VisualEffect

    /**
     * 原版 `CGOBomb`（`CA.exe sub_459C69 / sub_4741C5`）踢泡/坦克发射滑行动画：
     * - 从 `(fromRow, fromCol)` 沿正交方向按真端逐 tick 减速步长轨迹滑向 `(toRow, toCol)`；
     * - 途中撞钉截断时，`durationMs` 为撞钉耗时，水泡沿原轨迹飞抵钉子格并在同帧引爆。
     */
    data class BombSlide(
        val bombId: Int,
        val fromRow: Int,
        val fromCol: Int,
        val toRow: Int,
        val toCol: Int,
        override var elapsedMs: Float = 0f,
        override val durationMs: Float,
    ) : VisualEffect {
        /** 返回当前时刻棋盘局部像素锚点 `(anchorX, anchorY)`，支持高刷帧间亚 tick 平滑插值。 */
        fun currentAnchor(): Pair<Float, Float> {
            val cell = SimConfig.CELL_PX
            val dstX = toCol * cell
            val dstY = toRow * cell + (cell - 1)
            var curX = fromCol * cell
            var curY = fromRow * cell + (cell - 1)
            if ((curX == dstX && curY == dstY) || durationMs <= 0f) {
                return dstX.toFloat() to dstY.toFloat()
            }
            val clampedMs = elapsedMs.coerceIn(0f, durationMs)
            val tickF = clampedMs / SimConfig.CLIENT_TICK_MS.toFloat()
            val fullTicks = tickF.toInt()
            val frac = tickF - fullTicks

            var ticks = 0
            while (ticks < fullTicks && ticks < 60 && (curX != dstX || curY != dstY)) {
                val stepX = PresentationBridge.clientBombSlideStepPx(curX, dstX)
                val stepY = PresentationBridge.clientBombSlideStepPx(curY, dstY)
                if (dstX < curX) curX -= stepX
                else if (dstX > curX) curX += stepX
                else if (dstY > curY) curY += stepY
                else if (dstY < curY) curY -= stepY
                ticks++
            }
            val prevX = curX
            val prevY = curY
            if (frac > 0f && (curX != dstX || curY != dstY)) {
                val stepX = PresentationBridge.clientBombSlideStepPx(curX, dstX)
                val stepY = PresentationBridge.clientBombSlideStepPx(curY, dstY)
                if (dstX < curX) curX -= stepX
                else if (dstX > curX) curX += stepX
                else if (dstY > curY) curY += stepY
                else if (dstY < curY) curY -= stepY
            }
            val rx = prevX + (curX - prevX) * frac
            val ry = prevY + (curY - prevY) * frac
            return rx to ry
        }
    }

    /**
     * 对齐原版 `CGOItem_Init` (`a1[31] = Broken 总帧数`, `a1[40] = 5` tick = 150ms)：
     * 箱子炸毁后先等待方块碎裂动画播完（`delayMs`），再从极小缩放到正常大小。
     */
    data class ItemPopIn(
        val row: Int,
        val col: Int,
        val itemSeq: Int,
        val delayMs: Float = 0f,
        override var elapsedMs: Float = 0f,
        override val durationMs: Float = PresentationBridge.ITEM_POP_IN_MS,
    ) : VisualEffect {
        override val isFinished: Boolean
            get() = elapsedMs >= delayMs + durationMs

        val isWaiting: Boolean
            get() = elapsedMs < delayMs

        /** 等待期间返回 `0f`，弹出期间返回 `[0f..1f]`。 */
        val progress: Float
            get() = if (durationMs <= 0f) 1f else ((elapsedMs - delayMs) / durationMs).coerceIn(0f, 1f)
    }
}

/**
 * 原版 `CGOFlame`（`CA.exe sub_46CE44 / sub_46D030 / sub_56371B`）单格水柱动画实例：
 * - `actionId` 对应 `ObjectTable.bin` 中 `Flame/Flame` 的 0..74 动作编号（中心 / 四方向各段）；
 * - `startFrame <= 0` 还原原版按离中心格数递减的 1 tick/格向外冲刷延迟。
 */
data class FlameCellAnim(
    val row: Int,
    val col: Int,
    val actionId: Int,
    val startFrame: Int,
    val frameCount: Int,
    var elapsedMs: Float = 0f,
) {
    val currentFrame: Int
        get() = startFrame + (elapsedMs / SimConfig.CLIENT_TICK_MS.toFloat()).toInt()

    val isFinished: Boolean
        get() = currentFrame >= frameCount
}

/**
 * 仿真内核到客户端表现层的轻量桥接：
 * - 记录每个槽位前后 tick 的像素位置，供高刷渲染做帧间平滑插值；
 * - 接收 [BattleEventSink] 瞬态事件，驱动特效池与事件流日志；
 * - 后续 M2 接入原版动画/音效时，只需在此扩展回调即可。
 */
class PresentationBridge(
    private val boxBreakDurationMsProvider: (blockTileId: Int) -> Float = { DEFAULT_BOX_BREAK_MS },
    private val tileShakeDurationMsProvider: (blockTileId: Int, horizontalMove: Boolean) -> Float = { _, _ -> DEFAULT_TILE_SHAKE_MS },
    private val audio: BattleAudio = NoOpBattleAudio,
) : BattleEventSink {

    private val prevPosX = IntArray(MAX_SESSION_SLOTS)
    private val prevPosY = IntArray(MAX_SESSION_SLOTS)
    private val currPosX = IntArray(MAX_SESSION_SLOTS)
    private val currPosY = IntArray(MAX_SESSION_SLOTS)
    private val prevGridRow = IntArray(MAX_SESSION_SLOTS) { -1 }
    private val prevGridCol = IntArray(MAX_SESSION_SLOTS) { -1 }
    private val prevAction = IntArray(MAX_SESSION_SLOTS) { -1 }
    private val actionElapsedTicks = IntArray(MAX_SESSION_SLOTS)
    private val trappedElapsedMs = FloatArray(MAX_SESSION_SLOTS) { -1f }
    private val prevShipSpec = arrayOfNulls<ShipSpec>(MAX_SESSION_SLOTS)
    private val dismountShipSpec = arrayOfNulls<ShipSpec>(MAX_SESSION_SLOTS)

    private var boardWidth: Int = 0
    private var boardHeight: Int = 0
    private var prevBlockTileIds = IntArray(0)
    private var prevTileHps = IntArray(0)
    private var flameWaveVisited = BooleanArray(0)
    private var flameWaveTickMs: Long = Long.MIN_VALUE

    private val _effects = mutableListOf<VisualEffect>()
    val effects: List<VisualEffect> get() = _effects

    private val _flames = mutableListOf<FlameCellAnim>()
    val activeFlames: List<FlameCellAnim> get() = _flames

    private var boundSim: BattleSimulation? = null
    private var seekFallbackUntilMs: Long = -1L
    private val tankFiredBombIds = HashSet<Int>()

    private val _eventLog = ArrayDeque<String>(MAX_LOG_LINES + 1)
    val eventLog: List<String> get() = _eventLog.toList()

    var totalBombsPlaced: Int = 0
        private set
    var totalBombsExploded: Int = 0
        private set
    var totalBoxesDestroyed: Int = 0
        private set

    fun syncImmediate(sim: BattleSimulation) {
        boundSim = sim
        seekFallbackUntilMs = if (sim.nowMs > 0L) sim.nowMs + sim.board.flameWindowMs else -1L
        for (i in 0 until MAX_SESSION_SLOTS) {
            val s = sim.slots[i]
            prevPosX[i] = s.posX
            prevPosY[i] = s.posY
            currPosX[i] = s.posX
            currPosY[i] = s.posY
            prevGridRow[i] = if (s.hasSeat && s.isAlive) s.gridRow else -1
            prevGridCol[i] = if (s.hasSeat && s.isAlive) s.gridCol else -1
            prevAction[i] = s.action
            actionElapsedTicks[i] = 0
            trappedElapsedMs[i] = if (s.hasSeat && s.isAlive && s.isTrapped) {
                NexonBinSpriteRepository.BUBBLE_LOCK_WRAP_MS
            } else {
                -1f
            }
            prevShipSpec[i] = s.stats.activeShipSpec
            dismountShipSpec[i] = null
        }
        snapshotBoardBlocks(sim)
        flameWaveVisited.fill(false)
        flameWaveTickMs = Long.MIN_VALUE
        _effects.clear()
        _flames.clear()
        _eventLog.clear()
        tankFiredBombIds.clear()
        if (sim.nowMs > 0L) {
            for (i in 0 until sim.activeBombCount) {
                val b = sim.activeBombAt(i)
                if (b.pendingLaunchAtMs > 0L) {
                    tankFiredBombIds.add(b.id)
                }
            }
        }
        totalBombsPlaced = 0
        totalBombsExploded = 0
        totalBoxesDestroyed = 0
    }

    fun allowSeekFlameFallback(nowMs: Long): Boolean = nowMs <= seekFallbackUntilMs

    fun capturePreStep(sim: BattleSimulation) {
        boundSim = sim
        for (i in 0 until MAX_SESSION_SLOTS) {
            val s = sim.slots[i]
            prevPosX[i] = s.posX
            prevPosY[i] = s.posY
            prevGridRow[i] = if (s.hasSeat && s.isAlive) s.gridRow else -1
            prevGridCol[i] = if (s.hasSeat && s.isAlive) s.gridCol else -1
            prevAction[i] = s.action
            prevShipSpec[i] = s.stats.activeShipSpec
        }
        snapshotBoardBlocks(sim)
        resetFlameWaveVisited(sim)
    }

    private fun resetFlameWaveVisited(sim: BattleSimulation) {
        val total = sim.width * sim.height
        if (flameWaveVisited.size != total) {
            flameWaveVisited = BooleanArray(total)
        } else {
            flameWaveVisited.fill(false)
        }
        flameWaveTickMs = sim.nowMs
    }

    private fun snapshotBoardBlocks(sim: BattleSimulation) {
        val w = sim.width
        val h = sim.height
        val total = w * h
        if (boardWidth != w || boardHeight != h || prevBlockTileIds.size != total) {
            boardWidth = w
            boardHeight = h
            prevBlockTileIds = IntArray(total) { -1 }
            prevTileHps = IntArray(total)
        }
        val board = sim.board
        var idx = 0
        for (r in 0 until h) {
            for (c in 0 until w) {
                prevBlockTileIds[idx] = board.blockTileIdAt(r, c)
                prevTileHps[idx] = if (board.tileKindAt(r, c).destructible) board.tileHpAt(r, c) else 0
                idx++
            }
        }
    }

    private fun previousBlockTileIdAt(row: Int, col: Int): Int {
        if (row !in 0 until boardHeight || col !in 0 until boardWidth) return -1
        return prevBlockTileIds[row * boardWidth + col]
    }

    fun capturePostStep(sim: BattleSimulation) {
        val board = sim.board
        // 草丛被水柱炸毁后立即清理残留抖动动画；多血量强力箱被摧毁后清理受击震动动画
        if (_effects.isNotEmpty()) {
            _effects.removeAll { fx ->
                (fx is VisualEffect.TileShake && board.tileKindAt(fx.row, fx.col) != TileKind.PASSABLE_HIDE) ||
                    (fx is VisualEffect.BoxDamageShake && !board.tileKindAt(fx.row, fx.col).destructible)
            }
        }
        // 检测本 tick 受击扣血但尚未摧毁的多血量强力箱，触发原版 14 tick Shaken 过渡动画
        if (boardWidth == sim.width && boardHeight == sim.height && prevTileHps.size == boardWidth * boardHeight) {
            var idx = 0
            for (r in 0 until boardHeight) {
                for (c in 0 until boardWidth) {
                    val prevHp = prevTileHps[idx]
                    val prevBlockId = prevBlockTileIds[idx]
                    if (prevHp > 1 && board.tileKindAt(r, c).destructible) {
                        val curHp = board.tileHpAt(r, c)
                        val curBlockId = board.blockTileIdAt(r, c)
                        if (curHp in 1 until prevHp && curBlockId >= 0 && curBlockId == prevBlockId) {
                            _effects.removeAll { it is VisualEffect.BoxDamageShake && it.row == r && it.col == c }
                            _effects += VisualEffect.BoxDamageShake(
                                row = r,
                                col = c,
                                blockTileId = curBlockId,
                                hpBeforeHit = prevHp,
                            )
                        }
                    }
                    idx++
                }
            }
        }
        for (i in 0 until MAX_SESSION_SLOTS) {
            val s = sim.slots[i]
            currPosX[i] = s.posX
            currPosY[i] = s.posY
            // 大幅瞬移（如重生/重置）直接吸附，避免拉丝
            val teleported = abs(currPosX[i] - prevPosX[i]) > SimConfig.CELL_PX * 2 ||
                abs(currPosY[i] - prevPosY[i]) > SimConfig.CELL_PX * 2
            if (teleported) {
                prevPosX[i] = currPosX[i]
                prevPosY[i] = currPosY[i]
            } else if (s.hasSeat && s.isAlive) {
                val oldR = prevGridRow[i]
                val oldC = prevGridCol[i]
                val newR = s.gridRow
                val newC = s.gridCol
                if (oldR >= 0 && oldC >= 0 && (oldR != newR || oldC != newC)) {
                    val horizontalMove = newC != oldC
                    if (board.tileKindAt(oldR, oldC) == TileKind.PASSABLE_HIDE) {
                        triggerTileShake(board, oldR, oldC, horizontalMove, playAudio = (i == 0))
                    }
                    if (board.tileKindAt(newR, newC) == TileKind.PASSABLE_HIDE) {
                        triggerTileShake(board, newR, newC, horizontalMove, playAudio = (i == 0))
                    }
                }
            }
            if (!s.hasSeat || !s.isAlive || s.action != prevAction[i]) {
                actionElapsedTicks[i] = 0
            } else {
                actionElapsedTicks[i]++
            }
            if (!s.hasSeat || !s.isAlive || !s.isTrapped) {
                trappedElapsedMs[i] = -1f
            } else if (trappedElapsedMs[i] < 0f) {
                trappedElapsedMs[i] = 0f
            }
            if (!s.hasSeat || !s.isAlive || s.isRiding || !s.isRideAnimLocked(sim.nowMs)) {
                dismountShipSpec[i] = null
            }
            if (i == 0 && s.hasSeat && s.isAlive && s.isRiding && s.stats.activeShipSpec?.isTank == true) {
                if (prevShipSpec[i]?.isTank != true) {
                    // 对齐 CA.exe sub_65FFFE case 2：本地玩家骑上坦克时播 Wave/Itm_TankRide (153)
                    audio.playTankRide()
                }
                if (s.action in BotMoveDirection.RIDE_MOVE_BASE until BotMoveDirection.RIDE_IDLE_BASE) {
                    // 对齐 CA.exe CGOBomber_PlayMoveSound(0x462933)：本地玩家驾驶坦克移动（action 4..7）逐 tick 请求播 Wave/Itm_TankMove (152)，由单实例冷却闸门按音频时长节流
                    audio.playTankMove()
                }
            }
        }
        // 对齐 CA.exe（0x45xxxx 按键发射瞬间播 Wave/Itm_TankFire，随后 bombKickDelayMs 到期起飞滑行时在
        // CGameContext_ApplyBombSlideOrPlace / onBombLaunched 播 Wave/Cha_KickBomb）：
        // 检测本 tick 新入队的坦克待发射炮泡并立即触发发射音效。
        if (tankFiredBombIds.isNotEmpty()) {
            val activeIds = HashSet<Int>(sim.activeBombCount * 2 + 1)
            for (i in 0 until sim.activeBombCount) {
                activeIds.add(sim.activeBombAt(i).id)
            }
            tankFiredBombIds.retainAll(activeIds)
        }
        for (i in 0 until sim.activeBombCount) {
            val b = sim.activeBombAt(i)
            if (b.pendingLaunchAtMs > 0L && tankFiredBombIds.add(b.id)) {
                audio.playTankFire()
            }
        }
    }

    private fun triggerTileShake(
        board: bnbemu.server.sim.SimBoard,
        row: Int,
        col: Int,
        horizontalMove: Boolean,
        playAudio: Boolean,
    ) {
        val blockId = board.blockTileIdAt(row, col)
        val durationMs = tileShakeDurationMsProvider(blockId, horizontalMove).let {
            if (it > 0f) it else DEFAULT_TILE_SHAKE_MS
        }
        _effects.removeAll { it is VisualEffect.TileShake && it.row == row && it.col == col }
        _effects += VisualEffect.TileShake(
            row = row,
            col = col,
            blockTileId = blockId,
            horizontalMove = horizontalMove,
            durationMs = durationMs,
        )
        if (playAudio && blockId >= 0) {
            val name = ObjectTableCatalog.nameOf(blockId) ?: ""
            when {
                name.contains("Tent", ignoreCase = true) -> audio.playTileShake(isTent = true)
                name.contains("Herb", ignoreCase = true) ||
                    name.contains("Plant", ignoreCase = true) ||
                    name.contains("BasicBlock_pass", ignoreCase = true) ||
                    name.contains("Z_PassA", ignoreCase = true) -> audio.playTileShake(isTent = false)
            }
        }
    }

    /** 返回 `(row, col)` 当前正在播放的草丛/帐篷抖动特效；无则返回 `null`。 */
    fun findTileShake(row: Int, col: Int): VisualEffect.TileShake? {
        for (fx in _effects) {
            if (fx is VisualEffect.TileShake && fx.row == row && fx.col == col) {
                return fx
            }
        }
        return null
    }

    /** 返回 `(row, col)` 当前正在播放的多血量强力箱受击震动特效；无则返回 `null`。 */
    fun findBoxDamageShake(row: Int, col: Int): VisualEffect.BoxDamageShake? {
        for (fx in _effects) {
            if (fx is VisualEffect.BoxDamageShake && fx.row == row && fx.col == col) {
                return fx
            }
        }
        return null
    }

    /**
     * 当前动作已持续的逻辑时长（ms），对齐 `CA.exe CGameObject::SetAction (sub_451A8A)` 与
     * `CSpriteAnim_StepFrame (sub_47A7EC)`：动作切换时归零，动作保持时逐 tick（30ms）累加。
     *
     * 骑乘移动动作（`04..07 Ride` 与 `Ship/` `00..03 Move`）首帧延迟为 6 tick（180ms）且与静止帧同姿，
     * 因此起步与转向后先保持静止姿势漂移 6 tick 再进入后续动画帧。
     */
    fun actionElapsedMs(slotId: Int): Float =
        (actionElapsedTicks.getOrNull(slotId)?.coerceAtLeast(0) ?: 0) * SimConfig.CLIENT_TICK_MS.toFloat()

    fun trappedElapsedMs(slotId: Int): Float =
        trappedElapsedMs.getOrNull(slotId)?.takeIf { it >= 0f } ?: 0f

    fun interpPosX(slotId: Int, alpha: Float): Float {
        val a = alpha.coerceIn(0f, 1f)
        return prevPosX[slotId] + (currPosX[slotId] - prevPosX[slotId]) * a
    }

    fun interpPosY(slotId: Int, alpha: Float): Float {
        val a = alpha.coerceIn(0f, 1f)
        return prevPosY[slotId] + (currPosY[slotId] - prevPosY[slotId]) * a
    }

    fun updateEffects(dtMs: Float) {
        if (dtMs <= 0f) return
        for (i in trappedElapsedMs.indices) {
            if (trappedElapsedMs[i] >= 0f) {
                trappedElapsedMs[i] += dtMs
            }
        }
        if (_effects.isNotEmpty()) {
            val it = _effects.iterator()
            while (it.hasNext()) {
                val fx = it.next()
                fx.elapsedMs += dtMs
                if (fx.isFinished) it.remove()
            }
        }
        if (_flames.isNotEmpty()) {
            val it = _flames.iterator()
            while (it.hasNext()) {
                val flame = it.next()
                flame.elapsedMs += dtMs
                if (flame.isFinished) it.remove()
            }
        }
    }

    fun findSlidingBoxOffset(row: Int, col: Int): Pair<Float, Float>? {
        for (fx in _effects) {
            if (fx is VisualEffect.BoxSlide && fx.toRow == row && fx.toCol == col) {
                val t = (fx.elapsedMs / fx.durationMs).coerceIn(0f, 1f)
                val ox = (fx.fromCol - fx.toCol) * SimConfig.CELL_PX * (1f - t)
                val oy = (fx.fromRow - fx.toRow) * SimConfig.CELL_PX * (1f - t)
                return ox to oy
            }
        }
        return null
    }

    /** 返回正在滑行/发射中的水泡当前棋盘局部锚点 `(x, y)`；静止水泡返回 `null`。 */
    fun findSlidingBombAnchor(bombId: Int): Pair<Float, Float>? {
        for (fx in _effects) {
            if (fx is VisualEffect.BombSlide && fx.bombId == bombId) {
                return fx.currentAnchor()
            }
        }
        return null
    }

    /** 返回 `(row, col)` 处道具是否仍在等待方块碎裂动画播完（对齐 CA.exe `a1[31] != 0` 不渲染）。 */
    fun isItemPopWaiting(row: Int, col: Int): Boolean {
        for (fx in _effects) {
            if (fx is VisualEffect.ItemPopIn && fx.row == row && fx.col == col) {
                return fx.isWaiting
            }
        }
        return false
    }

    /** 返回 `(row, col)` 处道具爆出缩放动画进度 `[0f..1f]`；已完成或无动画时返回 `null`。 */
    fun findItemPopProgress(row: Int, col: Int): Float? {
        for (fx in _effects) {
            if (fx is VisualEffect.ItemPopIn && fx.row == row && fx.col == col) {
                return fx.progress
            }
        }
        return null
    }

    private fun pushLog(msg: String) {
        if (_eventLog.size >= MAX_LOG_LINES) {
            _eventLog.removeFirst()
        }
        _eventLog.addLast(msg)
    }

    private fun slotTag(slotId: Int): String = if (slotId == 0) "P0" else "B$slotId"

    override fun onBombPlaced(slotId: Int, bombId: Int, row: Int, col: Int, power: Int) {
        totalBombsPlaced++
        val wasPendingTank = tankFiredBombIds.remove(bombId)
        val isTank = boundSim?.slots?.getOrNull(slotId)?.stats?.activeShipSpec?.isTank == true
        if (isTank && !wasPendingTank) {
            audio.playTankFire()
        }
        audio.playBombPlace()
    }

    override fun onBombLaunched(
        slotId: Int,
        bombId: Int,
        originRow: Int,
        originCol: Int,
        landingRow: Int,
        landingCol: Int,
        launchDirIndex: Int,
        power: Int,
    ) {
        totalBombsPlaced++
        val alreadyPlayedTankFire = tankFiredBombIds.remove(bombId)
        if (!alreadyPlayedTankFire) {
            audio.playTankFire()
        }
        // 对齐 CA.exe CGameContext_ApplyBombSlideOrPlace(0x534C3D)：坦克炮泡开始滑行时播放与踢泡相同的 Wave/Cha_KickBomb
        audio.playBombKick()
        _effects.removeAll { it is VisualEffect.BombSlide && it.bombId == bombId }
        val slideMs = BattleSimulation.estimateClientBombSlideMs(originRow, originCol, landingRow, landingCol)
            .coerceAtLeast(SimConfig.CLIENT_TICK_MS)
        _effects += VisualEffect.BombSlide(
            bombId = bombId,
            fromRow = originRow,
            fromCol = originCol,
            toRow = landingRow,
            toCol = landingCol,
            durationMs = slideMs.toFloat(),
        )
        pushLog("${slotTag(slotId)} fired tank bomb ($originRow,$originCol)->($landingRow,$landingCol)")
    }

    override fun onBombKicked(
        slotId: Int,
        bombId: Int,
        fromRow: Int,
        fromCol: Int,
        toRow: Int,
        toCol: Int,
        dirIndex: Int,
        moveDurationMs: Long,
    ) {
        audio.playBombKick()
        _effects.removeAll { it is VisualEffect.BombSlide && it.bombId == bombId }
        val durationMs = moveDurationMs.coerceAtLeast(SimConfig.CLIENT_TICK_MS).toFloat()
        _effects += VisualEffect.BombSlide(
            bombId = bombId,
            fromRow = fromRow,
            fromCol = fromCol,
            toRow = toRow,
            toCol = toCol,
            durationMs = durationMs,
        )
        pushLog("${slotTag(slotId)} kicked bomb ($fromRow,$fromCol)->($toRow,$toCol)")
    }

    override fun onBombExploded(bombId: Int, ownerSlotId: Int, row: Int, col: Int, power: Int) {
        totalBombsExploded++
        _effects.removeAll { it is VisualEffect.BombSlide && it.bombId == bombId }
        audio.playBombExplode(multi = false)
        val sim = boundSim ?: return
        val board = sim.board
        val w = sim.width
        val h = sim.height
        if (flameWaveTickMs != sim.nowMs || flameWaveVisited.size != w * h) {
            resetFlameWaveVisited(sim)
        }
        val effPower = power.coerceAtLeast(1)
        val centerAction = (effPower.coerceIn(1, 15) - 1)
        val centerLen = (9 + centerAction).coerceAtMost(18)
        // 对齐 CA.exe sub_56371B / 0x564xxx：同波连锁爆炸共享 visited 网格，
        // 最先爆炸的水泡先占格并写入 CGOFlame，后续被引爆的水泡跳过已占格（保留先爆水柱在上层），
        // 但水柱传播本身仍继续穿透已占格以延伸到未覆盖区域。
        if (row in 0 until h && col in 0 until w) {
            val centerIdx = row * w + col
            if (!flameWaveVisited[centerIdx]) {
                flameWaveVisited[centerIdx] = true
                _flames += FlameCellAnim(
                    row = row,
                    col = col,
                    actionId = centerAction,
                    startFrame = 0,
                    frameCount = centerLen,
                )
            }
        }
        // 对齐 CA.exe sub_56371B：0=Left, 1=Up, 2=Right, 3=Down
        for (dir in 0 until 4) {
            val dr = FLAME_DIR_DR[dir]
            val dc = FLAME_DIR_DC[dir]
            var prevR = row
            var prevC = col
            for (step in 0 until effPower) {
                val r = row + dr * (step + 1)
                val c = col + dc * (step + 1)
                if (!board.canFlameStep(prevR, prevC, r, c, dir)) break
                val cellIdx = r * w + c
                if (!flameWaveVisited[cellIdx]) {
                    flameWaveVisited[cellIdx] = true
                    val rem = (effPower - step).coerceIn(1, 15)
                    val actionId = 15 * dir + rem + 14
                    _flames += FlameCellAnim(
                        row = r,
                        col = c,
                        actionId = actionId,
                        startFrame = -step,
                        frameCount = FLAME_ARM_FRAME_COUNT,
                    )
                }
                prevR = r
                prevC = c
            }
        }
    }

    override fun onBoxDestroyed(row: Int, col: Int, revealedItemSeq: Int, revealedItemType: Int, ownerSlotId: Int) {
        totalBoxesDestroyed++
        val destroyedBlockId = previousBlockTileIdAt(row, col)
        if (row in 0 until boardHeight && col in 0 until boardWidth) {
            val idx = row * boardWidth + col
            prevBlockTileIds[idx] = -1
            prevTileHps[idx] = 0
        }
        _effects.removeAll { it is VisualEffect.BoxDamageShake && it.row == row && it.col == col }
        val durationMs = boxBreakDurationMsProvider(destroyedBlockId).let {
            if (it > 0f) it else DEFAULT_BOX_BREAK_MS
        }
        _effects += VisualEffect.BoxBreak(
            row = row,
            col = col,
            blockTileId = destroyedBlockId,
            durationMs = durationMs,
        )
        if (revealedItemSeq >= 0) {
            _effects += VisualEffect.ItemPopIn(
                row = row,
                col = col,
                itemSeq = revealedItemSeq,
                delayMs = durationMs,
            )
        }
    }

    override fun onBoxPushed(slotId: Int, boxSeq: Int, fromRow: Int, fromCol: Int, toRow: Int, toCol: Int) {
        if (fromRow in 0 until boardHeight && fromCol in 0 until boardWidth &&
            toRow in 0 until boardHeight && toCol in 0 until boardWidth
        ) {
            val fromIdx = fromRow * boardWidth + fromCol
            val toIdx = toRow * boardWidth + toCol
            prevBlockTileIds[toIdx] = prevBlockTileIds[fromIdx]
            prevBlockTileIds[fromIdx] = -1
            prevTileHps[toIdx] = prevTileHps[fromIdx]
            prevTileHps[fromIdx] = 0
        }
        for (fx in _effects) {
            if (fx is VisualEffect.BoxDamageShake && fx.row == fromRow && fx.col == fromCol) {
                fx.row = toRow
                fx.col = toCol
            }
        }
        _effects += VisualEffect.BoxSlide(fromRow = fromRow, fromCol = fromCol, toRow = toRow, toCol = toCol)
        pushLog("${slotTag(slotId)} pushed box ($fromRow,$fromCol)->($toRow,$toCol)")
    }

    override fun onItemPicked(slotId: Int, row: Int, col: Int, itemSeq: Int, itemType: Int) {
        val isCoin = BattleAttrCatalog.itemCategory(itemType) == BattleItemCategory.LUCCI
        audio.playItemPick(isCoin = isCoin)
        val name = BattleAttrCatalog.itemSpec(itemType)?.name?.removePrefix("Item/") ?: "#$itemType"
        pushLog("${slotTag(slotId)} picked $name")
    }

    override fun onActorTrapped(slotId: Int, posX: Int, posY: Int, attackerSlotId: Int) {
        audio.playActorTrapped()
        if (slotId in trappedElapsedMs.indices) {
            trappedElapsedMs[slotId] = 0f
        }
        _effects += VisualEffect.RingPulse(
            worldX = posX + 20f,
            worldY = posY - 14f,
            r = 0.25f,
            g = 0.72f,
            b = 1.0f,
            maxRadius = 30f,
            placeholderOnly = true,
        )
        val by = if (attackerSlotId >= 0) " by ${slotTag(attackerSlotId)}" else ""
        pushLog("${slotTag(slotId)} TRAPPED$by")
    }

    override fun onActorRescued(slotId: Int, saverSlotId: Int, posX: Int, posY: Int) {
        audio.playActorReleased()
        if (slotId in trappedElapsedMs.indices) {
            trappedElapsedMs[slotId] = -1f
        }
        _effects += VisualEffect.BubblePop(
            posX = posX.toFloat(),
            posY = posY.toFloat(),
            killed = false,
        )
        _effects += VisualEffect.RingPulse(
            worldX = posX + 20f,
            worldY = posY - 14f,
            r = 0.4f,
            g = 1.0f,
            b = 0.6f,
            maxRadius = 28f,
            placeholderOnly = true,
        )
        pushLog("${slotTag(slotId)} rescued by ${slotTag(saverSlotId)}")
    }

    override fun onActorUsedNeedle(slotId: Int, posX: Int, posY: Int) {
        audio.playNeedleUse()
        audio.playActorReleased()
        if (slotId in trappedElapsedMs.indices) {
            trappedElapsedMs[slotId] = -1f
        }
        _effects += VisualEffect.BubblePop(
            posX = posX.toFloat(),
            posY = posY.toFloat(),
            killed = false,
        )
        _effects += VisualEffect.RingPulse(
            worldX = posX + 20f,
            worldY = posY - 14f,
            r = 1.0f,
            g = 0.95f,
            b = 0.35f,
            maxRadius = 30f,
            placeholderOnly = true,
        )
        pushLog("${slotTag(slotId)} used NEEDLE")
    }

    override fun onActorDismounted(slotId: Int, posX: Int, posY: Int) {
        if (slotId in dismountShipSpec.indices) {
            dismountShipSpec[slotId] = prevShipSpec[slotId]
        }
        _effects += VisualEffect.RingPulse(
            worldX = posX + 20f,
            worldY = posY - 14f,
            r = 1.0f,
            g = 0.65f,
            b = 0.2f,
            maxRadius = 28f,
            placeholderOnly = true,
        )
        pushLog("${slotTag(slotId)} dismounted")
    }

    fun dismountingShipSpec(slotId: Int): ShipSpec? = dismountShipSpec.getOrNull(slotId)

    override fun onActorThrewDart(
        slotId: Int,
        startX: Int,
        startY: Int,
        dirIndex: Int,
        rangePx: Int,
        targetBombId: Int,
        delayMs: Int,
    ) {
        audio.playDartThrow()
        _effects += VisualEffect.DartShot(
            startX = startX.toFloat(),
            startY = (startY - DART_START_Y_OFFSET_PX).toFloat(),
            dirIndex = dirIndex,
            rangePx = rangePx,
        )
        pushLog("${slotTag(slotId)} threw DART")
    }

    override fun onActorDied(slotId: Int, killerSlotId: Int) {
        audio.playActorDied()
        val slot = boundSim?.slots?.getOrNull(slotId)
        val deathX = (slot?.posX ?: currPosX[slotId]).toFloat()
        val deathY = (slot?.posY ?: currPosY[slotId]).toFloat()
        val bomberId = slot?.bomberId ?: 0
        val wasTrapped = slotId in trappedElapsedMs.indices && trappedElapsedMs[slotId] >= 0f
        if (slotId in trappedElapsedMs.indices) {
            trappedElapsedMs[slotId] = -1f
        }
        if (wasTrapped) {
            _effects += VisualEffect.BubblePop(
                posX = deathX,
                posY = deathY,
                killed = true,
            )
        }
        _effects += VisualEffect.ActorDie(
            slotId = slotId,
            bomberId = bomberId,
            posX = deathX,
            posY = deathY,
        )
        _effects += VisualEffect.RingPulse(
            worldX = deathX + 20f,
            worldY = deathY - 14f,
            r = 1.0f,
            g = 0.25f,
            b = 0.25f,
            maxRadius = 34f,
            placeholderOnly = true,
            durationMs = 480f,
        )
        val by = if (killerSlotId >= 0) " by ${slotTag(killerSlotId)}" else ""
        pushLog("${slotTag(slotId)} ELIMINATED$by")
    }

    override fun onMatchFinished(outcome: SimMatchOutcome) {
        val text = when (outcome) {
            is SimMatchOutcome.TeamWin -> if (outcome.teamId == 0) "MATCH END: ME WIN!" else "MATCH END: BOT WIN"
            SimMatchOutcome.Draw -> "MATCH END: DRAW"
        }
        pushLog(text)
    }

    companion object {
        private const val MAX_LOG_LINES = 6
        private const val FLAME_ARM_FRAME_COUNT = 19
        const val DEFAULT_BOX_BREAK_MS = 280f
        const val BOX_DAMAGE_SHAKE_MS = 14f * SimConfig.CLIENT_TICK_MS // 对齐 CA.exe sub_476E27/sub_4770DE: 14 tick × 30ms = 420ms
        const val DEFAULT_TILE_SHAKE_MS = 180f // 对齐 CA.exe Tile00/Herb00 ShakenHorz/ShakenVert: 6 tick × 30ms
        const val ITEM_POP_IN_MS = 150f // 对齐 CA.exe CGOItem_Init: 5 tick × 30ms
        const val DART_START_Y_OFFSET_PX = 20 // 对齐 CA.exe CGODart sub_44CBC9: SetPos(x, y - 20)
        const val DART_SPEED_PX_PER_MS = 1.0f // 对齐 CA.exe CGODart sub_452BC3: 每 30ms tick 推进 30px
        private val FLAME_DIR_DR = intArrayOf(0, -1, 0, 1) // Left, Up, Right, Down
        private val FLAME_DIR_DC = intArrayOf(-1, 0, 1, 0)

        /** 对齐 CA.exe `sub_4741C5`：单轴每 30ms tick 的水泡滑行/发射减速步长（px）。 */
        internal fun clientBombSlideStepPx(cur: Int, dst: Int): Int {
            val dist = abs(dst - cur)
            return when {
                dist > 520 -> 40
                dist > 152 -> (dist - 1) / 8 + 1
                dist > 20 -> 20
                else -> dist
            }
        }
    }
}
