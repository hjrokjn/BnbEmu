package bnbemu.server.bot.legacy

import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotBattleIntent
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.BotRoomIntent
import bnbemu.server.bot.BotRoomObservation

import bnbemu.server.sim.SimConfig
import kotlin.math.abs

/**
 * 零堆分配、每 Bot 实例独享复用的亚格像素目标矩形（`goalRect`）。
 *
 * 将“高层时空网格搜索”与“同格/亚格像素精确到位”解耦：
 * - [Kind.TOUCH_TARGET]：救受困队友 / 补刀受困敌人时，将目标收敛到 `|dx|, |dy| <= TOUCH_RADIUS_PX` 内（默认带 2px 安全内缩）；
 * - [Kind.SAFE_OFFSET]：站在安全格但脚底 `32×15` 受击框探入邻格火焰/待爆区（例如向上逃生时 `posY ∈ [40r+10, 40r+18]` 假安全带）时，
 *   将脚底精确拉回安全像素区间；后续扩展主动半身卡位时可直接复用本目标矩形与 [canLandInside1D] / [minTicksToReach]。
 */
internal class BotPixelGoal {

    enum class Kind {
        NONE,
        TOUCH_TARGET,
        SAFE_OFFSET,
    }

    var active: Boolean = false
        private set
    var kind: Kind = Kind.NONE
        private set
    var minX: Int = 0
        private set
    var maxX: Int = 0
        private set
    var minY: Int = 0
        private set
    var maxY: Int = 0
        private set

    // 复用单步滑动落点输出槽（避免 Pair 装箱）
    private var slideLandX: Int = 0
    private var slideLandY: Int = 0

    fun clear() {
        active = false
        kind = Kind.NONE
        minX = 0
        maxX = 0
        minY = 0
        maxY = 0
    }

    fun reset() = clear()

    fun setRect(kind: Kind, minX: Int, maxX: Int, minY: Int, maxY: Int) {
        this.kind = kind
        this.minX = minOf(minX, maxX)
        this.maxX = maxOf(minX, maxX)
        this.minY = minOf(minY, maxY)
        this.maxY = maxOf(minY, maxY)
        this.active = kind != Kind.NONE
    }

    fun setTouchTarget(
        targetX: Int,
        targetY: Int,
        rows: Int,
        cols: Int,
        radiusPx: Int = SimConfig.TOUCH_RADIUS_PX,
        marginPx: Int = DEFAULT_TOUCH_MARGIN_PX,
    ) {
        val effRadius = (radiusPx - marginPx).coerceAtLeast(0)
        val boundMaxX = (cols - 1).coerceAtLeast(0) * SimConfig.CELL_PX
        val boundMaxY = (rows.coerceAtLeast(1) * SimConfig.CELL_PX) - 1
        val rx0 = (targetX - effRadius).coerceIn(SimConfig.MIN_POS_X, boundMaxX)
        val rx1 = (targetX + effRadius).coerceIn(SimConfig.MIN_POS_X, boundMaxX)
        val ry0 = (targetY - effRadius).coerceIn(SimConfig.MIN_POS_Y, boundMaxY)
        val ry1 = (targetY + effRadius).coerceIn(SimConfig.MIN_POS_Y, boundMaxY)
        setRect(Kind.TOUCH_TARGET, rx0, rx1, ry0, ry1)
    }

    fun contains(posX: Int, posY: Int): Boolean =
        active && posX in minX..maxX && posY in minY..maxY

    fun distancePxTo(posX: Int, posY: Int): Int {
        if (!active) return 0
        val dx = axisDelta(posX, minX, maxX)
        val dy = axisDelta(posY, minY, maxY)
        return abs(dx) + abs(dy)
    }

    fun minTicksToReach(posX: Int, posY: Int, speedLevel: Int): Int {
        if (!active) return 0
        val stepPx = speedLevel.coerceIn(1, MAX_SPEED_STEP_PX)
        val gx = abs(axisDelta(posX, minX, maxX))
        val gy = abs(axisDelta(posY, minY, maxY))
        val tx = if (gx == 0) 0 else (gx + stepPx - 1) / stepPx
        val ty = if (gy == 0) 0 else (gy + stepPx - 1) / stepPx
        return tx + ty
    }

