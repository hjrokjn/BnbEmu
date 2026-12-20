package bnbemu.server.sim

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.InitialCellTile
import bnbemu.data.MapTemplate
import bnbemu.data.ObjectTableCatalog
import bnbemu.data.TileDirMask
import bnbemu.data.TileKind
import bnbemu.server.PrecomputedMapItems
import kotlin.collections.iterator

/**
 * 零锁、全原语数组实现的权威棋盘状态（由 [BattleSimulation] 持有）：
 * - 地形、火焰窗口、地面道具、地面陷阱全部使用定长扁平数组，所有空间查询均为 O(1) 无装箱；
 * - 火焰过期判定直接对比 `nowMs <= flameExpireAt[idx]`，无需 `HashMap` 与 `pruneExpiredFlames` 扫描；
 * - 火焰传播与连锁危险时间图全部复用预分配缓冲区，单帧零堆分配。
 */
class SimBoard(
    val width: Int,
    val height: Int,
    var flameWindowMs: Long = DEFAULT_FLAME_WINDOW_MS,
    var defaultBoxBreakMs: Long = SimConfig.DEFAULT_BOX_BREAK_MS,
    var enableBoxBreakDelay: Boolean = true,
) {
    val cellCount: Int = width * height

    private val tileKindOrd = ByteArray(cellCount)
    private val tileHp = ByteArray(cellCount)
    private val blockTileId = ShortArray(cellCount) { -1 }
    /** ground 层固定钉子/地刺格（与 block 层正交；箱子被炸开/推走后钉子依然保留）。 */
    private val pinTileAtCell = BooleanArray(cellCount)
    /** [TileKind.PASSABLE_HIDE] 格被水柱穿过时是否烧毁消失（草丛/植物 true，帐篷/冰屋 false）。 */
    private val passableDestroyOnFlame = BooleanArray(cellCount)
    /** [TileKind.PASSABLE_HIDE] 格当前是否隐藏其中的角色与水泡。 */
    private val passableHidesOccupants = BooleanArray(cellCount)
    /** 4-bit 角色移动/投射物/水柱方向通行掩码（[TileDirMask]）。 */
    private val passMoveMask = ByteArray(cellCount) { TileDirMask.ALL.toByte() }
    private val passProjectileMask = ByteArray(cellCount) { TileDirMask.ALL.toByte() }
    private val passFlameMask = ByteArray(cellCount) { TileDirMask.ALL.toByte() }
    /**
     * 可移动箱子在客户端 `CGameMap` 数组 (`map + 0x19A23C + 4*seq`) 中的 0-based 序号（非可推箱为 `-1`）。
     * 开局按行主序 (`row * width + col`) 为所有 [TileKind.MOVABLE_BOX] 顺序编号，与 CA.exe `LoadMap` 完全一致；
     * 推箱位移时随箱子迁移至目标格，被炸毁/电钻清除时归 `-1`。
     */
    private val movableBoxSeqAtCell = IntArray(cellCount) { -1 }
    /** 可移动箱子单格滑行动画结束时刻（ms）；`nowMs < boxSlideUntilAtCell[idx]` 时客户端 `sub_54CABA` 拒绝再次推动该箱。 */
    private val boxSlideUntilAtCell = LongArray(cellCount)
    /** 正在播放 `Broken` 破坏动画的方块碰撞解锁时刻（ms）与紧凑活跃列表（零堆分配推进）。 */
    private val breakingBoxUntilAtCell = LongArray(cellCount)
    private val breakingBoxCells = IntArray(cellCount)
    private val breakingBoxPosInList = IntArray(cellCount) { -1 }
    var activeBreakingBoxCount: Int = 0
        private set
    private val hiddenItemSeq = ShortArray(cellCount) { -1 }
    private val hiddenItemType = ShortArray(cellCount) { -1 }

    /** 单格火焰过期时间（ms）；`Long.MIN_VALUE` 表示无火，活跃当且仅当 `nowMs <= flameExpireAt[idx]`。 */
    private val flameExpireAt = LongArray(cellCount) { Long.MIN_VALUE }
    /** 制造当前火焰的槽位编号（`-1` 表示未知/环境），用于进化与 RL 击杀归因。 */
    private val flameOwnerAt = ByteArray(cellCount) { -1 }

    /** 地面陷阱类型（`-1` 表示无障碍）。 */
    private val obstacleAtCell = ShortArray(cellCount) { -1 }

    /** 地面道具空间索引（O(1) 查格 + 紧凑列表零分配遍历）。 */
    private val itemSeqAtCell = IntArray(cellCount) { -1 }
    private val itemTypeAtCell = IntArray(cellCount) { -1 }
    private val itemSpawnedAtCell = LongArray(cellCount)
    private val activeItemCells = IntArray(cellCount)
    private val activeItemPosInList = IntArray(cellCount) { -1 }
    var activeItemCount: Int = 0
        private set

    /** 已揭示过的 itemSeq 集合（0..1023 走零装箱位图，超出走溢出集）。 */
    private val revealedFast = BooleanArray(SEQ_FAST_LIMIT)
    private var revealedOverflow: HashSet<Int>? = null

    /** 预计算 itemSeq -> itemType 权威表（0..1023 走 O(1) 数组，超出走溢出表）。 */
    private val itemTypeBySeqFast = ShortArray(SEQ_FAST_LIMIT) { -1 }
    private var itemTypeBySeqOverflow: HashMap<Int, Int>? = null

    /** 可复用的水柱格输出缓冲区（每次 [explodeAt] / [computeFlameCellsInto] 覆盖前 `count` 项）。 */
    val flameScratch = IntArray(cellCount)

    // 两阶段波次引爆缓冲区（对齐 CA.exe sub_565E9F: Phase 1 展开并截断全波水柱，Phase 2 统一清道具与消块）
    private val waveMark = ByteArray(cellCount)
    private val waveOpenCells = IntArray(cellCount)
    private val waveOpenOwners = IntArray(cellCount)
    private val waveBlockedCells = IntArray(cellCount)
    private val waveBlockedOwners = IntArray(cellCount)
    internal var waveOpenCount: Int = 0
        private set
    private var waveBlockedCount: Int = 0

    /** 可复用的逐格危险时间图缓冲区（行主序 `width * height`）。 */
    val dangerBuf = IntArray(cellCount) { DANGER_SAFE }

    // DangerMap 预分配工作区（零 GC）
    private val dangerBombCells = IntArray(MAX_DANGER_BOMBS)
    private val dangerBlastOffsets = IntArray(MAX_DANGER_BOMBS)
    private val dangerBlastLens = IntArray(MAX_DANGER_BOMBS)
    private val dangerExpire = LongArray(MAX_DANGER_BOMBS)
    private val dangerBlastFlat = IntArray(MAX_DANGER_BOMBS * 64)

    fun inBounds(row: Int, col: Int): Boolean = row in 0 until height && col in 0 until width

    fun cellIndex(row: Int, col: Int): Int = row * width + col

    fun rowOf(cellIndex: Int): Int = cellIndex / width

    fun colOf(cellIndex: Int): Int = cellIndex % width

    /** 从初始地形与预计算道具重置整张棋盘（复用全部数组，适合 RL reset 高频调用）。 */
    fun reset(
        initialTiles: Array<InitialCellTile>,
        precomputedItems: PrecomputedMapItems = PrecomputedMapItems.EMPTY,
    ) {
        clearDynamicState()
        itemTypeBySeqFast.fill(-1)
        itemTypeBySeqOverflow?.clear()

        for ((seq, type) in precomputedItems.itemTypeBySeq) {
            putItemTypeBySeq(seq, type)
        }

        val hiddenArr = precomputedItems.cellHiddenItems
        var nextMovableBoxSeq = 0
        for (idx in 0 until cellCount) {
            val src = initialTiles.getOrNull(idx) ?: InitialCellTile.EMPTY
            val hidden = hiddenArr.getOrNull(idx)
            tileKindOrd[idx] = src.kind.ordinal.toByte()
            tileHp[idx] = src.durability.coerceIn(0, 127).toByte()
            blockTileId[idx] = src.blockTileId.toShort()
            pinTileAtCell[idx] = src.isPinTile
            passableDestroyOnFlame[idx] = src.kind == TileKind.PASSABLE_HIDE && src.destroyOnFlame
            passableHidesOccupants[idx] = src.kind == TileKind.PASSABLE_HIDE && src.hidesOccupants
            passMoveMask[idx] = (src.passMoveMask and TileDirMask.ALL).toByte()
            passProjectileMask[idx] = (src.passProjectileMask and TileDirMask.ALL).toByte()
            passFlameMask[idx] = (src.passFlameMask and TileDirMask.ALL).toByte()
            movableBoxSeqAtCell[idx] = if (src.kind == TileKind.MOVABLE_BOX) nextMovableBoxSeq++ else -1
            boxSlideUntilAtCell[idx] = 0L
            hiddenItemSeq[idx] = (hidden?.itemSeq ?: -1).toShort()
            hiddenItemType[idx] = (hidden?.itemType ?: -1).toShort()
        }

        for (entry in precomputedItems.initialGroundItems) {
            if (entry.itemSeq >= 0 && inBounds(entry.row, entry.col)) {
                val idx = cellIndex(entry.row, entry.col)
                if (placeGroundItemAtCell(idx, entry.itemSeq, entry.itemType, 0L)) {
                    markRevealed(entry.itemSeq)
                }
            }
        }
    }

    fun clearDynamicState() {
        flameExpireAt.fill(Long.MIN_VALUE)
        flameOwnerAt.fill(-1)
        obstacleAtCell.fill(-1)
        boxSlideUntilAtCell.fill(0L)
        for (i in 0 until activeBreakingBoxCount) {
            val idx = breakingBoxCells[i]
            breakingBoxUntilAtCell[idx] = 0L
            breakingBoxPosInList[idx] = -1
        }
        activeBreakingBoxCount = 0
        for (i in 0 until activeItemCount) {
            val idx = activeItemCells[i]
            itemSeqAtCell[idx] = -1
            itemTypeAtCell[idx] = -1
            itemSpawnedAtCell[idx] = 0L
            activeItemPosInList[idx] = -1
        }
        activeItemCount = 0
        revealedFast.fill(false)
        revealedOverflow?.clear()
        waveMark.fill(WAVE_NONE)
        waveOpenCount = 0
        waveBlockedCount = 0
    }

    // ========================================================================
    // 地形查询与动态变更 (全部 O(1) 无锁)
    // ========================================================================

    fun tileKindAt(row: Int, col: Int): TileKind {
        if (!inBounds(row, col)) return TileKind.WALL
        return TILE_KINDS[tileKindOrd[cellIndex(row, col)].toInt()]
    }

    fun tileKindAtIndex(idx: Int): TileKind = TILE_KINDS[tileKindOrd[idx].toInt()]

    fun isWalkable(row: Int, col: Int): Boolean = tileKindAt(row, col).walkable

    fun isDestructible(row: Int, col: Int): Boolean = tileKindAt(row, col).destructible

    /** 该格当前是否为可隐藏角色与水泡的 [TileKind.PASSABLE_HIDE] 方块（草丛/帐篷/冰屋等；被炸毁后返回 `false`）。 */
    fun isHideTileAt(row: Int, col: Int): Boolean {
        if (!inBounds(row, col)) return false
        val idx = cellIndex(row, col)
        return tileKindOrd[idx] == TILE_PASSABLE_HIDE_ORD && passableHidesOccupants[idx]
    }

    /** 4-bit 角色移动方向通行掩码（[TileDirMask]；越界返回 [TileDirMask.NONE]）。 */
    fun moveMaskAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return TileDirMask.NONE
        return passMoveMask[cellIndex(row, col)].toInt() and TileDirMask.ALL
    }

    /** 4-bit 投射物/踢泡/飞镖方向通行掩码（[TileDirMask]；越界返回 [TileDirMask.NONE]）。 */
    fun projectileMaskAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return TileDirMask.NONE
        return passProjectileMask[cellIndex(row, col)].toInt() and TileDirMask.ALL
    }

    /** 4-bit 水柱传播方向通行掩码（[TileDirMask]；越界返回 [TileDirMask.NONE]）。 */
    fun flameMaskAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return TileDirMask.NONE
        return passFlameMask[cellIndex(row, col)].toInt() and TileDirMask.ALL
    }

    /**
     * 判定水柱沿 [dirIndex]（`0=Left, 1=Up, 2=Right, 3=Down`）能否从 `(fromRow, fromCol)` 传播到相邻格 `(toRow, toCol)`。
     * 同时校验起点的离开掩码（`sub_478433`）、目标格 `blocksFlame` 与目标格的进入掩码（`sub_478472`）。
     */
    fun canFlameStep(fromRow: Int, fromCol: Int, toRow: Int, toCol: Int, dirIndex: Int): Boolean {
        if (!inBounds(fromRow, fromCol) || !inBounds(toRow, toCol)) return false
        val fromMask = passFlameMask[cellIndex(fromRow, fromCol)].toInt() and TileDirMask.ALL
        if (!TileDirMask.allowsExit(fromMask, dirIndex)) return false
        val toIdx = cellIndex(toRow, toCol)
        if (TILE_KINDS[tileKindOrd[toIdx].toInt()].blocksFlame) return false
        val toMask = passFlameMask[toIdx].toInt() and TileDirMask.ALL
        return TileDirMask.allowsEnter(toMask, dirIndex)
    }

    /**
     * 判定投射物（飞镖/踢泡）沿 [dirIndex]（`0=Left, 1=Up, 2=Right, 3=Down`）能否穿过 `(fromRow, fromCol) -> (toRow, toCol)` 边界。
     */
    fun canProjectileStep(fromRow: Int, fromCol: Int, toRow: Int, toCol: Int, dirIndex: Int): Boolean {
        if (!inBounds(fromRow, fromCol) || !inBounds(toRow, toCol)) return false
        val fromMask = passProjectileMask[cellIndex(fromRow, fromCol)].toInt() and TileDirMask.ALL
        if (!TileDirMask.allowsExit(fromMask, dirIndex)) return false
        val toMask = passProjectileMask[cellIndex(toRow, toCol)].toInt() and TileDirMask.ALL
        return TileDirMask.allowsEnter(toMask, dirIndex)
    }

    /** 是否为可破坏箱子或正在碎裂的箱子残骸（供穿箱载具 `canPassBox` 与 `alreadyInCell` 脱离判定）。 */
    fun isBoxOrBreaking(row: Int, col: Int): Boolean {
        val kind = tileKindAt(row, col)
        return kind.destructible || kind == TileKind.BREAKING_BOX
    }

    /** 按 `blockTileId` 解析破箱 `Broken` 动画阻挡时长（ms）；优先查 `ObjectTable.bin` 精确逐砖帧数。 */
    fun resolveBoxBreakDurationMs(blockId: Int): Long {
        if (!enableBoxBreakDelay) return 0L
        if (blockId >= 0) {
            val exact = ObjectTableCatalog.brokenDurationMsOf(blockId)
            if (exact > 0L) return exact
        }
        return defaultBoxBreakMs.coerceAtLeast(0L)
    }

    /** 查询指定格当前完好箱子若被炸毁时的 `Broken` 动画阻挡时长（ms，非可破坏格返回 `0L`）。 */
    fun boxBreakDurationMsAt(row: Int, col: Int): Long {
        if (!inBounds(row, col)) return 0L
        val idx = cellIndex(row, col)
        if (!TILE_KINDS[tileKindOrd[idx].toInt()].destructible) return 0L
        return resolveBoxBreakDurationMs(blockTileId[idx].toInt())
    }

    /** 查询正在播放 `Broken` 动画格距解锁通行的剩余毫秒数（非破箱中或越界返回 `0`）。 */
    fun boxBreakRemainingMsAt(row: Int, col: Int, nowMs: Long): Int {
        if (!inBounds(row, col)) return 0
        val idx = cellIndex(row, col)
        if (tileKindOrd[idx] != TILE_BREAKING_BOX_ORD) return 0
        val rem = breakingBoxUntilAtCell[idx] - nowMs
        return if (rem <= 0L) 0 else rem.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * 推进正在播放 `Broken` 破坏动画的方块格（对齐 CA.exe `sub_476E27` / `sub_4770DE`）：
     * 到达解锁时刻（`nowMs >= breakingBoxUntilAtCell[idx]`）后清除碰撞阻挡并翻回 [TileKind.EMPTY]。
     *
     * @return 本次解锁通行的方块格数量。
     */
    fun advanceBreakingBoxes(nowMs: Long): Int {
        var finished = 0
        var i = 0
        while (i < activeBreakingBoxCount) {
            val idx = breakingBoxCells[i]
            if (nowMs >= breakingBoxUntilAtCell[idx]) {
                clearBreakingBoxAtIndex(idx)
                if (tileKindOrd[idx] == TILE_BREAKING_BOX_ORD) {
                    tileKindOrd[idx] = TILE_EMPTY_ORD
                }
                finished++
            } else {
                i++
            }
        }
        return finished
    }

    fun tileHpAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return 0
        return tileHp[cellIndex(row, col)].toInt()
    }

    fun blockTileIdAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return -1
        return blockTileId[cellIndex(row, col)].toInt()
    }

    fun isPinTileAt(row: Int, col: Int): Boolean =
        inBounds(row, col) && pinTileAtCell[cellIndex(row, col)]

    fun isPinTileAtIndex(idx: Int): Boolean =
        idx in 0 until cellCount && pinTileAtCell[idx]

    /**
     * 沿 `(fromRow, fromCol) -> (toRow, toCol)` 的正交射线（含首尾）查找第一颗固定钉子格。
     * 命中返回打包坐标 `(row shl 16) or col`（无堆分配），未命中或非正交路径返回 `-1`。
     */
    fun findFirstPinTileOnRay(fromRow: Int, fromCol: Int, toRow: Int, toCol: Int): Int {
        val dr = toRow - fromRow
        val dc = toCol - fromCol
        if (dr != 0 && dc != 0) return -1
        val stepR = dr.compareTo(0)
        val stepC = dc.compareTo(0)
        val steps = kotlin.math.max(kotlin.math.abs(dr), kotlin.math.abs(dc))
        for (s in 0..steps) {
            val r = fromRow + stepR * s
            val c = fromCol + stepC * s
            if (!inBounds(r, c)) break
            if (pinTileAtCell[cellIndex(r, c)]) {
                return (r shl 16) or (c and 0xFFFF)
            }
        }
        return -1
    }

    fun movableBoxSeqAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return -1
        return movableBoxSeqAtCell[cellIndex(row, col)]
    }

    fun isMovableBoxSliding(row: Int, col: Int, nowMs: Long): Boolean {
        if (!inBounds(row, col)) return false
        val idx = cellIndex(row, col)
        return tileKindOrd[idx] == TILE_MOVABLE_BOX_ORD && nowMs < boxSlideUntilAtCell[idx]
    }

    fun boxSlideRemainingMsAt(row: Int, col: Int, nowMs: Long): Int {
        if (!inBounds(row, col)) return 0
        val idx = cellIndex(row, col)
        if (tileKindOrd[idx] != TILE_MOVABLE_BOX_ORD) return 0
        val rem = boxSlideUntilAtCell[idx] - nowMs
        return if (rem <= 0L) 0 else rem.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * 棋盘侧判定目标格 `(row, col)` 是否允许被可移动箱子推入（不含水泡与角色占位，这两项由 [BattleSimulation] 校验）：
     * 对齐 CA.exe `sub_54CABA` / `sub_5618B3` / `sub_56133D`：
     * - 界内、地板或可穿行草丛 (`walkable`)；
     * - 无地面陷阱/障碍物 (`obstacleAtCell < 0`)；
     * - 无不可覆盖特殊道具 (`itemType == 138 || 139` 阻挡，常规地面道具会被压毁)。
     */
    fun canMovableBoxEnterCell(row: Int, col: Int): Boolean {
        if (!inBounds(row, col)) return false
        val idx = cellIndex(row, col)
        if (!TILE_KINDS[tileKindOrd[idx].toInt()].walkable) return false
        if (obstacleAtCell[idx] >= 0) return false
        if (itemSeqAtCell[idx] >= 0) {
            val t = itemTypeAtCell[idx]
            if (t == UNOVERRIDABLE_ITEM_TYPE || t == UNOVERRIDABLE_ITEM_TYPE_ALT) return false
        }
        return true
    }

    fun onBoxDestroyed(row: Int, col: Int, nowMs: Long = -1L) {
        if (!inBounds(row, col)) return
        val idx = cellIndex(row, col)
        val kind = TILE_KINDS[tileKindOrd[idx].toInt()]
        if (kind == TileKind.BOX || kind == TileKind.MOVABLE_BOX) {
            val breakDurationMs = if (nowMs >= 0L) resolveBoxBreakDurationMs(blockTileId[idx].toInt()) else 0L
            tileHp[idx] = 0
            blockTileId[idx] = -1
            movableBoxSeqAtCell[idx] = -1
            boxSlideUntilAtCell[idx] = 0L
            hiddenItemSeq[idx] = -1
            hiddenItemType[idx] = -1
            if (breakDurationMs > 0L) {
                markBreakingBoxAtIndex(idx, nowMs + breakDurationMs)
            } else {
                clearBreakingBoxAtIndex(idx)
                tileKindOrd[idx] = TILE_EMPTY_ORD
            }
        } else if (kind == TileKind.WALL) {
            clearBreakingBoxAtIndex(idx)
            tileKindOrd[idx] = TILE_EMPTY_ORD
            tileHp[idx] = 0
            blockTileId[idx] = -1
            movableBoxSeqAtCell[idx] = -1
            boxSlideUntilAtCell[idx] = 0L
            hiddenItemSeq[idx] = -1
            hiddenItemType[idx] = -1
        }
    }

    fun onBoxMoved(
        fromRow: Int,
        fromCol: Int,
        toRow: Int,
        toCol: Int,
        slideUntilMs: Long = 0L,
        explicitBoxSeq: Int = -1,
    ) {
        if (!inBounds(fromRow, fromCol) || !inBounds(toRow, toCol)) return
        val srcIdx = cellIndex(fromRow, fromCol)
        val dstIdx = cellIndex(toRow, toCol)
        if (srcIdx == dstIdx) return
        val movedHp = tileHp[srcIdx].toInt().let { if (it > 0) it else 1 }.toByte()
        val movedBlockId = blockTileId[srcIdx]
        val movedBoxSeq = movableBoxSeqAtCell[srcIdx].let { if (it >= 0) it else explicitBoxSeq }
        val movedSeq = hiddenItemSeq[srcIdx]
        val movedType = hiddenItemType[srcIdx]
        tileKindOrd[srcIdx] = TILE_EMPTY_ORD
        clearBreakingBoxAtIndex(srcIdx)
        tileHp[srcIdx] = 0
        blockTileId[srcIdx] = -1
        movableBoxSeqAtCell[srcIdx] = -1
        boxSlideUntilAtCell[srcIdx] = 0L
        hiddenItemSeq[srcIdx] = -1
        hiddenItemType[srcIdx] = -1

        // 对齐客户端 CA.exe 0x00565110: 推箱盖住目标格时同步销毁该格原地面道具
        if (itemSeqAtCell[dstIdx] >= 0) {
            removeGroundItemAtIndex(dstIdx)
        }

        clearBreakingBoxAtIndex(dstIdx)
        tileKindOrd[dstIdx] = TILE_MOVABLE_BOX_ORD
        tileHp[dstIdx] = movedHp
        blockTileId[dstIdx] = movedBlockId
        movableBoxSeqAtCell[dstIdx] = movedBoxSeq
        boxSlideUntilAtCell[dstIdx] = slideUntilMs
        hiddenItemSeq[dstIdx] = movedSeq
        hiddenItemType[dstIdx] = movedType
        passableDestroyOnFlame[dstIdx] = false
        passableHidesOccupants[dstIdx] = false
        passMoveMask[dstIdx] = TileDirMask.ALL.toByte()
        passProjectileMask[dstIdx] = TileDirMask.ALL.toByte()
        passFlameMask[dstIdx] = TileDirMask.ALL.toByte()
    }

    fun onDrill(row: Int, col: Int, nowMs: Long, sink: BattleEventSink? = null, ownerSlotId: Int = -1) {
        if (!inBounds(row, col)) return
        val idx = cellIndex(row, col)
        val kind = TILE_KINDS[tileKindOrd[idx].toInt()]
        if (kind.destructible) {
            destroyBoxAndReveal(row, col, idx, nowMs, ownerSlotId, sink)
        }
        obstacleAtCell[idx] = -1
    }

    fun snapshotTiles(): List<TileKind> = ArrayList<TileKind>(cellCount).apply {
        for (i in 0 until cellCount) add(TILE_KINDS[tileKindOrd[i].toInt()])
    }

    // ========================================================================
    // 精确十字水柱传播、火焰窗口与零分配危险时间图
    // ========================================================================

    /** 将水柱格写入 [outBuf][outOffset]，返回写入数量。 */
    fun computeFlameCellsInto(
        centerRow: Int,
        centerCol: Int,
        power: Int,
        outBuf: IntArray = flameScratch,
        outOffset: Int = 0,
    ): Int {
        if (!inBounds(centerRow, centerCol)) return 0
        val effPower = power.coerceAtLeast(1)
        var count = 0
        outBuf[outOffset + count++] = cellIndex(centerRow, centerCol)
        for (d in 0 until 4) {
            val dr = DIR_DR[d]
            val dc = DIR_DC[d]
            val maskDir = DIR_TO_MASK_INDEX[d]
            var prevR = centerRow
            var prevC = centerCol
            for (step in 1..effPower) {
                val r = centerRow + dr * step
                val c = centerCol + dc * step
                if (!canFlameStep(prevR, prevC, r, c, maskDir)) break
                outBuf[outOffset + count++] = cellIndex(r, c)
                prevR = r
                prevC = c
            }
        }
        return count
    }

    fun computeFlameCells(centerRow: Int, centerCol: Int, power: Int): List<Int> {
        val count = computeFlameCellsInto(centerRow, centerCol, power)
        val out = ArrayList<Int>(count)
        for (i in 0 until count) out.add(flameScratch[i])
        return out
    }

    /** 获取当前引爆波次中第 [index] 个水柱格的扁平格下标。 */
    internal fun waveOpenCellAt(index: Int): Int = waveOpenCells[index]

    /**
     * 开始一轮两阶段波次引爆（对齐客户端 `CA.exe sub_565E9F`）：
     * - Phase 1 调用一次或多次 [expandExplosionWave]，在**不破坏箱子**的前提下计算整波 BFS 水柱与阻挡边界；
     * - Phase 2 调用 [commitExplosionWave]，统一写入火焰窗口、烧毁旧地面道具并结算阻挡箱耐久/破箱。
     */
    internal fun beginExplosionWave() {
        for (i in 0 until waveOpenCount) waveMark[waveOpenCells[i]] = WAVE_NONE
        for (i in 0 until waveBlockedCount) waveMark[waveBlockedCells[i]] = WAVE_NONE
        waveOpenCount = 0
        waveBlockedCount = 0
    }

    /**
     * Phase 1：在当前未变更的棋盘地形上展开一颗水泡的十字水柱，并记录首碰的阻挡格（不立即拆箱）。
     */
    internal fun expandExplosionWave(
        centerRow: Int,
        centerCol: Int,
        power: Int,
        ownerSlotId: Int = -1,
    ) {
        if (!inBounds(centerRow, centerCol)) return
        val centerIdx = cellIndex(centerRow, centerCol)
        if (waveMark[centerIdx] == WAVE_NONE) {
            waveMark[centerIdx] = WAVE_OPEN
            waveOpenOwners[waveOpenCount] = ownerSlotId
            waveOpenCells[waveOpenCount++] = centerIdx
        }
        val effPower = power.coerceAtLeast(1)
        for (d in 0 until 4) {
            val dr = DIR_DR[d]
            val dc = DIR_DC[d]
            val maskDir = DIR_TO_MASK_INDEX[d]
            var prevIdx = centerIdx
            for (step in 1..effPower) {
                val prevMask = passFlameMask[prevIdx].toInt() and TileDirMask.ALL
                if (!TileDirMask.allowsExit(prevMask, maskDir)) break
                val r = centerRow + dr * step
                val c = centerCol + dc * step
                if (!inBounds(r, c)) break
                val idx = cellIndex(r, c)
                val mark = waveMark[idx]
                if (mark == WAVE_BLOCKED) break
                if (TILE_KINDS[tileKindOrd[idx].toInt()].blocksFlame) {
                    waveMark[idx] = WAVE_BLOCKED
                    waveBlockedOwners[waveBlockedCount] = ownerSlotId
                    waveBlockedCells[waveBlockedCount++] = idx
                    break
                }
                val dstMask = passFlameMask[idx].toInt() and TileDirMask.ALL
                if (!TileDirMask.allowsEnter(dstMask, maskDir)) break
                if (mark == WAVE_NONE) {
                    waveMark[idx] = WAVE_OPEN
                    waveOpenOwners[waveOpenCount] = ownerSlotId
                    waveOpenCells[waveOpenCount++] = idx
                }
                prevIdx = idx
            }
        }
    }

    /**
     * Phase 2：提交整波水柱结果，写入 [flameExpireAt]、烧毁火焰格旧道具，并对每处首碰箱格统一扣血/破箱一次。
     *
     * @return 本波次覆盖的开放水柱格总数（并同步写入 [flameScratch][0 until returnValue]）。
     */
    internal fun commitExplosionWave(
        nowMs: Long,
        sink: BattleEventSink? = null,
    ): Int {
        val openCount = waveOpenCount
        val expiresAt = nowMs + flameWindowMs

        for (i in 0 until openCount) {
            val idx = waveOpenCells[i]
            flameScratch[i] = idx
            val prev = flameExpireAt[idx]
            if (expiresAt >= prev) {
                flameExpireAt[idx] = expiresAt
                flameOwnerAt[idx] = waveOpenOwners[i].toByte()
            }
            if (itemSeqAtCell[idx] >= 0 && itemSpawnedAtCell[idx] < nowMs) {
                removeGroundItemAtIndex(idx)
            }
            // 对齐 CA.exe 0x56647A：水柱穿过可烧毁的 PASSABLE_HIDE（草丛/植物）时直接消除
            if (tileKindOrd[idx] == TILE_PASSABLE_HIDE_ORD && passableDestroyOnFlame[idx]) {
                tileKindOrd[idx] = TILE_EMPTY_ORD
                blockTileId[idx] = -1
                passableDestroyOnFlame[idx] = false
                passableHidesOccupants[idx] = false
                passMoveMask[idx] = TileDirMask.ALL.toByte()
                passProjectileMask[idx] = TileDirMask.ALL.toByte()
                passFlameMask[idx] = TileDirMask.ALL.toByte()
            }
            waveMark[idx] = WAVE_NONE
        }

        for (i in 0 until waveBlockedCount) {
            val idx = waveBlockedCells[i]
            val kind = TILE_KINDS[tileKindOrd[idx].toInt()]
            if (kind == TileKind.BOX || kind == TileKind.MOVABLE_BOX) {
                val hp = tileHp[idx].toInt()
                if (hp > 1) {
                    tileHp[idx] = (hp - 1).toByte()
                } else {
                    destroyBoxAndReveal(rowOf(idx), colOf(idx), idx, nowMs, waveBlockedOwners[i], sink)
                }
            }
            waveMark[idx] = WAVE_NONE
        }

        waveOpenCount = 0
        waveBlockedCount = 0
        return openCount
    }

    /**
     * 单泡水泡引爆登记（零堆分配，内部走 [beginExplosionWave] → [expandExplosionWave] → [commitExplosionWave]）：
     * 1. 计算精确十字水柱并写入 [flameScratch][0 until count] 与 [flameExpireAt]；
     * 2. 烧毁火焰格上先前存在的地面道具（`spawnedAtMs < nowMs`）；
     * 3. 扣减四向首个可破坏方块的耐久，归零时清为空地并揭示隐藏道具（触发 [sink] 的 `onBoxDestroyed`）。
     *
     * @return 本次火焰格数量（写入在 [flameScratch][0 until returnValue]）。
     */
    fun explodeAt(
        centerRow: Int,
        centerCol: Int,
        power: Int,
        nowMs: Long,
        ownerSlotId: Int = -1,
        sink: BattleEventSink? = null,
    ): Int {
        beginExplosionWave()
        expandExplosionWave(centerRow, centerCol, power, ownerSlotId)
        return commitExplosionWave(nowMs, sink)
    }

    private fun destroyBoxAndReveal(
        row: Int,
        col: Int,
        idx: Int,
        nowMs: Long,
        ownerSlotId: Int,
        sink: BattleEventSink?,
    ) {
        val seq = hiddenItemSeq[idx].toInt()
        val type = hiddenItemType[idx].toInt()
        val breakDurationMs = resolveBoxBreakDurationMs(blockTileId[idx].toInt())
        tileHp[idx] = 0
        blockTileId[idx] = -1
        movableBoxSeqAtCell[idx] = -1
        boxSlideUntilAtCell[idx] = 0L
        hiddenItemSeq[idx] = -1
        hiddenItemType[idx] = -1
        if (breakDurationMs > 0L) {
            markBreakingBoxAtIndex(idx, nowMs + breakDurationMs)
        } else {
            clearBreakingBoxAtIndex(idx)
            tileKindOrd[idx] = TILE_EMPTY_ORD
        }

        var revealedSeq = -1
        var revealedType = -1
        if (seq >= 0 && type >= 0 && canPlaceGroundItemAtCell(idx) && markRevealed(seq)) {
            placeGroundItemAtCell(idx, seq, type, nowMs)
            revealedSeq = seq
            revealedType = type
        }
        sink?.onBoxDestroyed(row, col, revealedSeq, revealedType, ownerSlotId)
    }

    private fun markBreakingBoxAtIndex(idx: Int, expireAtMs: Long) {
        tileKindOrd[idx] = TILE_BREAKING_BOX_ORD
        breakingBoxUntilAtCell[idx] = expireAtMs
        if (breakingBoxPosInList[idx] < 0) {
            breakingBoxPosInList[idx] = activeBreakingBoxCount
            breakingBoxCells[activeBreakingBoxCount++] = idx
        }
    }

    private fun clearBreakingBoxAtIndex(idx: Int) {
        val pos = breakingBoxPosInList[idx]
        if (pos >= 0) {
            val lastIdx = breakingBoxCells[--activeBreakingBoxCount]
            if (pos < activeBreakingBoxCount) {
                breakingBoxCells[pos] = lastIdx
                breakingBoxPosInList[lastIdx] = pos
            }
            breakingBoxPosInList[idx] = -1
        }
        breakingBoxUntilAtCell[idx] = 0L
    }

    fun isCellOnFlame(row: Int, col: Int, nowMs: Long): Boolean {
        if (!inBounds(row, col)) return false
        return nowMs <= flameExpireAt[cellIndex(row, col)]
    }

    /**
     * 单格当前活跃火焰距熄灭的剩余毫秒数：
     * - `0`：越界或当前无活跃火焰；
     * - `> 0`：当前正处于火焰伤害窗口内（恒满足 `flameRemainingMsAt > 0 ⇔ isCellOnFlame`）。
     */
    fun flameRemainingMsAt(row: Int, col: Int, nowMs: Long): Int {
        if (!inBounds(row, col)) return 0
        val expireAt = flameExpireAt[cellIndex(row, col)]
        if (nowMs > expireAt) return 0
        return (expireAt - nowMs).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    fun isIndexOnFlame(idx: Int, nowMs: Long): Boolean = nowMs <= flameExpireAt[idx]

    fun flameOwnerAt(row: Int, col: Int, nowMs: Long): Int {
        if (!inBounds(row, col)) return -1
        val idx = cellIndex(row, col)
        return if (nowMs <= flameExpireAt[idx]) flameOwnerAt[idx].toInt() else -1
    }

    /** 对齐 CA.exe `CGameStage_CheckFlameHitBomber`（`0x54C8B3`）：判定 `(posX, posY)` 脚底 `32×15` 框受火总面积是否达阈值。 */
    fun isHitboxOnFlame(
        posX: Int,
        posY: Int,
        nowMs: Long,
        minArea: Int = SimConfig.FLAME_HIT_MIN_AREA,
    ): Boolean = SimConfig.isHitboxInFlame(posX, posY, height, width, minArea) { r, c ->
        nowMs <= flameExpireAt[cellIndex(r, c)]
    }

    /** 按 CA.exe `CGameContext_CheckBomberInFlame`（`0x5335E5`）列优先顺序返回命中脚底框的火焰归属槽位（无则 `-1`）。 */
    fun flameHitOwnerAt(posX: Int, posY: Int, nowMs: Long): Int {
        val left = posX + SimConfig.FLAME_HITBOX_OFFSET_X
        val top = posY + SimConfig.FLAME_HITBOX_OFFSET_Y
        val right = left + SimConfig.FLAME_HITBOX_WIDTH
        val bottom = top + SimConfig.FLAME_HITBOX_HEIGHT
        val minCol = Math.floorDiv(left, SimConfig.CELL_PX).coerceAtLeast(0)
        val maxCol = Math.floorDiv(right - 1, SimConfig.CELL_PX).coerceAtMost(width - 1)
        val minRow = Math.floorDiv(top, SimConfig.CELL_PX).coerceAtLeast(0)
        val maxRow = Math.floorDiv(bottom - 1, SimConfig.CELL_PX).coerceAtMost(height - 1)
        if (minCol > maxCol || minRow > maxRow) return -1
        var owner = -1
        for (c in minCol..maxCol) {
            val cellLeft = c * SimConfig.CELL_PX
            if (minOf(right, cellLeft + SimConfig.CELL_PX) <= maxOf(left, cellLeft)) continue
            for (r in minRow..maxRow) {
                val cellTop = r * SimConfig.CELL_PX
                if (minOf(bottom, cellTop + SimConfig.CELL_PX) <= maxOf(top, cellTop)) continue
                val idx = cellIndex(r, c)
                if (nowMs <= flameExpireAt[idx]) {
                    val cellOwner = flameOwnerAt[idx].toInt()
                    if (cellOwner >= 0) owner = cellOwner
                }
            }
        }
        return owner
    }

    /**
     * 零分配计算整张棋盘的逐格危险时间图，结果直接写入 [dangerBuf]：
     * - `-1` ([DANGER_SAFE])：安全；
     * - `0`：活跃火焰或同帧即爆；
     * - `>0`：距最早水柱（含连锁引爆传导）到达该格的剩余毫秒。
     */
    fun computeDangerMapInto(
        bombs: Array<SimBomb>,
        activeBombCount: Int,
        nowMs: Long,
    ): IntArray {
        val danger = dangerBuf
        for (idx in 0 until cellCount) {
            danger[idx] = if (nowMs <= flameExpireAt[idx]) 0 else DANGER_SAFE
        }
        if (activeBombCount <= 0) return danger

        var n = 0
        var flatCursor = 0
        for (i in 0 until activeBombCount) {
            if (n >= MAX_DANGER_BOMBS) break
            val b = bombs[i]
            if (!b.active || b.state == 0 || !inBounds(b.gridRow, b.gridCol)) continue
            val cell = cellIndex(b.gridRow, b.gridCol)
            val maxNeed = 1 + b.power.coerceAtLeast(1) * 4
            if (flatCursor + maxNeed > dangerBlastFlat.size) break
            val len = computeFlameCellsInto(b.gridRow, b.gridCol, b.power, dangerBlastFlat, flatCursor)
            dangerBombCells[n] = cell
            dangerBlastOffsets[n] = flatCursor
            dangerBlastLens[n] = len
            dangerExpire[n] = when {
                danger[cell] == 0 -> nowMs
                !b.isMoving && pinTileAtCell[cell] -> nowMs
                b.isMoving -> b.expireAtMs + if (pinTileAtCell[cell]) 0L else b.landingFuseMs
                b.isRemote -> nowMs + REMOTE_BOMB_ASSUMED_DANGER_MS
                else -> b.expireAtMs
            }
            flatCursor += len
            n++
        }
        if (n == 0) return danger

        // 不动点连锁传导（零 HashSet 分配）
        var changed = true
        var guard = 0
        while (changed && guard < n) {
            changed = false
            guard++
            for (i in 0 until n) {
                val ti = dangerExpire[i]
                val off = dangerBlastOffsets[i]
                val end = off + dangerBlastLens[i]
                for (j in 0 until n) {
                    if (i == j || ti >= dangerExpire[j]) continue
                    val targetCell = dangerBombCells[j]
                    for (k in off until end) {
                        if (dangerBlastFlat[k] == targetCell) {
                            dangerExpire[j] = ti
                            changed = true
                            break
                        }
                    }
                }
            }
        }

        // 投影最早危险时间到 dangerBuf
        for (i in 0 until n) {
            val rawRemain = dangerExpire[i] - nowMs
            val remainMs = when {
                rawRemain <= 0L -> 0
                rawRemain > Int.MAX_VALUE -> Int.MAX_VALUE
                else -> rawRemain.toInt()
            }
            val off = dangerBlastOffsets[i]
            val end = off + dangerBlastLens[i]
            for (k in off until end) {
                val idx = dangerBlastFlat[k]
                val cur = danger[idx]
                if (cur == DANGER_SAFE || remainMs < cur) {
                    danger[idx] = remainMs
                }
            }
        }
        return danger
    }

    // ========================================================================
    // 地面道具池 & 地面陷阱池 (O(1) 零分配)
    // ========================================================================

    fun addGroundItem(itemSeq: Int, row: Int, col: Int, itemType: Int, nowMs: Long): Boolean {
        if (itemSeq < 0 || !inBounds(row, col)) return false
        val idx = cellIndex(row, col)
        if (!placeGroundItemAtCell(idx, itemSeq, itemType, nowMs)) return false
        markRevealed(itemSeq)
        return true
    }

    fun onClientReportedGroundItem(itemSeq: Int, row: Int, col: Int, nowMs: Long): Int {
        if (itemSeq !in 0 until 0xFFFF || !inBounds(row, col)) return -2
        val idx = cellIndex(row, col)
        if (!canPlaceGroundItemAtCell(idx)) return -2
        if (!markRevealed(itemSeq)) return -2
        val resolvedType = resolvePrecomputedItemType(itemSeq)
        placeGroundItemAtCell(idx, itemSeq, resolvedType, nowMs)
        return resolvedType
    }

    fun resolveItemType(itemSeq: Int): Int {
        val pre = resolvePrecomputedItemType(itemSeq)
        if (pre >= 0) return pre
        for (i in 0 until activeItemCount) {
            val idx = activeItemCells[i]
            if (itemSeqAtCell[idx] == itemSeq) return itemTypeAtCell[idx]
        }
        return -1
    }

    /**
     * 该 `itemSeq` 此刻是否仍有一个活着的地面道具实例。
     *
     * 客户端 `CItemMan` 拿 `itemSeq` 当实例身份（同 seq 落在新格会把旧格那件"搬"过去，见
     * [placeGroundItemAtCell] 的注释），所以分配动态序号（600..999）前必须排除仍在棋盘上的那些，
     * 否则新道具会把玩家眼前另一件道具瞬间挪走。
     */
    fun hasGroundItemSeq(itemSeq: Int): Boolean {
        for (i in 0 until activeItemCount) {
            if (itemSeqAtCell[activeItemCells[i]] == itemSeq) return true
        }
        return false
    }

    fun hiddenItemSeqAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return -1
        return hiddenItemSeq[cellIndex(row, col)].toInt()
    }

    fun hiddenItemTypeAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return -1
        return hiddenItemType[cellIndex(row, col)].toInt()
    }

    fun itemSeqAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return -1
        return itemSeqAtCell[cellIndex(row, col)]
    }

    fun itemTypeAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return -1
        return itemTypeAtCell[cellIndex(row, col)]
    }

    fun itemSpawnedAt(row: Int, col: Int): Long {
        if (!inBounds(row, col)) return 0L
        return itemSpawnedAtCell[cellIndex(row, col)]
    }

    fun itemCategoryAt(row: Int, col: Int): BattleItemCategory? {
        if (!inBounds(row, col)) return null
        val idx = cellIndex(row, col)
        if (itemSeqAtCell[idx] < 0) return null
        return BattleAttrCatalog.itemCategory(itemTypeAtCell[idx])
    }

    fun activeItemCellAt(listIndex: Int): Int = activeItemCells[listIndex]
    fun activeItemSeqAt(listIndex: Int): Int = itemSeqAtCell[activeItemCells[listIndex]]
    fun activeItemTypeAt(listIndex: Int): Int = itemTypeAtCell[activeItemCells[listIndex]]
    fun activeItemSpawnedAt(listIndex: Int): Long = itemSpawnedAtCell[activeItemCells[listIndex]]

    fun removeGroundItemBySeq(itemSeq: Int): Int {
        for (i in 0 until activeItemCount) {
            val idx = activeItemCells[i]
            if (itemSeqAtCell[idx] == itemSeq) {
                val type = itemTypeAtCell[idx]
                removeGroundItemAtIndex(idx)
                return type
            }
        }
        return -2
    }

    /**
     * 移除地面道具，返回其 `itemType`（未命中返回 `-2`，未知类型返回 `-1`）：
     * - 若指定了非负 `itemSeq`，仅当 `(row, col)` 当前存放的正是该 `itemSeq` 时才移除
     *   （对齐客户端 `S2C_Op143_EatItemResult` `0x0054BE87` / `0x0055DF75`：按 `itemSeq` 与坐标双匹配，
     *   不因旧 `itemSeq` 失效而回退误删同格新道具）；
     * - 若未指定 `itemSeq`（`null` 或 `< 0`），按 `(row, col)` 移除该格当前道具。
     */
    fun removeGroundItemAt(row: Int, col: Int, itemSeq: Int? = null): Int {
        if (!inBounds(row, col)) return ITEM_NOT_FOUND
        val idx = cellIndex(row, col)
        val curSeq = itemSeqAtCell[idx]
        if (curSeq < 0) return ITEM_NOT_FOUND
        if (itemSeq != null && itemSeq >= 0 && curSeq != itemSeq) return ITEM_NOT_FOUND
        val type = itemTypeAtCell[idx]
        removeGroundItemAtIndex(idx)
        return type
    }

    fun removeGroundItemAtIndex(idx: Int) {
        val pos = activeItemPosInList[idx]
        if (pos >= 0) {
            val lastIdx = activeItemCells[--activeItemCount]
            if (pos < activeItemCount) {
                activeItemCells[pos] = lastIdx
                activeItemPosInList[lastIdx] = pos
            }
            activeItemPosInList[idx] = -1
        }
        itemSeqAtCell[idx] = -1
        itemTypeAtCell[idx] = -1
        itemSpawnedAtCell[idx] = 0L
    }

    /** 对齐客户端 `sub_4716A5` (`0x004716A5`)：若格上已有 `itemType == 139` 特殊道具则拒绝覆盖。 */
    private fun canPlaceGroundItemAtCell(idx: Int): Boolean =
        !(itemSeqAtCell[idx] >= 0 && itemTypeAtCell[idx] == UNOVERRIDABLE_ITEM_TYPE)

    private fun placeGroundItemAtCell(idx: Int, itemSeq: Int, itemType: Int, spawnedAtMs: Long): Boolean {
        if (!canPlaceGroundItemAtCell(idx)) return false
        // 对齐客户端 CItemMan 单槽网格映射：同一 itemSeq 写入新格时，先移除它在旧格的记录，防止全盘出现两份
        if (itemSeqAtCell[idx] != itemSeq) {
            removeGroundItemBySeq(itemSeq)
        }
        if (activeItemPosInList[idx] < 0) {
            activeItemPosInList[idx] = activeItemCount
            activeItemCells[activeItemCount++] = idx
        }
        itemSeqAtCell[idx] = itemSeq
        itemTypeAtCell[idx] = itemType
        itemSpawnedAtCell[idx] = spawnedAtMs
        return true
    }

    fun setObstacle(row: Int, col: Int, obstacleType: Int) {
        if (!inBounds(row, col)) return
        obstacleAtCell[cellIndex(row, col)] = obstacleType.toShort()
    }

    fun obstacleTypeAt(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return -1
        return obstacleAtCell[cellIndex(row, col)].toInt()
    }

    fun removeObstacle(row: Int, col: Int): Int {
        if (!inBounds(row, col)) return -1
        val idx = cellIndex(row, col)
        val prev = obstacleAtCell[idx].toInt()
        obstacleAtCell[idx] = -1
        return prev
    }

    private fun markRevealed(seq: Int): Boolean {
        if (seq in 0 until SEQ_FAST_LIMIT) {
            if (revealedFast[seq]) return false
            revealedFast[seq] = true
            return true
        }
        val set = revealedOverflow ?: HashSet<Int>().also { revealedOverflow = it }
        return set.add(seq)
    }

    private fun putItemTypeBySeq(seq: Int, type: Int) {
        if (seq in 0 until SEQ_FAST_LIMIT) {
            itemTypeBySeqFast[seq] = type.toShort()
        } else {
            val map = itemTypeBySeqOverflow ?: HashMap<Int, Int>().also { itemTypeBySeqOverflow = it }
            map[seq] = type
        }
    }

    private fun resolvePrecomputedItemType(seq: Int): Int {
        if (seq in 0 until SEQ_FAST_LIMIT) return itemTypeBySeqFast[seq].toInt()
        return itemTypeBySeqOverflow?.get(seq) ?: -1
    }

    companion object {
        const val DANGER_SAFE = -1
        /** [removeGroundItemAt] / [removeGroundItemBySeq] / [onClientReportedGroundItem] 未命中或序号不匹配的返回值（区别于 `-1`：格上确有道具但类型未知）。 */
        const val ITEM_NOT_FOUND = -2
        const val DEFAULT_FLAME_WINDOW_MS = 570L
        const val REMOTE_BOMB_ASSUMED_DANGER_MS = 500L
        /** 客户端 `sub_54CABA` / `sub_4716A5` (`0x004716A5`) 禁止被推箱/新地面道具覆盖的特殊道具类型 ID。 */
        const val UNOVERRIDABLE_ITEM_TYPE_ALT = 138
        const val UNOVERRIDABLE_ITEM_TYPE = 139
        private const val SEQ_FAST_LIMIT = 1024
        private const val MAX_DANGER_BOMBS = 64
        private const val WAVE_NONE: Byte = 0
        private const val WAVE_OPEN: Byte = 1
        private const val WAVE_BLOCKED: Byte = 2

        private val TILE_KINDS = TileKind.entries.toTypedArray()
        private val TILE_EMPTY_ORD = TileKind.EMPTY.ordinal.toByte()
        private val TILE_MOVABLE_BOX_ORD = TileKind.MOVABLE_BOX.ordinal.toByte()
        private val TILE_PASSABLE_HIDE_ORD = TileKind.PASSABLE_HIDE.ordinal.toByte()
        private val TILE_BREAKING_BOX_ORD = TileKind.BREAKING_BOX.ordinal.toByte()
        private val DIR_DR = intArrayOf(-1, 1, 0, 0)
        private val DIR_DC = intArrayOf(0, 0, -1, 1)
        /** [DIR_DR]/[DIR_DC] 下标（0=Up, 1=Down, 2=Left, 3=Right）到 [TileDirMask] 方向位（0=Left, 1=Up, 2=Right, 3=Down）的映射。 */
        private val DIR_TO_MASK_INDEX = intArrayOf(1, 3, 0, 2)

        fun fromMapTemplate(
            template: MapTemplate?,
            precomputedItems: PrecomputedMapItems = PrecomputedMapItems.EMPTY,
            defaultWidth: Int = SimConfig.DEFAULT_BOARD_COLS,
            defaultHeight: Int = SimConfig.DEFAULT_BOARD_ROWS,
            flameWindowMs: Long = DEFAULT_FLAME_WINDOW_MS,
        ): SimBoard {
            val w = template?.width ?: defaultWidth
            val h = template?.height ?: defaultHeight
            val tiles = template?.copyInitialTileGrid() ?: Array(w * h) { InitialCellTile.EMPTY }
            return SimBoard(width = w, height = h, flameWindowMs = flameWindowMs).apply {
                reset(tiles, precomputedItems)
            }
        }
    }
}