    /**
     * 为当前已激活的 `goalRect` 选择下一步四向移动索引（`0=LEFT, 1=UP, 2=RIGHT, 3=DOWN`）。
     * - 返回 [RESULT_REACHED] 表示已在目标矩形内；
     * - 返回 [RESULT_BLOCKED] 表示所有有效推进方向均被阻挡或会踏入危险窗口。
     */
    fun steerDirection(
        grid: BotSpaceTimeGrid,
        selfPosX: Int,
        selfPosY: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        blockedMask: Int,
        invulnBuckets: Int,
        safeHorizonBucket: Int,
        allowStayInCurrentDanger: Boolean,
        alignCenterX: Int,
        alignCenterY: Int,
    ): Int {
        if (!active) return RESULT_NO_TARGET
        val dx = axisDelta(selfPosX, minX, maxX)
        val dy = axisDelta(selfPosY, minY, maxY)
        if (dx == 0 && dy == 0) return RESULT_REACHED

        val dirX = if (dx < 0) DIR_LEFT else if (dx > 0) DIR_RIGHT else -1
        val dirY = if (dy < 0) DIR_UP else if (dy > 0) DIR_DOWN else -1
        val firstDir: Int
        val secondDir: Int
        if (abs(dx) >= abs(dy)) {
            firstDir = dirX
            secondDir = dirY
        } else {
            firstDir = dirY
            secondDir = dirX
        }

        val stepPx = speedLevel.coerceIn(1, MAX_SPEED_STEP_PX)
        val curImmediateDanger = invulnBuckets == 0 && grid.isHitboxUnsafeBucket(selfPosX, selfPosY, 0)
        val curDist = abs(dx) + abs(dy)

        if (firstDir in 0..3 && secondDir in 0..3) {
            val score1 = evaluateCandidateDir(
                grid, selfPosX, selfPosY, firstDir, stepPx, canPassBox, blockedMask,
                invulnBuckets, safeHorizonBucket, curImmediateDanger, allowStayInCurrentDanger,
                curDist, requireProgress = true,
            )
            val score2 = evaluateCandidateDir(
                grid, selfPosX, selfPosY, secondDir, stepPx, canPassBox, blockedMask,
                invulnBuckets, safeHorizonBucket, curImmediateDanger, allowStayInCurrentDanger,
                curDist, requireProgress = true,
            )
            if (score1 != Int.MIN_VALUE || score2 != Int.MIN_VALUE) {
                return if (score1 >= score2) firstDir else secondDir
            }
        } else if (firstDir in 0..3) {
            val score1 = evaluateCandidateDir(
                grid, selfPosX, selfPosY, firstDir, stepPx, canPassBox, blockedMask,
                invulnBuckets, safeHorizonBucket, curImmediateDanger, allowStayInCurrentDanger,
                curDist, requireProgress = true,
            )
            if (score1 != Int.MIN_VALUE) return firstDir
        }

        // 若主轴因角色肩部探出邻格而被转角墙/水泡卡住，沿垂直轴向参考格心轻微对齐以脱离卡角
        val perpDir1: Int
        val perpDir2: Int
        if (dx != 0 && dy == 0) {
            val ady = alignCenterY - selfPosY
            perpDir1 = if (ady < 0) DIR_UP else if (ady > 0) DIR_DOWN else DIR_UP
            perpDir2 = BotSpaceTimeGrid.oppositeDirIndex(perpDir1)
        } else if (dy != 0 && dx == 0) {
            val adx = alignCenterX - selfPosX
            perpDir1 = if (adx < 0) DIR_LEFT else if (adx > 0) DIR_RIGHT else DIR_LEFT
            perpDir2 = BotSpaceTimeGrid.oppositeDirIndex(perpDir1)
        } else {
            return RESULT_BLOCKED
        }
        val p1 = evaluateCandidateDir(
            grid, selfPosX, selfPosY, perpDir1, stepPx, canPassBox, blockedMask,
            invulnBuckets, safeHorizonBucket, curImmediateDanger, allowStayInCurrentDanger,
            curDist, requireProgress = false,
        )
        if (p1 != Int.MIN_VALUE) return perpDir1
        val p2 = evaluateCandidateDir(
            grid, selfPosX, selfPosY, perpDir2, stepPx, canPassBox, blockedMask,
            invulnBuckets, safeHorizonBucket, curImmediateDanger, allowStayInCurrentDanger,
            curDist, requireProgress = false,
        )
        return if (p2 != Int.MIN_VALUE) perpDir2 else RESULT_BLOCKED
    }

    /**
     * 在 `selfCell` 内寻找最近且可在爆泡前安全碰触到的受困目标（队友或敌人），激活 `TOUCH_TARGET` 并返回方向。
     * - 返回 `0..3`：需要朝该方向做像素微调（此时 [active] 为 `true`）；
     * - 返回 [RESULT_REACHED]：当前像素已在 `TOUCH_RADIUS_PX` 内（此时 [active] 清空）；
     * - 返回 [RESULT_BLOCKED]：同格存在受困目标，但时间不足、被阻挡或推进会踏入危险区；
     * - 返回 [RESULT_NO_TARGET]：同格无有效受困目标。
     */
    fun planSameCellTrappedTouch(
        grid: BotSpaceTimeGrid,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        blockedMask: Int,
        invulnBuckets: Int,
        targetCells: IntArray,
        targetPosX: IntArray,
        targetPosY: IntArray,
        targetTrapped: BooleanArray,
        targetTrappedRemMs: LongArray?,
        targetCount: Int,
    ): Int {
        var sawSameCell = false
        var bestIdx = -1
        var bestTicks = Int.MAX_VALUE
        var bestDist = Int.MAX_VALUE
        val rows = grid.rows
        val cols = grid.cols

        for (i in 0 until targetCount) {
            if (!targetTrapped[i] || targetCells[i] != selfCell) continue
            val tx = targetPosX[i]
            val ty = targetPosY[i]
            // 与 BattleSimulation.handleTouchTrappedTargets 一致：跳过 (0, 0) 未初始化哨兵
            if (tx == 0 && ty == 0) continue
            sawSameCell = true
            setTouchTarget(tx, ty, rows, cols, SimConfig.TOUCH_RADIUS_PX, marginPx = 0)
            val ticks = minTicksToReach(selfPosX, selfPosY, speedLevel)
            val rem = targetTrappedRemMs?.get(i) ?: 0L
            if (rem > 0L && ticks.toLong() * SimConfig.CLIENT_TICK_MS >= rem) continue
            val dist = distancePxTo(selfPosX, selfPosY)
            if (ticks < bestTicks || (ticks == bestTicks && dist < bestDist)) {
                bestTicks = ticks
                bestDist = dist
                bestIdx = i
            }
        }

        if (!sawSameCell) {
            clear()
            return RESULT_NO_TARGET
        }
        if (bestIdx < 0) {
            clear()
            return RESULT_BLOCKED
        }

        val tx = targetPosX[bestIdx]
        val ty = targetPosY[bestIdx]
        val reachMs = bestTicks * SimConfig.CLIENT_TICK_MS.toInt()
        val reachBucket = ((reachMs + BotSpaceTimeGrid.BUCKET_MS - 1) / BotSpaceTimeGrid.BUCKET_MS).coerceAtLeast(0)
        val safeHorizon = (reachBucket + TOUCH_SAFETY_EXTRA_BUCKETS).coerceAtMost(BotSpaceTimeGrid.MAX_BUCKET_INDEX)

        // 先尝试带 2px 内缩的目标矩形以对抗边界抖动；若贴墙仅能擦边命中，则退回精确 TOUCH_RADIUS_PX
        setTouchTarget(tx, ty, rows, cols, SimConfig.TOUCH_RADIUS_PX, marginPx = DEFAULT_TOUCH_MARGIN_PX)
        val dirWithMargin = steerDirection(
            grid = grid,
            selfPosX = selfPosX,
            selfPosY = selfPosY,
            speedLevel = speedLevel,
            canPassBox = canPassBox,
            blockedMask = blockedMask,
            invulnBuckets = invulnBuckets,
            safeHorizonBucket = safeHorizon,
            allowStayInCurrentDanger = false,
            alignCenterX = tx,
            alignCenterY = ty,
        )
        if (dirWithMargin in 0..3) return dirWithMargin
        if (dirWithMargin == RESULT_REACHED) {
            clear()
            return RESULT_REACHED
        }

        setTouchTarget(tx, ty, rows, cols, SimConfig.TOUCH_RADIUS_PX, marginPx = 0)
        val dirExact = steerDirection(
            grid = grid,
            selfPosX = selfPosX,
            selfPosY = selfPosY,
            speedLevel = speedLevel,
            canPassBox = canPassBox,
            blockedMask = blockedMask,
            invulnBuckets = invulnBuckets,
            safeHorizonBucket = safeHorizon,
            allowStayInCurrentDanger = false,
            alignCenterX = tx,
            alignCenterY = ty,
        )
        if (dirExact in 0..3) return dirExact
        clear()
        return dirExact
    }

    /**
     * 当 `selfCell` 格本身在 `[startBucket, endBucket]` 安全，但角色脚底 `32×15` 包围盒因亚格偏移探入相邻危险格时，
     * 激活 [Kind.SAFE_OFFSET] 并返回将脚底拉回安全区的移动方向（否则返回 [RESULT_NO_TARGET] / [RESULT_BLOCKED]）。
     *
     * 仅单侧正交邻格危险时按客户端单轴最大安全重叠（水平 21px、垂直 9px）做最小回拉；
     * 若同时存在多侧或斜向邻格危险（如拐角/交叉水柱累加），将允许重叠收缩至 `0px`，直接拉回本格安全核心区。
     */
    fun planSafeCellHitboxPullback(
        grid: BotSpaceTimeGrid,
        selfRow: Int,
        selfCol: Int,
        selfPosX: Int,
        selfPosY: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        blockedMask: Int,
        invulnBuckets: Int,
        startBucket: Int,
        endBucket: Int,
    ): Int {
        if (startBucket > endBucket) return RESULT_NO_TARGET
        if (!grid.isHitboxUnsafeBucketRange(selfPosX, selfPosY, startBucket, endBucket)) {
            return RESULT_NO_TARGET
        }
        val rows = grid.rows
        val cols = grid.cols
        var leftUnsafe = false
        var rightUnsafe = false
        var upUnsafe = false
        var downUnsafe = false
        var unsafeNeighbors = 0
        for (dr in -1..1) {
            val nr = selfRow + dr
            if (nr !in 0 until rows) continue
            val rowBase = nr * cols
            for (dc in -1..1) {
                if (dr == 0 && dc == 0) continue
                val nc = selfCol + dc
                if (nc !in 0 until cols) continue
                if (!grid.isUnsafeBucketRange(rowBase + nc, startBucket, endBucket)) continue
                unsafeNeighbors++
                if (dc < 0) leftUnsafe = true
                if (dc > 0) rightUnsafe = true
                if (dr < 0) upUnsafe = true
                if (dr > 0) downUnsafe = true
            }
        }
        if (unsafeNeighbors == 0) return RESULT_NO_TARGET

        val singleCardinal = unsafeNeighbors == 1 && ((leftUnsafe || rightUnsafe) xor (upUnsafe || downUnsafe))
        val horizPad = if (singleCardinal) SimConfig.FLAME_HIT_SAFE_HORIZ_OVERLAP_PX else 0
        val vertPad = if (singleCardinal) SimConfig.FLAME_HIT_SAFE_VERT_OVERLAP_PX else 0

        val cellPx = SimConfig.CELL_PX
        val cellLeft = selfCol * cellPx
        val cellTop = selfRow * cellPx
        val cellCenterX = cellLeft
        val cellCenterY = cellTop + cellPx - 1
        val maxPosX = (cols - 1) * cellPx
        val maxPosY = rows * cellPx - 1

        val rx0 = if (leftUnsafe) {
            (cellLeft - SimConfig.FLAME_HITBOX_OFFSET_X - horizPad).coerceIn(SimConfig.MIN_POS_X, cellCenterX)
        } else {
            minOf(selfPosX, cellCenterX)
        }
        val rx1 = if (rightUnsafe) {
            (cellLeft + cellPx - (SimConfig.FLAME_HITBOX_OFFSET_X + SimConfig.FLAME_HITBOX_WIDTH) + horizPad)
                .coerceIn(cellCenterX, maxPosX)
        } else {
            maxOf(selfPosX, cellCenterX)
        }
        val ry0 = if (upUnsafe) {
            (cellTop + SimConfig.FLAME_HITBOX_HEIGHT - vertPad).coerceIn(SimConfig.MIN_POS_Y, cellCenterY)
        } else {
            minOf(selfPosY, cellCenterY)
        }
        val ry1 = if (downUnsafe) {
            (cellTop + cellPx + vertPad).coerceIn(cellCenterY, maxPosY)
        } else {
            maxOf(selfPosY, cellCenterY)
        }

        setRect(Kind.SAFE_OFFSET, rx0, rx1, ry0, ry1)
        val dir = steerDirection(
            grid = grid,
            selfPosX = selfPosX,
            selfPosY = selfPosY,
            speedLevel = speedLevel,
            canPassBox = canPassBox,
            blockedMask = blockedMask,
            invulnBuckets = invulnBuckets,
            safeHorizonBucket = 0,
            allowStayInCurrentDanger = true,
            alignCenterX = cellCenterX,
            alignCenterY = cellCenterY,
        )
        if (dir in 0..3) return dir
        clear()
        return dir
    }

    /**
     * 若 `selfCell` 本身安全但脚底包围盒探入危险区：
     * - 当前计划原地待机（`chosenDir < 0`）时立即拉回安全区；
     * - 或危险将在近端窗口（`invulnBuckets + 4` 桶）内触发，且当前 `chosenDir` 迈出 1 帧后脚底仍处危险区时，优先拉回。
     */
    fun maybePullbackSafeCellHitbox(
        grid: BotSpaceTimeGrid,
        selfRow: Int,
        selfCol: Int,
        selfPosX: Int,
        selfPosY: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        blockedMask: Int,
        invulnBuckets: Int,
        chosenDir: Int,
    ): Int {
        val selfCell = selfRow * grid.cols + selfCol
        val endBucket = grid.firstUnsafeBucket(selfCell, invulnBuckets) - 1
        if (endBucket < invulnBuckets) return chosenDir
        if (!grid.isHitboxUnsafeBucketRange(selfPosX, selfPosY, invulnBuckets, endBucket)) {
            return chosenDir
        }
        val needPullback = if (chosenDir !in 0..3) {
            true
        } else {
            val imminentEnd = minOf(endBucket, invulnBuckets + IMMINENT_PULLBACK_BUCKETS)
            if (!grid.isHitboxUnsafeBucketRange(selfPosX, selfPosY, invulnBuckets, imminentEnd)) {
                false
            } else {
                val moved = simulateAxisSlide(
                    grid, selfPosX, selfPosY, chosenDir, speedLevel.coerceIn(1, MAX_SPEED_STEP_PX), canPassBox,
                )
                !moved || grid.isHitboxUnsafeBucketRange(slideLandX, slideLandY, invulnBuckets, imminentEnd)
            }
        }
        if (!needPullback) return chosenDir
        val pullDir = planSafeCellHitboxPullback(
            grid = grid,
            selfRow = selfRow,
            selfCol = selfCol,
            selfPosX = selfPosX,
            selfPosY = selfPosY,
            speedLevel = speedLevel,
            canPassBox = canPassBox,
            blockedMask = blockedMask,
            invulnBuckets = invulnBuckets,
            startBucket = invulnBuckets,
            endBucket = endBucket,
        )
        return if (pullDir in 0..3) pullDir else chosenDir
    }

    private fun evaluateCandidateDir(
        grid: BotSpaceTimeGrid,
        selfPosX: Int,
        selfPosY: Int,
        dirIdx: Int,
        stepPx: Int,
        canPassBox: Boolean,
        blockedMask: Int,
        invulnBuckets: Int,
        safeHorizonBucket: Int,
        curImmediateDanger: Boolean,
        allowStayInCurrentDanger: Boolean,
        curDist: Int,
        requireProgress: Boolean,
    ): Int {
        if ((blockedMask and (1 shl dirIdx)) != 0) return Int.MIN_VALUE
        if (!simulateAxisSlide(grid, selfPosX, selfPosY, dirIdx, stepPx, canPassBox)) {
            return Int.MIN_VALUE
        }
        val lx = slideLandX
        val ly = slideLandY
        val newDist = distancePxTo(lx, ly)
        if (requireProgress && newDist >= curDist) return Int.MIN_VALUE

        val nextImmediateDanger = invulnBuckets == 0 && grid.isHitboxUnsafeBucket(lx, ly, 0)
        if (!curImmediateDanger && nextImmediateDanger) return Int.MIN_VALUE
        if (!allowStayInCurrentDanger && invulnBuckets <= safeHorizonBucket &&
            grid.isHitboxUnsafeBucketRange(lx, ly, invulnBuckets, safeHorizonBucket)
        ) {
            return Int.MIN_VALUE
        }

        val immediateClearBonus = if (curImmediateDanger && !nextImmediateDanger) 1_000 else 0
        return immediateClearBonus + (curDist - newDist) * 16 - newDist
    }

    private fun simulateAxisSlide(
        grid: BotSpaceTimeGrid,
        startX: Int,
        startY: Int,
        dirIdx: Int,
        stepPx: Int,
        canPassBox: Boolean,
    ): Boolean {
        val dx = BotSpaceTimeGrid.DIR_DC[dirIdx]
        val dy = BotSpaceTimeGrid.DIR_DR[dirIdx]
        var x = startX
        var y = startY
        var moved = false
        for (s in 1..stepPx) {
            val nx = x + dx
            val ny = y + dy
            if (!canOccupyBox(grid, nx, ny, x, y, canPassBox)) break
            x = nx
            y = ny
            moved = true
        }
        slideLandX = x
        slideLandY = y
        return moved
    }

    companion object {
        const val RESULT_NO_TARGET = -3
        const val RESULT_BLOCKED = -2
        const val RESULT_REACHED = -1

        private const val DIR_LEFT = 0
        private const val DIR_UP = 1
        private const val DIR_RIGHT = 2
        private const val DIR_DOWN = 3

        const val DEFAULT_TOUCH_MARGIN_PX = 2
        private const val MAX_SPEED_STEP_PX = 12
        private const val TOUCH_SAFETY_EXTRA_BUCKETS = 3
        private const val IMMINENT_PULLBACK_BUCKETS = 4

        fun hasSameCellTrapped(
            targetCells: IntArray,
            targetPosX: IntArray,
            targetPosY: IntArray,
            targetTrapped: BooleanArray,
            targetCount: Int,
            selfCell: Int,
        ): Boolean {
            for (i in 0 until targetCount) {
                if (targetTrapped[i] && targetCells[i] == selfCell &&
                    !(targetPosX[i] == 0 && targetPosY[i] == 0)
                ) {
                    return true
                }
            }
            return false
        }

        /**
         * 判断从 `startPos` 出发、每帧固定步长 `stepPx` 沿单轴移动（含棋盘/障碍边界夹紧 `[minClamp, maxClamp]`），
         * 是否能在整数帧内落入窄区间 `[minBound, maxBound]`（供后续高移速主动半身卡位前检使用）。
         */
        fun canLandInside1D(
            startPos: Int,
            minBound: Int,
            maxBound: Int,
            stepPx: Int,
            minClamp: Int = Int.MIN_VALUE / 4,
            maxClamp: Int = Int.MAX_VALUE / 4,
        ): Boolean {
            val lo = minOf(minBound, maxBound)
            val hi = maxOf(minBound, maxBound)
            if (startPos in lo..hi) return true
            val step = stepPx.coerceAtLeast(1)
            return if (startPos < lo) {
                val steps = (lo - startPos + step - 1) / step
                val landed = (startPos + steps.toLong() * step).coerceAtMost(maxClamp.toLong())
                landed in lo.toLong()..hi.toLong()
            } else {
                val steps = (startPos - hi + step - 1) / step
                val landed = (startPos - steps.toLong() * step).coerceAtLeast(minClamp.toLong())
                landed in lo.toLong()..hi.toLong()
            }
        }

        private fun axisDelta(pos: Int, minBound: Int, maxBound: Int): Int = when {
            pos < minBound -> minBound - pos
            pos > maxBound -> maxBound - pos
            else -> 0
        }

        private fun canOccupyBox(
            grid: BotSpaceTimeGrid,
            nextX: Int,
            nextY: Int,
            curX: Int,
            curY: Int,
            canPassBox: Boolean,
        ): Boolean {
            val cellPx = SimConfig.CELL_PX
            val maxRight = grid.cols * cellPx - 1
            val maxBottom = grid.rows * cellPx - 1
            val nextLeft = nextX
            val nextRight = nextX + cellPx - 1
            val nextTop = nextY - (cellPx - 1)
            val nextBottom = nextY
            if (nextLeft < 0 || nextTop < 0 || nextRight > maxRight || nextBottom > maxBottom) {
                return false
            }
            val curMinCol = Math.floorDiv(curX, cellPx)
            val curMaxCol = Math.floorDiv(curX + cellPx - 1, cellPx)
            val curMinRow = Math.floorDiv(curY - (cellPx - 1), cellPx)
            val curMaxRow = Math.floorDiv(curY, cellPx)
            val minCol = nextLeft / cellPx
            val maxCol = nextRight / cellPx
            val minRow = nextTop / cellPx
            val maxRow = nextBottom / cellPx
            val cols = grid.cols
            for (r in minRow..maxRow) {
                val rowBase = r * cols
                for (c in minCol..maxCol) {
                    val cell = rowBase + c
                    val t = grid.terrain[cell]
                    if (BotSpaceTimeGrid.blocksMove(t)) return false
                    val alreadyIn = r in curMinRow..curMaxRow && c in curMinCol..curMaxCol
                    if (t == BotSpaceTimeGrid.TERRAIN_BOX && !canPassBox && !alreadyIn) return false
                    if (grid.bombAtCell[cell] >= 0 && !alreadyIn) return false
                }
            }
            val inset = SimConfig.BOMB_COLLISION_INSET_PX
            val curBombMinCol = Math.floorDiv(curX + inset, cellPx)
            val curBombMaxCol = Math.floorDiv(curX + cellPx - 1 - inset, cellPx)
            val curBombMinRow = Math.floorDiv(curY - (cellPx - 1) + inset, cellPx)
            val curBombMaxRow = Math.floorDiv(curY - inset, cellPx)
            val nextBombMinCol = (nextLeft + inset) / cellPx
            val nextBombMaxCol = (nextRight - inset) / cellPx
            val nextBombMinRow = (nextTop + inset) / cellPx
            val nextBombMaxRow = (nextBottom - inset) / cellPx
            for (r in nextBombMinRow..nextBombMaxRow) {
                val rowBase = r * cols
                for (c in nextBombMinCol..nextBombMaxCol) {
                    val alreadyInBomb = r in curBombMinRow..curBombMaxRow && c in curBombMinCol..curBombMaxCol
                    if (grid.bombAtCell[rowBase + c] >= 0 && !alreadyInBomb) return false
                }
            }
            return true
        }
    }
}
