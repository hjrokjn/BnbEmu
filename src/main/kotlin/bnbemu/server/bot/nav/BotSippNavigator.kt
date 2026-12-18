package bnbemu.server.bot.nav

import bnbemu.server.bot.model.BotHazardModel
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimKinematicCursor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 零堆分配连续时间安全时间窗导航器（SIPP, Safe-Interval Path Planning + 近场同源运动学桥接）。
 *
 * 统一替代旧版架构中分散的 6 套 100ms 桶化/静态 BFS：
 * 1. **近场同源运动学桥接（Entry Bridges）**：从任意亚格偏移位姿 `(startPosX, startPosY, remSubPx)` 出发，
 *    用 [BotHazardModel.stepKinematics] 逐帧（30ms）模拟“先归心再出格”与“先出格再归心”及“归心待机”微机动，
 *    每帧严格按 1ms 精确 `32×15` 受火阈值校验（自动剪除假安全带横擦入火与拐角滑入火区路线）；
 * 2. **远场连续时间 SIPP**：在格心轨道节点 `(cell, safeIntervalIdx)` 上以二叉最小堆按毫秒级最早到达时刻扩展，
 *    边转移采用精确非对称 `32×15` 轨道脱离/踏入偏移（`UP 30/34px`、`DOWN 7/11px`、`L/R 15/26px`）及双格同时燃烧跨界保护；
 * 3. **多用途统一查询**：
 *    - [searchTacticalOrEscape]：主战术评分寻路 / 危险逃生寻路（同时输出首步方向、前两站格心航点、安全出路数与可达安全格数）；
 *    - [countReachableSafeArea]：评估敌人在给定战术时间窗内的安全逃生空间大小（供放泡空间压缩/二连泡封杀评分）；
 *    - [searchUrgentTrappedTarget]：精确结合 `trappedRemainingMs` 与**同格 / 隔格边缘 `32px` 探身碰触**的紧急救队友/补刀寻路；
 *    - [computeSafeStandReachability]：计算全程安全可达的站位表（供“移动-再放泡”、推箱与战略弹簧鞋共用）。
 */
internal class BotSippNavigator {

    private var bufCells = 0
    private var bufStates = 0

    // Epoch 标记免清零数组（每次搜索仅递增 epoch，零 Arrays.fill 开销）
    private var searchEpoch: Int = 1
    private var stateEpoch = IntArray(0)
    private var earliestArriveMs = IntArray(0)
    private var stateFirstDir = IntArray(0)
    private var stateFirstWaypoint = IntArray(0)
    private var stateSecondWaypoint = IntArray(0)
    private var cellReachedEpoch = IntArray(0)

    // 零分配二叉最小堆（按 earliestArriveMs 排序）
    private var heapStates = IntArray(0)
    private var heapTimes = IntArray(0)
    private var heapSize = 0

    // 安全站位可达表输出槽（供 Move-Then-Bomb / BoxPush / Spring 共用）
    var standDist = IntArray(0)
        private set
    var standArriveMs = IntArray(0)
        private set
    var standFirstDir = IntArray(0)
        private set
    var standFirstWaypoint = IntArray(0)
        private set
    var standQueue = IntArray(0)
        private set
    var standCount: Int = 0
        private set

    private val bridgeCursor = SimKinematicCursor()

    // 主搜索零装箱输出槽
    var outFound: Boolean = false
        private set
    var outBestDir: Int = -1
        private set
    var outFallbackDir: Int = -1
        private set
    var outFirstWaypointCell: Int = -1
        private set
    var outSecondWaypointCell: Int = -1
        private set
    var outGoalCell: Int = -1
        private set
    var outBestArriveMs: Int = 0
        private set
    var outBestScore: Int = Int.MIN_VALUE
        private set
    var outBestEscapeDirs: Int = 0
        private set
    var outVisitedCells: Int = 0
        private set

    // 紧急救人/补刀搜索零装箱输出槽
    var urgentFound: Boolean = false
        private set
    var urgentFirstDir: Int = -2
        private set
    var urgentFirstWaypointCell: Int = -1
        private set
    var urgentApproachCell: Int = -1
        private set
    var urgentTargetIndex: Int = -1
        private set
    var urgentTouchMinX: Int = 0
        private set
    var urgentTouchMaxX: Int = 0
        private set
    var urgentTouchMinY: Int = 0
        private set
    var urgentTouchMaxY: Int = 0
        private set

    private fun ensureBuffers(cellCount: Int) {
        val states = cellCount * BotHazardModel.MAX_SAFE_INTERVALS_PER_CELL
        if (bufCells < cellCount || bufStates < states) {
            bufCells = cellCount
            bufStates = states
            stateEpoch = IntArray(states)
            earliestArriveMs = IntArray(states)
            stateFirstDir = IntArray(states)
            stateFirstWaypoint = IntArray(states)
            stateSecondWaypoint = IntArray(states)
            cellReachedEpoch = IntArray(cellCount)
            heapStates = IntArray(states + 16)
            heapTimes = IntArray(states + 16)
            standDist = IntArray(cellCount)
            standArriveMs = IntArray(cellCount)
            standFirstDir = IntArray(cellCount)
            standFirstWaypoint = IntArray(cellCount)
            standQueue = IntArray(cellCount)
            searchEpoch = 1
        }
    }

    private fun nextEpoch(): Int {
        searchEpoch++
        if (searchEpoch >= Int.MAX_VALUE - 2) {
            stateEpoch.fill(0)
            cellReachedEpoch.fill(0)
            searchEpoch = 1
        }
        heapSize = 0
        return searchEpoch
    }

    private fun heapPush(state: Int, arriveMs: Int) {
        if (heapSize >= heapStates.size) {
            val newCap = heapStates.size * 2
            heapStates = heapStates.copyOf(newCap)
            heapTimes = heapTimes.copyOf(newCap)
        }
        var idx = heapSize++
        while (idx > 0) {
            val parent = (idx - 1) ushr 1
            if (heapTimes[parent] <= arriveMs) break
            heapStates[idx] = heapStates[parent]
            heapTimes[idx] = heapTimes[parent]
            idx = parent
        }
        heapStates[idx] = state
        heapTimes[idx] = arriveMs
    }

    private fun heapPopState(): Int {
        val top = heapStates[0]
        val lastIdx = --heapSize
        if (lastIdx > 0) {
            val lastState = heapStates[lastIdx]
            val lastTime = heapTimes[lastIdx]
            var idx = 0
            val half = lastIdx ushr 1
            while (idx < half) {
                var child = (idx shl 1) + 1
                val right = child + 1
                if (right < lastIdx && heapTimes[right] < heapTimes[child]) {
                    child = right
                }
                if (lastTime <= heapTimes[child]) break
                heapStates[idx] = heapStates[child]
                heapTimes[idx] = heapTimes[child]
                idx = child
            }
            heapStates[idx] = lastState
            heapTimes[idx] = lastTime
        }
        return top
    }

    private fun relaxState(
        epoch: Int,
        state: Int,
        arriveMs: Int,
        firstDir: Int,
        firstWp: Int,
        secondWp: Int,
    ) {
        if (stateEpoch[state] == epoch && arriveMs >= earliestArriveMs[state]) return
        stateEpoch[state] = epoch
        earliestArriveMs[state] = arriveMs
        stateFirstDir[state] = firstDir
        stateFirstWaypoint[state] = firstWp
        stateSecondWaypoint[state] = secondWp
        heapPush(state, arriveMs)
    }

    /**
     * 从起始位姿注入 SIPP 种子状态：
     * - 若 `startPosX < 0` 或已严格对齐 `startCell` 格心轨道：直接注入 `(startCell, interval)`；
     * - 若存在亚格偏移：使用 [SimKinematics] 逐帧（30ms）模拟接入本格格心与四邻格格心的“先归心/先直冲”两类微机动桥接，
     *   仅保留全程 `32×15 < 320 px²` 安全的桥接落点。
     *
     * @return 最长可存活微机动的兜底时刻（用于全盘必死时挑选拖延最久的方向）。
     */
    private fun seedEntryStates(
        hazard: BotHazardModel,
        epoch: Int,
        startCell: Int,
        startMs: Int,
        startPosX: Int,
        startPosY: Int,
        startRemSubPx: Long,
        speedLevel: Int,
        invulnEndMs: Int,
        canPassBox: Boolean,
        avoidObstacles: Boolean,
        startBlockedMask: Int,
        originEdgeBlockedMask: Int = 0,
        avoidOverwrite: BooleanArray?,
        cruiseBombRayMarginMs: Int = 0,
        dirOrder: IntArray = DEFAULT_DIR_ORDER,
    ): Long {
        var bestSurviveMs = -1
        var bestSurviveDir = -1
        val cols = hazard.cols
        val selfR = startCell / cols
        val selfC = startCell % cols
        val centerSelfX = BotHazardModel.cellCenterX(selfC)
        val centerSelfY = BotHazardModel.cellCenterY(selfR)

        val stepTol = maxStepPxForSpeed(speedLevel)
        val onSelfColRail = isOnColRail(startPosX, centerSelfX, stepTol)
        val onSelfRowRail = isOnRowRail(startPosY, centerSelfY, stepTol)

        // 1) 抽象格心起点或已在本格零探出安全轨道带内
        if (startPosX < 0 || (onSelfColRail && onSelfRowRail &&
                !hazard.isHitboxUnsafeEver(startPosX, startPosY, max(startMs, invulnEndMs)))
        ) {
            val checkT = max(startMs, invulnEndMs)
            val k = if (startMs >= checkT) {
                hazard.findSafeIntervalContaining(startCell, startMs)
            } else {
                // 处于无敌保护期内：可注入覆盖无敌结束时刻的安全窗，或当前无敌期可停留的任意安全窗
                val kAfter = hazard.findSafeIntervalContaining(startCell, invulnEndMs)
                if (kAfter >= 0) kAfter else hazard.findSafeIntervalContaining(startCell, startMs)
            }
            if (k >= 0) {
                val base = hazard.intervalBase(startCell)
                if (hazard.safeStartFlat[base + k] <= max(startMs, invulnEndMs)) {
                    val s = base + k
                    relaxState(epoch, s, startMs, firstDir = -1, firstWp = startCell, secondWp = -1)
                    val survive = hazard.safeEndFlat[s]
                    if (survive > bestSurviveMs) {
                        bestSurviveMs = survive
                        bestSurviveDir = -1
                    }
                }
            } else if (invulnEndMs > startMs) {
                // 无敌结束瞬间仍着火，但可在无敌结束前从本格迈出：注入首个右端点 > startMs 的窗口或虚拟起点展开首步
                seedDirectNeighborsFromAlignedStart(
                    hazard = hazard,
                    epoch = epoch,
                    startCell = startCell,
                    startMs = startMs,
                    speedLevel = speedLevel,
                    invulnEndMs = invulnEndMs,
                    canPassBox = canPassBox,
                    avoidObstacles = avoidObstacles,
                    startBlockedMask = startBlockedMask or originEdgeBlockedMask,
                    avoidOverwrite = avoidOverwrite,
                    dirOrder = dirOrder,
                )
            }
            return packFallback(bestSurviveMs, bestSurviveDir)
        }

        // 2) 真实亚格偏移起点：先检查当前 0ms 是否已受火（无无敌保护时）
        if (startMs >= invulnEndMs && hazard.isHitboxUnsafeAtMs(startPosX, startPosY, startMs)) {
            // 当前帧脚底已踩在火上：仍尝试四向逐帧逃离（若 1~2 帧能拉出 320px² 则赋予极高求生兜底优先级）
            for (step in 0 until 4) {
                val d = dirOrder[step]
                if ((startBlockedMask and (1 shl d)) != 0) continue
                val clearMs = simulateEscapeFromActiveFlame(
                    hazard, epoch, startCell, startPosX, startPosY, startRemSubPx, d, speedLevel, canPassBox,
                )
                if (clearMs > bestSurviveMs) {
                    bestSurviveMs = clearMs
                    bestSurviveDir = d
                }
            }
            return packFallback(bestSurviveMs, bestSurviveDir)
        }

        // 2a) 微机动桥接至本格格心 (centerSelfX, centerSelfY)（最多 2 种轴顺序：先 Y 后 X / 先 X 后 Y）
        val needX = startPosX != centerSelfX
        val needY = startPosY != centerSelfY
        if (!needX && !needY) {
            // 已严格停在格心时同样注入当前安全时间窗，消除“偏心 1px 会经桥接注入原地等待种子、严格格心却漏种”的奇点
            val checkT = max(startMs, invulnEndMs)
            val k = hazard.findSafeIntervalContaining(startCell, checkT)
            if (k >= 0) {
                val base = hazard.intervalBase(startCell)
                if (hazard.safeStartFlat[base + k] <= checkT) {
                    val s = base + k
                    relaxState(epoch, s, startMs, firstDir = -1, firstWp = startCell, secondWp = -1)
                    val survive = hazard.safeEndFlat[s]
                    if (survive > bestSurviveMs) {
                        bestSurviveMs = survive
                        bestSurviveDir = -1
                    }
                }
            }
        }
        if (needY) {
            val f1 = simulateLBridgeToCenter(
                hazard = hazard,
                epoch = epoch,
                targetRow = selfR,
                targetCol = selfC,
                startMs = startMs,
                startPosX = startPosX,
                startPosY = startPosY,
                startRemSubPx = startRemSubPx,
                speedLevel = speedLevel,
                invulnEndMs = invulnEndMs,
                canPassBox = canPassBox,
                startBlockedMask = startBlockedMask,
                verticalFirst = true,
                firstWaypointHint = startCell,
            )
            if (unpackSurviveMs(f1) > bestSurviveMs) {
                bestSurviveMs = unpackSurviveMs(f1)
                bestSurviveDir = unpackFirstDir(f1)
            }
        }
        if (needX) {
            val f2 = simulateLBridgeToCenter(
                hazard = hazard,
                epoch = epoch,
                targetRow = selfR,
                targetCol = selfC,
                startMs = startMs,
                startPosX = startPosX,
                startPosY = startPosY,
                startRemSubPx = startRemSubPx,
                speedLevel = speedLevel,
                invulnEndMs = invulnEndMs,
                canPassBox = canPassBox,
                startBlockedMask = startBlockedMask,
                verticalFirst = false,
                firstWaypointHint = startCell,
            )
            if (unpackSurviveMs(f2) > bestSurviveMs) {
                bestSurviveMs = unpackSurviveMs(f2)
                bestSurviveDir = unpackFirstDir(f2)
            }
        }

        // 2b) 微机动桥接至四向相邻格心（同时测试“先归心再跨格”与“先直接冲出再归心”）
        val neighborCruiseMarginMs = if (cruiseBombRayMarginMs > 0) {
            (cruiseBombRayMarginMs - BotHazardModel.CRUISE_BRIDGE_HYSTERESIS_MS)
                .coerceAtLeast(BotHazardModel.URGENT_HAZARD_MS)
        } else {
            0
        }
        for (step in 0 until 4) {
            val d = dirOrder[step]
            if ((originEdgeBlockedMask and (1 shl d)) != 0) continue
            val nr = selfR + BotHazardModel.DIR_DR[d]
            val nc = selfC + BotHazardModel.DIR_DC[d]
            if (nr !in 0 until hazard.rows || nc !in 0 until cols) continue
            val nCell = nr * cols + nc
            if (avoidOverwrite != null && avoidOverwrite[nCell]) continue
            if (avoidObstacles && hazard.hasObstacle[nCell]) continue
            if (BotHazardModel.blocksMove(hazard.terrain[nCell])) continue

            val mainIsVertical = BotHazardModel.DIR_DR[d] != 0
            val needCrossRailAlign = (!mainIsVertical && !onSelfRowRail) || (mainIsVertical && !onSelfColRail)
            // 顺序 A：先对齐垂直于 d 的轨道轴，再沿 d 跨入 nCell（标准格心轨道走法）
            val fa = simulateLBridgeToCenter(
                hazard = hazard,
                epoch = epoch,
                targetRow = nr,
                targetCol = nc,
                startMs = startMs,
                startPosX = startPosX,
                startPosY = startPosY,
                startRemSubPx = startRemSubPx,
                speedLevel = speedLevel,
                invulnEndMs = invulnEndMs,
                canPassBox = canPassBox,
                startBlockedMask = startBlockedMask,
                verticalFirst = !mainIsVertical,
                firstWaypointHint = if (needCrossRailAlign) startCell else nCell,
                cruiseBombRayMarginMs = neighborCruiseMarginMs,
            )
            if (unpackSurviveMs(fa) > bestSurviveMs) {
                bestSurviveMs = unpackSurviveMs(fa)
                bestSurviveDir = unpackFirstDir(fa)
            }

            // 顺序 B：先直接沿 d 冲出当前格，再在邻格归心（应对当前列/行即将爆炸来不及先归心的极限逃生）
            if (needCrossRailAlign) {
                val fb = simulateLBridgeToCenter(
                    hazard = hazard,
                    epoch = epoch,
                    targetRow = nr,
                    targetCol = nc,
                    startMs = startMs,
                    startPosX = startPosX,
                    startPosY = startPosY,
                    startRemSubPx = startRemSubPx,
                    speedLevel = speedLevel,
                    invulnEndMs = invulnEndMs,
                    canPassBox = canPassBox,
                    startBlockedMask = startBlockedMask,
                    verticalFirst = mainIsVertical,
                    firstWaypointHint = nCell,
                    cruiseBombRayMarginMs = neighborCruiseMarginMs,
                )
                if (unpackSurviveMs(fb) > bestSurviveMs) {
                    bestSurviveMs = unpackSurviveMs(fb)
                    bestSurviveDir = unpackFirstDir(fb)
                }
            }
        }

        // 2c) 若四向与本格格心均被堵死（例如 1×1 封锁且亚格卡位），允许原地不动作为存活终态候选
        if (heapSize == 0) {
            val firstHit = hazard.firstHitboxUnsafeMs(startPosX, startPosY, max(startMs, invulnEndMs), BotHazardModel.MAX_HORIZON_MS)
            if (firstHit > bestSurviveMs) {
                bestSurviveMs = firstHit
                bestSurviveDir = -1
            }
        }

        return packFallback(bestSurviveMs, bestSurviveDir)
    }

    private fun packFallback(surviveMs: Int, firstDir: Int): Long =
        (surviveMs.toLong() shl 32) or (firstDir.toLong() and 0xFFFF_FFFFL)

    private fun unpackSurviveMs(packed: Long): Int = (packed shr 32).toInt()

    private fun unpackFirstDir(packed: Long): Int = packed.toInt()

    private fun seedDirectNeighborsFromAlignedStart(
        hazard: BotHazardModel,
        epoch: Int,
        startCell: Int,
        startMs: Int,
        speedLevel: Int,
        invulnEndMs: Int,
        canPassBox: Boolean,
        avoidObstacles: Boolean,
        startBlockedMask: Int,
        avoidOverwrite: BooleanArray?,
        dirOrder: IntArray = DEFAULT_DIR_ORDER,
    ) {
        val cols = hazard.cols
        val r = startCell / cols
        val c = startCell % cols
        val stepMs = BotHazardModel.stepTimeMs(speedLevel)
        for (step in 0 until 4) {
            val d = dirOrder[step]
            if ((startBlockedMask and (1 shl d)) != 0) continue
            val nr = r + BotHazardModel.DIR_DR[d]
            val nc = c + BotHazardModel.DIR_DC[d]
            if (nr !in 0 until hazard.rows || nc !in 0 until cols) continue
            val nCell = nr * cols + nc
            if (avoidOverwrite != null && avoidOverwrite[nCell]) continue
            if (!hazard.isPassableAt(nCell, startMs, canPassBox, avoidObstacles)) continue
            val exitMs = BotHazardModel.railExitHurtboxMs(d, stepMs)
            if (startMs + exitMs > invulnEndMs) continue
            val arriveMs = startMs + stepMs
            val k = hazard.findSafeIntervalContaining(nCell, max(arriveMs, invulnEndMs))
            if (k >= 0) {
                val base = hazard.intervalBase(nCell)
                if (hazard.safeStartFlat[base + k] <= max(startMs + BotHazardModel.railEnterHurtboxMs(d, stepMs), invulnEndMs) &&
                    arriveMs < hazard.safeEndFlat[base + k]
                ) {
                    relaxState(epoch, base + k, arriveMs, firstDir = d, firstWp = nCell, secondWp = -1)
                }
            }
        }
    }

    /**
     * 用同源 [SimKinematics] 逐帧（30ms）模拟从 `(startPosX, startPosY)` 经最多两段正交轴向滑行抵达 `(targetRow, targetCol)` 格心。
     */
    private fun simulateLBridgeToCenter(
        hazard: BotHazardModel,
        epoch: Int,
        targetRow: Int,
        targetCol: Int,
        startMs: Int,
        startPosX: Int,
        startPosY: Int,
        startRemSubPx: Long,
        speedLevel: Int,
        invulnEndMs: Int,
        canPassBox: Boolean,
        startBlockedMask: Int,
        verticalFirst: Boolean,
        firstWaypointHint: Int,
        cruiseBombRayMarginMs: Int = 0,
    ): Long {
        val tx = BotHazardModel.cellCenterX(targetCol)
        val ty = BotHazardModel.cellCenterY(targetRow)
        val stepTol = maxStepPxForSpeed(speedLevel)
        bridgeCursor.set(startPosX, startPosY, startRemSubPx)

        var curMs = startMs
        var firstIssuedDir = -1
        var maxSurvive = startMs
        val maxTicks = 28 // 840ms 足以完成任意单格 L 形归心跨越（即使 1 档移速）

        for (tick in 0 until maxTicks) {
            val onCol = isOnColRail(bridgeCursor.posX, tx, stepTol)
            val onRow = isOnRowRail(bridgeCursor.posY, ty, stepTol)
            if (onCol && onRow) break

            val dx = if (onCol) 0 else tx - bridgeCursor.posX
            val dy = if (onRow) 0 else ty - bridgeCursor.posY
            if (dx == 0 && dy == 0) break

            val dirIdx = if (verticalFirst) {
                when {
                    dy < 0 -> 1 // UP
                    dy > 0 -> 3 // DOWN
                    dx < 0 -> 0 // LEFT
                    else -> 2   // RIGHT
                }
            } else {
                when {
                    dx < 0 -> 0 // LEFT
                    dx > 0 -> 2 // RIGHT
                    dy < 0 -> 1 // UP
                    else -> 3   // DOWN
                }
            }

            if (tick == 0) {
                if ((startBlockedMask and (1 shl dirIdx)) != 0) {
                    return packFallback(-1, -1)
                }
                firstIssuedDir = dirIdx
            }

            val prevX = bridgeCursor.posX
            val prevY = bridgeCursor.posY
            hazard.stepKinematics(
                cursor = bridgeCursor,
                dir = BotHazardModel.DIR_ENUMS[dirIdx],
                speedLevel = speedLevel,
                dtMs = SimConfig.CLIENT_TICK_MS,
                timeMs = curMs,
                canPassBox = canPassBox,
            )
            if (!bridgeCursor.moved || (bridgeCursor.posX == prevX && bridgeCursor.posY == prevY)) {
                return packFallback(maxSurvive, firstIssuedDir)
            }

            val nextMs = curMs + SimConfig.CLIENT_TICK_MS.toInt()
            // 检查该帧落点在 [curMs, nextMs] 内是否安全（受无敌窗口保护的时段跳过）
            val checkStart = max(curMs, invulnEndMs)
            if (checkStart <= nextMs &&
                hazard.isHitboxUnsafeMsRange(bridgeCursor.posX, bridgeCursor.posY, checkStart, nextMs)
            ) {
                return packFallback(maxSurvive, firstIssuedDir)
            }
            curMs = nextMs
            maxSurvive = curMs
        }

        if (!isOnColRail(bridgeCursor.posX, tx, stepTol) || !isOnRowRail(bridgeCursor.posY, ty, stepTol)) {
            return packFallback(maxSurvive, firstIssuedDir)
        }

        val targetCell = targetRow * hazard.cols + targetCol
        val checkT = max(curMs, invulnEndMs)
        val k = hazard.findSafeIntervalContaining(targetCell, checkT)
        if (k >= 0) {
            val base = hazard.intervalBase(targetCell)
            val s = base + k
            val rv = hazard.safeEndFlat[s]
            maxSurvive = max(maxSurvive, rv)
            if (cruiseBombRayMarginMs > 0 &&
                hazard.cellBombMask[targetCell] != 0L &&
                rv < BotHazardModel.INF_TIME &&
                curMs + cruiseBombRayMarginMs >= rv
            ) {
                return packFallback(maxSurvive, firstIssuedDir)
            }
            val wp1 = firstWaypointHint
            val wp2 = if (wp1 != targetCell) targetCell else -1
            relaxState(epoch, s, curMs, firstDir = firstIssuedDir, firstWp = wp1, secondWp = wp2)
        }
        return packFallback(maxSurvive, firstIssuedDir)
    }

    /** 当前帧已处于火焰中时，尝试沿 `dirIdx` 连续冲刺脱离火焰并接入首个安全格心。 */
    private fun simulateEscapeFromActiveFlame(
        hazard: BotHazardModel,
        epoch: Int,
        startCell: Int,
        startPosX: Int,
        startPosY: Int,
        startRemSubPx: Long,
        dirIdx: Int,
        speedLevel: Int,
        canPassBox: Boolean,
    ): Int {
        bridgeCursor.set(startPosX, startPosY, startRemSubPx)
        var curMs = 0
        var prevArea = hazard.hitboxFlameAreaAtMs(startPosX, startPosY, 0)
        for (tick in 0 until 16) {
            hazard.stepKinematics(
                cursor = bridgeCursor,
                dir = BotHazardModel.DIR_ENUMS[dirIdx],
                speedLevel = speedLevel,
                dtMs = SimConfig.CLIENT_TICK_MS,
                timeMs = curMs,
                canPassBox = canPassBox,
            )
            if (!bridgeCursor.moved) return -1
            curMs += SimConfig.CLIENT_TICK_MS.toInt()
            val area = hazard.hitboxFlameAreaAtMs(bridgeCursor.posX, bridgeCursor.posY, curMs)
            if (area < SimConfig.FLAME_HIT_MIN_AREA) {
                val r = SimConfig.pixelToGridRow(bridgeCursor.posY, hazard.rows)
                val c = SimConfig.pixelToGridCol(bridgeCursor.posX, hazard.cols)
                val cell = r * hazard.cols + c
                val alignMs = curMs + BotHazardModel.manhattanTimeMs(bridgeCursor.posX, bridgeCursor.posY, r, c, speedLevel)
                val k = hazard.findSafeIntervalContaining(cell, alignMs)
                if (k >= 0) {
                    val s = hazard.intervalBase(cell) + k
                    relaxState(epoch, s, alignMs, firstDir = dirIdx, firstWp = cell, secondWp = -1)
                    return hazard.safeEndFlat[s]
                }
                return 2_000 - curMs
            }
            if (area > prevArea) return -1
            prevArea = area
        }
        return -1
    }

    /**
     * 核心连续时间 SIPP 搜索（战术估值 / 危险逃生 / 放泡自救验证 / 敌人存活域统计一体化）。
     */
    fun searchTacticalOrEscape(
        hazard: BotHazardModel,
        startCell: Int,
        startMs: Int = 0,
        startPosX: Int,
        startPosY: Int,
        startRemSubPx: Long = 0L,
        speedLevel: Int,
        minEvalMs: Int,
        maxSearchMs: Int = BotHazardModel.MAX_HORIZON_MS,
        requireEscapeAtEnd: Boolean,
        scoringMode: Boolean,
        inDangerMode: Boolean,
        invulnEndMs: Int,
        canPassBox: Boolean,
        avoidObstacles: Boolean,
        cellStaticScore: IntArray?,
        safeDist: IntArray?,
        distToEnemy: IntArray?,
        localThreatDist: Int,
        prevDirIdx: Int,
        dirInertiaBonus: Int,
        startBlockedMask: Int,
        originEdgeBlockedMask: Int = 0,
        avoidOverwrite: BooleanArray? = null,
        directItemValue: IntArray? = null,
        firstDirPenalty: IntArray? = null,
        dangerCrowdPenalty: IntArray? = null,
        dirOrderSalt: Int = -1,
    ): Boolean {
        outFound = false
        outBestDir = -1
        outFallbackDir = -1
        outFirstWaypointCell = startCell
        outSecondWaypointCell = -1
        outGoalCell = startCell
        outBestArriveMs = 0
        outBestScore = Int.MIN_VALUE
        outBestEscapeDirs = 0
        outVisitedCells = 0

        val cellCount = hazard.cellCount
        val cols = hazard.cols
        val rows = hazard.rows
        if (startCell !in 0 until cellCount) return false

        ensureBuffers(cellCount)
        val epoch = nextEpoch()
        val effInvuln = if (scoringMode) invulnEndMs.coerceAtLeast(0) else 0
        val stepMs = BotHazardModel.stepTimeMs(speedLevel)
        val cappedMaxMs = maxSearchMs.coerceIn(0, BotHazardModel.MAX_HORIZON_MS)

        val cruiseBombRayMarginMs = if (scoringMode && !inDangerMode) {
            BotHazardModel.cruiseBombRayMarginMs(stepMs)
        } else {
            0
        }

        val dirOrder = resolveDirOrder(dirOrderSalt)
        val seedFallback = seedEntryStates(
            hazard = hazard,
            epoch = epoch,
            startCell = startCell,
            startMs = startMs,
            startPosX = startPosX,
            startPosY = startPosY,
            startRemSubPx = startRemSubPx,
            speedLevel = speedLevel,
            invulnEndMs = effInvuln,
            canPassBox = canPassBox,
            avoidObstacles = avoidObstacles,
            startBlockedMask = startBlockedMask,
            originEdgeBlockedMask = originEdgeBlockedMask,
            avoidOverwrite = avoidOverwrite,
            cruiseBombRayMarginMs = cruiseBombRayMarginMs,
            dirOrder = dirOrder,
        )
        var maxSurviveMs = unpackSurviveMs(seedFallback)
        outFallbackDir = unpackFirstDir(seedFallback)

        // 兜底：若亚格四向被封死但原地永久安全，直接接纳原地等待解
        if (heapSize == 0 && startPosX >= 0 && maxSurviveMs >= BotHazardModel.INF_TIME) {
            outFound = true
            outBestDir = -1
            outFirstWaypointCell = startCell
            outSecondWaypointCell = -1
            outGoalCell = startCell
            outBestArriveMs = 0
            outBestScore = (cellStaticScore?.get(startCell) ?: 0) - (firstDirPenalty?.get(4) ?: 0)
            outVisitedCells = 1
            return true
        }

        while (heapSize > 0) {
            val state = heapPopState()
            val arriveMs = earliestArriveMs[state]
            if (arriveMs > cappedMaxMs) continue

            val cell = state / BotHazardModel.MAX_SAFE_INTERVALS_PER_CELL
            val safeStart = hazard.safeStartFlat[state]
            val safeEnd = hazard.safeEndFlat[state]
            val firstDir = stateFirstDir[state]
            val effectiveFirstDir = if (firstDir < 0) -1 else firstDir
            val firstWp = stateFirstWaypoint[state]
            val secondWp = stateSecondWaypoint[state]

            if (safeEnd > maxSurviveMs) {
                maxSurviveMs = safeEnd
                outFallbackDir = effectiveFirstDir
            }

            // 评估该安全时间窗是否可作为合法终态（在窗内可存活到 >= max(minEvalMs, latestEventMs) 或在 minEvalMs 时刻安全驻留）
            val canWaitUntilEval = minEvalMs < max(safeEnd, effInvuln)
            if (canWaitUntilEval) {
                val evalMs = max(arriveMs, minEvalMs)
                val validTerminal = if (scoringMode) {
                    // 战术/逃生模式要求最终落脚安全窗一直持续到全场所有当前水泡火焰结束之后（永久安全窗 safeEnd == INF_TIME）
                    safeEnd == BotHazardModel.INF_TIME || max(evalMs, effInvuln) > hazard.latestEventMs
                } else {
                    // 敌人可达空间统计模式（tacticalHorizonMs）：只要在 evalMs 时刻处于安全窗内即可计入存活域
                    evalMs < max(safeEnd, effInvuln)
                }

                if (validTerminal) {
                    val escapeDirs = hazard.countEscapeDirsAtMs(
                        cell = cell,
                        timeMs = evalMs,
                        stepMs = stepMs,
                        canPassBox = canPassBox,
                        avoidObstacles = false,
                    )
                    if (!requireEscapeAtEnd || escapeDirs > 0) {
                        if (cellReachedEpoch[cell] != epoch) {
                            cellReachedEpoch[cell] = epoch
                            outVisitedCells++
                        }

                        val score = if (scoringMode) {
                            computeTerminalScore(
                                hazard = hazard,
                                cell = cell,
                                arriveMs = arriveMs,
                                stepMs = stepMs,
                                escapeDirs = escapeDirs,
                                firstDir = effectiveFirstDir,
                                inDangerMode = inDangerMode,
                                cellStaticScore = cellStaticScore,
                                directItemValue = directItemValue,
                                safeDist = safeDist,
                                distToEnemy = distToEnemy,
                                localThreatDist = localThreatDist,
                                prevDirIdx = prevDirIdx,
                                dirInertiaBonus = dirInertiaBonus,
                                firstDirPenalty = firstDirPenalty,
                                dangerCrowdPenalty = dangerCrowdPenalty,
                            )
                        } else {
                            -arriveMs
                        }

                        if (!outFound || score > outBestScore) {
                            outFound = true
                            outBestScore = score
                            outBestDir = effectiveFirstDir
                            outFirstWaypointCell = firstWp
                            outSecondWaypointCell = if (secondWp >= 0) secondWp else -1
                            outGoalCell = cell
                            outBestArriveMs = arriveMs
                            outBestEscapeDirs = escapeDirs
                        }
                    }
                }
            }

            // 沿格心轨道向四向邻格做精确连续时间 SIPP 转移
            val r = cell / cols
            val c = cell % cols
            val isAlignedOrigin = cell == startCell && firstDir == -1
            val isOriginForBlockMask = isAlignedOrigin || (cell == startCell && firstWp == startCell && firstDir >= 0)
            val effectiveOriginBlockMask = startBlockedMask or originEdgeBlockedMask
            val effSafeEndU = max(safeEnd, effInvuln)

            for (step in 0 until 4) {
                val d = dirOrder[step]
                if (isOriginForBlockMask && (effectiveOriginBlockMask and (1 shl d)) != 0) continue
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (avoidOverwrite != null && avoidOverwrite[nCell]) continue
                val t = hazard.terrain[nCell]
                if (BotHazardModel.blocksMove(t)) continue
                if (avoidObstacles && hazard.hasObstacle[nCell]) continue

                var minPassDepMs = arriveMs
                if ((t == BotHazardModel.TERRAIN_BOX || t == BotHazardModel.TERRAIN_BREAKING_BOX) && !canPassBox) {
                    val walkableT = hazard.boxWalkableMs[nCell]
                    if (walkableT >= BotHazardModel.INF_TIME) continue
                    minPassDepMs = max(minPassDepMs, walkableT)
                }
                val bIdx = hazard.bombAtCell[nCell]
                if (bIdx >= 0) {
                    minPassDepMs = max(minPassDepMs, hazard.bombExplodeMs[bIdx] + 1)
                }

                val exitMs = BotHazardModel.railExitHurtboxMs(d, stepMs)
                val enterMs = BotHazardModel.railEnterHurtboxMs(d, stepMs)
                if (minPassDepMs + exitMs > effSafeEndU) continue

                // 双格同时燃烧跨界保护偏移（脚底框首次碰到 nCell 1px 的时刻 vs 完全离开 cell 0px 的时刻）
                val touchNextPx = when (d) {
                    1 -> 25 // UP
                    3 -> 2  // DOWN
                    else -> 5 // LEFT / RIGHT
                }
                val leavePrevPx = when (d) {
                    1 -> 40 // UP
                    3 -> 16 // DOWN
                    else -> 36 // LEFT / RIGHT
                }
                val touchNextMs = (touchNextPx * stepMs) / SimConfig.CELL_PX
                val leavePrevMs = (leavePrevPx * stepMs + SimConfig.CELL_PX - 1) / SimConfig.CELL_PX

                val nBase = hazard.intervalBase(nCell)
                val nCnt = hazard.safeIntervalCount[nCell].toInt()
                for (k in 0 until nCnt) {
                    val lv = hazard.safeStartFlat[nBase + k]
                    val rv = hazard.safeEndFlat[nBase + k]
                    val effRv = max(rv, effInvuln)

                    var depMs = minPassDepMs
                    if (lv > effInvuln) {
                        depMs = max(depMs, lv - enterMs)
                    }

                    // 若源格下一次起火时刻 < 目标格上一次熄火时刻，跨界过渡区存在双格同时燃烧，必须避开重叠窗
                    if (lv > effInvuln && effSafeEndU < lv) {
                        val optWaitExtinguish = max(minPassDepMs, lv - touchNextMs)
                        depMs = if (optWaitExtinguish + exitMs <= effSafeEndU) {
                            optWaitExtinguish
                        } else if (depMs + leavePrevMs <= effSafeEndU) {
                            depMs
                        } else {
                            continue
                        }
                    }

                    if (depMs + exitMs > effSafeEndU) continue
                    val nextArriveMs = depMs + stepMs
                    if (nextArriveMs > cappedMaxMs) continue
                    if (nextArriveMs >= effRv) continue

                    // 常规巡航期不主动踏入余量不足（<= URGENT_HAZARD_MS + 单格跨出耗时）的水柱格，与危险态/护盾/MPC 对齐防斜角抽搐
                    if (cruiseBombRayMarginMs > 0 && hazard.cellBombMask[nCell] != 0L &&
                        rv < BotHazardModel.INF_TIME && nextArriveMs + cruiseBombRayMarginMs >= rv
                    ) {
                        continue
                    }

                    // 若当前仍在起点（含刚从亚格偏心归回 startCell 轨道带）且需先原地等待 >15ms 才能出发（如等水泡爆/火焰熄/箱子碎），
                    // 已归位时首步必须是原地等待 (-1)，未归位时绝不能提前塞入 secondWp = nCell，避免刚落回轨道就被无条件推进邻格再折返！
                    val mustWaitHere = depMs > arriveMs + 15
                    val mustWaitAtOrigin = isAlignedOrigin && mustWaitHere
                    val nextFirstDir = when {
                        mustWaitAtOrigin -> WAIT_DIR_SENTINEL
                        firstDir == -1 -> d
                        else -> firstDir
                    }
                    val nextWp1 = when {
                        mustWaitAtOrigin -> startCell
                        firstDir == -1 -> nCell
                        else -> firstWp
                    }
                    val nextWp2 = when {
                        mustWaitAtOrigin -> WAIT_DIR_SENTINEL
                        secondWp == WAIT_DIR_SENTINEL -> WAIT_DIR_SENTINEL
                        firstDir < 0 -> WAIT_DIR_SENTINEL
                        mustWaitHere && cell == firstWp -> WAIT_DIR_SENTINEL
                        secondWp == -1 && nCell != firstWp -> nCell
                        else -> secondWp
                    }
                    relaxState(epoch, nBase + k, nextArriveMs, nextFirstDir, nextWp1, nextWp2)
                }
            }
        }

        return outFound
    }

    private fun computeTerminalScore(
        hazard: BotHazardModel,
        cell: Int,
        arriveMs: Int,
        stepMs: Int,
        escapeDirs: Int,
        firstDir: Int,
        inDangerMode: Boolean,
        cellStaticScore: IntArray?,
        directItemValue: IntArray?,
        safeDist: IntArray?,
        distToEnemy: IntArray?,
        localThreatDist: Int,
        prevDirIdx: Int,
        dirInertiaBonus: Int,
        firstDirPenalty: IntArray?,
        dangerCrowdPenalty: IntArray?,
    ): Int {
        val timeBucketsApprox = arriveMs / 100
        var score: Int
        if (inDangerMode) {
            score = escapeDirs * 180 - (arriveMs * 65) / 100
            if (escapeDirs < 2) score -= 450
            val sd = safeDist?.get(cell) ?: INF_DIST
            if (sd < INF_DIST) score -= 95 * min(sd, 12)
            if (hazard.hasObstacle[cell]) score -= 220
            if (dangerCrowdPenalty != null) score -= dangerCrowdPenalty[cell]
        } else {
            val baseStatic = cellStaticScore?.get(cell) ?: 0
            val eDist = distToEnemy?.get(cell) ?: INF_DIST
            val localThreat = eDist <= localThreatDist || hazard.cellBombMask[cell] != 0L
            if (localThreat) {
                score = baseStatic + escapeDirs * 70 - timeBucketsApprox * 3
                if (escapeDirs < 2) score -= 200
                val sd = safeDist?.get(cell) ?: INF_DIST
                if (sd < INF_DIST) score -= 45 * min(sd, 12)
            } else {
                score = baseStatic + escapeDirs * 20 - timeBucketsApprox * 3
                if (escapeDirs < 2) score -= 25
                val sd = safeDist?.get(cell) ?: INF_DIST
                if (sd < INF_DIST) score -= 10 * min(sd, 12)
            }
            // 顺手拾取平滑补偿：SIPP 仅评终态格且到达时间惩罚极轻，对 5 步内安全直达的高价值道具按近距线性加权，
            // 避免因远端追敌总分略高而跳过脚边 1~3 步的高价值道具（线性归零以防边界阈值震荡）。
            val rawItem = directItemValue?.get(cell) ?: 0
            if (rawItem >= NEAR_ITEM_MIN_VALUE && !(eDist <= localThreatDist && escapeDirs <= 1)) {
                val maxNearMs = stepMs.coerceAtLeast(100) * NEAR_ITEM_MAX_STEPS
                if (arriveMs < maxNearMs) {
                    val proximity = (maxNearMs - arriveMs).toFloat() / maxNearMs.toFloat()
                    val enemyCaution = when {
                        eDist <= 3 -> 0.35f
                        eDist <= localThreatDist -> 0.65f
                        else -> 1.0f
                    }
                    val peak = rawItem.coerceAtMost(NEAR_ITEM_VALUE_CAP) * 0.60f + 400f
                    score += (peak * proximity * enemyCaution).toInt()
                }
            }
        }
        if (prevDirIdx in 0..3 && firstDir in 0..3) {
            if (firstDir == prevDirIdx) score += dirInertiaBonus
            else if (firstDir == BotHazardModel.oppositeDirIndex(prevDirIdx)) score -= dirInertiaBonus
        }
        if (firstDir < 0) score -= 18
        if (firstDirPenalty != null) {
            score -= firstDirPenalty[if (firstDir in 0..3) firstDir else 4]
        }
        return score
    }

    /** 快速统计某实体在 `horizonMs` 时刻可存活抵达的空地格总数（用于评估敌人逃生域压缩量）。 */
    fun countReachableSafeArea(
        hazard: BotHazardModel,
        startCell: Int,
        speedLevel: Int,
        horizonMs: Int,
    ): Int {
        searchTacticalOrEscape(
            hazard = hazard,
            startCell = startCell,
            startMs = 0,
            startPosX = -1,
            startPosY = -1,
            startRemSubPx = 0L,
            speedLevel = speedLevel,
            minEvalMs = horizonMs,
            maxSearchMs = horizonMs + 300,
            requireEscapeAtEnd = false,
            scoringMode = false,
            inDangerMode = false,
            invulnEndMs = 0,
            canPassBox = false,
            avoidObstacles = false,
            cellStaticScore = null,
            safeDist = null,
            distToEnemy = null,
            localThreatDist = 0,
            prevDirIdx = -1,
            dirInertiaBonus = 0,
            startBlockedMask = 0,
        )
        return outVisitedCells
    }

    /**
     * 紧急受困目标（救队友 / 补刀受困敌）精确时空寻路：
     * - 同时支持**进入受困者同格碰触**与**站在安全相邻格边缘隔火线探手 `32px` 碰触**
     *   （当受困者所在格正燃烧或即将引爆，但在相邻安全格内存在满足 `|dx|<=30, |dy|<=30` 且 `32×15 < 320 px²` 的安全碰触带时，自动解锁隔火救人/补刀！）。
     */
    fun searchUrgentTrappedTarget(
        hazard: BotHazardModel,
        startCell: Int,
        startPosX: Int,
        startPosY: Int,
        startRemSubPx: Long,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        startBlockedMask: Int,
        targetCells: IntArray,
        targetPosX: IntArray,
        targetPosY: IntArray,
        targetTrapped: BooleanArray,
        targetTrappedRemMs: LongArray,
        targetCount: Int,
    ): Boolean {
        urgentFound = false
        urgentFirstDir = -2
        urgentFirstWaypointCell = -1
        urgentApproachCell = -1
        urgentTargetIndex = -1

        var anyTrapped = false
        for (i in 0 until targetCount) {
            if (targetTrapped[i] && !(targetPosX[i] == 0 && targetPosY[i] == 0)) {
                anyTrapped = true
                break
            }
        }
        if (!anyTrapped) return false

        val cellCount = hazard.cellCount
        val cols = hazard.cols
        val rows = hazard.rows
        if (startCell !in 0 until cellCount) return false

        ensureBuffers(cellCount)
        val epoch = nextEpoch()
        val stepMs = BotHazardModel.stepTimeMs(speedLevel)
        val maxUrgentMs = 3_500

        seedEntryStates(
            hazard = hazard,
            epoch = epoch,
            startCell = startCell,
            startMs = 0,
            startPosX = startPosX,
            startPosY = startPosY,
            startRemSubPx = startRemSubPx,
            speedLevel = speedLevel,
            invulnEndMs = invulnEndMs,
            canPassBox = canPassBox,
            avoidObstacles = true,
            startBlockedMask = startBlockedMask,
            avoidOverwrite = null,
        )

        var bestFinishMs = Int.MAX_VALUE

        while (heapSize > 0) {
            val state = heapPopState()
            val arriveMs = earliestArriveMs[state]
            if (arriveMs >= bestFinishMs || arriveMs > maxUrgentMs) continue

            val cell = state / BotHazardModel.MAX_SAFE_INTERVALS_PER_CELL
            val safeEnd = hazard.safeEndFlat[state]
            val firstDir = stateFirstDir[state]
            val firstWp = stateFirstWaypoint[state]
            val r = cell / cols
            val c = cell % cols
            val cx = BotHazardModel.cellCenterX(c)
            val cy = BotHazardModel.cellCenterY(r)

            // 检查能否从当前安全格 (r, c) 直接或亚格微调碰触任一受困目标（含同格 & 四邻格跨界 32px 探身！）
            for (i in 0 until targetCount) {
                if (!targetTrapped[i]) continue
                val tx = targetPosX[i]
                val ty = targetPosY[i]
                if (tx == 0 && ty == 0) continue
                val tCell = targetCells[i]
                val tr = tCell / cols
                val tc = tCell % cols
                if (abs(tr - r) + abs(tc - c) > 1) continue

                // 计算在格 (r, c) 附近可合法站立且落入目标碰触框的像素交集矩形：
                // - 若目标就在当前格 (tCell == cell)，留 3px 安全内缩，确保各档移速稳定踩入；
                // - 若目标在相邻格 (tCell != cell)，仅当目标格自身存在近期火焰危险时才使用“隔格边缘 <=21px/<=9px 免伤探身”，
                //   否则留给后续扩展到 tCell 的同格节点处理（避免在远距离冲刺时卡在 32px 临界边沿）。
                val targetCellUnsafeSoon = hazard.isCellUnsafeMsRange(tCell, max(arriveMs, invulnEndMs), arriveMs + 800)
                if (tCell != cell && !targetCellUnsafeSoon &&
                    hazard.isPassableAt(tCell, arriveMs, canPassBox, avoidObstacles = true)
                ) {
                    continue
                }
                val margin = if (tCell == cell) 3 else 1
                val radius = SimConfig.TOUCH_RADIUS_PX - margin
                val maxBoardX = (cols - 1) * SimConfig.CELL_PX
                val maxBoardY = rows * SimConfig.CELL_PX - 1

                var cellAllowMinX = (c * SimConfig.CELL_PX - 20).coerceAtLeast(SimConfig.MIN_POS_X)
                var cellAllowMaxX = (c * SimConfig.CELL_PX + 19).coerceAtMost(maxBoardX)
                var cellAllowMinY = (r * SimConfig.CELL_PX + 19).coerceAtLeast(SimConfig.MIN_POS_Y)
                var cellAllowMaxY = (r * SimConfig.CELL_PX + 58).coerceAtMost(maxBoardY)
                if (tCell != cell) {
                    if (tc > c) cellAllowMaxX = (c * SimConfig.CELL_PX + 25).coerceAtMost(maxBoardX) // <=21px 探入右邻火格 (315 px² < 320)
                    if (tc < c) cellAllowMinX = (c * SimConfig.CELL_PX - 17).coerceAtLeast(SimConfig.MIN_POS_X) // <=21px 探入左邻火格
                    if (tr > r) cellAllowMaxY = (r * SimConfig.CELL_PX + 49).coerceAtMost(maxBoardY) // <=9px 探入下邻火格 (288 px² < 320)
                    if (tr < r) cellAllowMinY = (r * SimConfig.CELL_PX + 6).coerceAtLeast(SimConfig.MIN_POS_Y)
                }

                val rx0 = max(tx - radius, cellAllowMinX)
                val rx1 = min(tx + radius, cellAllowMaxX)
                val ry0 = max(ty - radius, cellAllowMinY)
                val ry1 = min(ty + radius, cellAllowMaxY)
                if (rx0 > rx1 || ry0 > ry1) continue

                // 取矩形内最靠近当前参考点的代表落点校验真实 32×15 受火与脱身时间
                val refX = if (cell == startCell && firstDir < 0 && startPosX >= 0) startPosX else cx
                val refY = if (cell == startCell && firstDir < 0 && startPosX >= 0) startPosY else cy
                val landX = refX.coerceIn(rx0, rx1)
                val landY = refY.coerceIn(ry0, ry1)
                val baseMs = if (cell == startCell && firstDir < 0 && startPosX >= 0) 0 else arriveMs
                val microMs = BotHazardModel.pxToDurationMs(abs(landX - refX) + abs(landY - refY), speedLevel)
                val touchMs = baseMs + microMs
                val rem = targetTrappedRemMs[i]
                if (rem > 0L && touchMs > 0 && touchMs + 200L >= rem) continue

                val postSafeEnd = touchMs + 550
                val checkStart = max(baseMs, invulnEndMs)
                if (checkStart <= postSafeEnd && hazard.isHitboxUnsafeMsRange(landX, landY, checkStart, postSafeEnd)) {
                    continue
                }
                if (tCell == cell && safeEnd < postSafeEnd && invulnEndMs < postSafeEnd) continue
                if (hazard.countEscapeDirsAtMs(cell, touchMs, stepMs, canPassBox, avoidObstacles = false) == 0 &&
                    safeEnd < BotHazardModel.INF_TIME
                ) {
                    continue
                }

                if (touchMs < bestFinishMs) {
                    bestFinishMs = touchMs
                    urgentFound = true
                    urgentFirstDir = if (firstDir < 0) -1 else firstDir
                    urgentFirstWaypointCell = firstWp
                    urgentApproachCell = cell
                    urgentTargetIndex = i
                    urgentTouchMinX = rx0
                    urgentTouchMaxX = rx1
                    urgentTouchMinY = ry0
                    urgentTouchMaxY = ry1
                }
            }

            // 继续向邻格扩展
            val isAlignedOrigin = cell == startCell && firstDir == -1
            val effSafeEndU = max(safeEnd, invulnEndMs)
            for (d in 0 until 4) {
                if (isAlignedOrigin && (startBlockedMask and (1 shl d)) != 0) continue
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                val t = hazard.terrain[nCell]
                if (BotHazardModel.blocksMove(t)) continue
                if (hazard.hasObstacle[nCell]) continue

                // 若目标格当前被碎裂中/即将摧毁的箱子或水泡阻挡，允许在当前安全格原地等待至最早可通行时刻再出发
                var minPassDepMs = arriveMs
                if ((t == BotHazardModel.TERRAIN_BOX || t == BotHazardModel.TERRAIN_BREAKING_BOX) && !canPassBox) {
                    val walkableT = hazard.boxWalkableMs[nCell]
                    if (walkableT >= BotHazardModel.INF_TIME) continue
                    minPassDepMs = max(minPassDepMs, walkableT)
                }
                val bIdx = hazard.bombAtCell[nCell]
                if (bIdx >= 0) {
                    minPassDepMs = max(minPassDepMs, hazard.bombExplodeMs[bIdx] + 1)
                }

                val exitMs = BotHazardModel.railExitHurtboxMs(d, stepMs)
                val enterMs = BotHazardModel.railEnterHurtboxMs(d, stepMs)
                if (minPassDepMs + exitMs > effSafeEndU) continue

                val nBase = hazard.intervalBase(nCell)
                val nCnt = hazard.safeIntervalCount[nCell].toInt()
                for (k in 0 until nCnt) {
                    val lv = hazard.safeStartFlat[nBase + k]
                    val rv = hazard.safeEndFlat[nBase + k]
                    var depMs = minPassDepMs
                    if (lv > invulnEndMs) {
                        if (effSafeEndU < lv) continue
                        depMs = max(depMs, lv - enterMs)
                    }
                    if (depMs + exitMs > effSafeEndU) continue
                    val nextArrive = depMs + stepMs
                    if (nextArrive >= bestFinishMs || nextArrive > maxUrgentMs) continue
                    if (nextArrive >= max(rv, invulnEndMs)) continue

                    val mustWaitAtOrigin = isAlignedOrigin && depMs > arriveMs + 15
                    val nextFirstDir = when {
                        mustWaitAtOrigin -> WAIT_DIR_SENTINEL
                        firstDir == -1 -> d
                        else -> firstDir
                    }
                    val nextWp1 = when {
                        mustWaitAtOrigin -> startCell
                        firstDir == -1 -> nCell
                        else -> firstWp
                    }
                    relaxState(epoch, nBase + k, nextArrive, nextFirstDir, nextWp1, -1)
                }
            }
        }

        return urgentFound
    }

    /**
     * 计算从当前真实像素位姿出发、`maxDist` 步内**全程安全可达**的格心站位表
     * （统一服务“移动-再放泡”、主动推箱与战略弹簧鞋起跳点搜索，首步同样经过精确 `32×15` 运动学桥接过滤）。
     */
    fun computeSafeStandReachability(
        hazard: BotHazardModel,
        startCell: Int,
        startPosX: Int,
        startPosY: Int,
        startRemSubPx: Long,
        speedLevel: Int,
        maxDist: Int,
        canPassBox: Boolean,
        avoidObstacles: Boolean,
        invulnEndMs: Int,
        startBlockedMask: Int,
        avoidOverwrite: BooleanArray? = null,
        dirOrderSalt: Int = -1,
    ): Int {
        val cellCount = hazard.cellCount
        val cols = hazard.cols
        val rows = hazard.rows
        standCount = 0
        if (startCell !in 0 until cellCount) return 0

        ensureBuffers(cellCount)
        standDist.fill(-1, 0, cellCount)
        standArriveMs.fill(BotHazardModel.INF_TIME, 0, cellCount)
        standFirstDir.fill(-1, 0, cellCount)
        standFirstWaypoint.fill(-1, 0, cellCount)

        val epoch = nextEpoch()
        val stepMs = BotHazardModel.stepTimeMs(speedLevel)
        val dirOrder = resolveDirOrder(dirOrderSalt)
        seedEntryStates(
            hazard = hazard,
            epoch = epoch,
            startCell = startCell,
            startMs = 0,
            startPosX = startPosX,
            startPosY = startPosY,
            startRemSubPx = startRemSubPx,
            speedLevel = speedLevel,
            invulnEndMs = invulnEndMs,
            canPassBox = canPassBox,
            avoidObstacles = avoidObstacles,
            startBlockedMask = startBlockedMask,
            avoidOverwrite = avoidOverwrite,
            dirOrder = dirOrder,
        )

        var head = 0
        var tail = 0
        while (heapSize > 0) {
            val s = heapPopState()
            val c = s / BotHazardModel.MAX_SAFE_INTERVALS_PER_CELL
            // 仅接纳全程永久安全（safeStart <= max(arrive, invuln) 且 safeEnd == INF_TIME）的桥接起点
            if (hazard.safeEndFlat[s] != BotHazardModel.INF_TIME) continue
            val arr = earliestArriveMs[s]
            if (arr < standArriveMs[c]) {
                val isNew = standDist[c] < 0
                standDist[c] = if (c == startCell) 0 else 1
                standArriveMs[c] = arr
                standFirstDir[c] = stateFirstDir[s]
                standFirstWaypoint[c] = stateFirstWaypoint[s]
                if (isNew) standQueue[tail++] = c
            }
        }

        while (head < tail) {
            val cur = standQueue[head++]
            val d = standDist[cur]
            if (d >= maxDist) continue
            val curArr = standArriveMs[cur]
            val curFirstDir = standFirstDir[cur]
            val curFirstWp = standFirstWaypoint[cur]
            val r = cur / cols
            val c = cur % cols
            val isAlignedOrigin = cur == startCell && curFirstDir < 0

            for (step in 0 until 4) {
                val dir = dirOrder[step]
                if (isAlignedOrigin && (startBlockedMask and (1 shl dir)) != 0) continue
                val nr = r + BotHazardModel.DIR_DR[dir]
                val nc = c + BotHazardModel.DIR_DC[dir]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (standDist[nCell] >= 0) continue
                if (avoidOverwrite != null && avoidOverwrite[nCell]) continue
                var depMs = curArr
                if (!hazard.isPassableAt(nCell, curArr, canPassBox, avoidObstacles)) {
                    // 非起点步遇到碎裂中/预计会被摧毁的箱子时，允许等待其变为可通行后再推进；
                    // 起点步保持严格立即可通行，避免把脚下第一步误算为可滞留等待的安全转移
                    val t = hazard.terrain[nCell]
                    if (!isAlignedOrigin &&
                        (t == BotHazardModel.TERRAIN_BREAKING_BOX || t == BotHazardModel.TERRAIN_BOX) &&
                        !canPassBox &&
                        (!avoidObstacles || !hazard.hasObstacle[nCell]) &&
                        hazard.bombAtCell[nCell] < 0 &&
                        hazard.boxWalkableMs[nCell] < BotHazardModel.INF_TIME
                    ) {
                        depMs = max(curArr, hazard.boxWalkableMs[nCell])
                    } else {
                        continue
                    }
                }
                if (hazard.isCellUnsafeEver(nCell)) continue

                standDist[nCell] = d + 1
                standArriveMs[nCell] = depMs + stepMs
                standFirstDir[nCell] = if (curFirstDir < 0) dir else curFirstDir
                standFirstWaypoint[nCell] = if (curFirstDir < 0) nCell else curFirstWp
                standQueue[tail++] = nCell
            }
        }

        standCount = tail
        return tail
    }

    companion object {
        private const val INF_DIST = 1_000
        private const val WAIT_DIR_SENTINEL = -2
        private const val NEAR_ITEM_MIN_VALUE = 1_200
        private const val NEAR_ITEM_MAX_STEPS = 5
        private const val NEAR_ITEM_VALUE_CAP = 4_500

        private val DEFAULT_DIR_ORDER = intArrayOf(0, 1, 2, 3)
        private val TEAM_DIR_PERMUTATIONS = arrayOf(
            intArrayOf(0, 2, 1, 3), // H-first (LEFT, RIGHT), then V (UP, DOWN)
            intArrayOf(3, 1, 2, 0), // V-first (DOWN, UP), then H (RIGHT, LEFT)
            intArrayOf(2, 0, 1, 3), // H-first (RIGHT, LEFT), then V (UP, DOWN)
            intArrayOf(1, 3, 0, 2), // V-first (UP, DOWN), then H (LEFT, RIGHT)
        )

        private fun resolveDirOrder(dirOrderSalt: Int): IntArray =
            if (dirOrderSalt < 0) DEFAULT_DIR_ORDER else TEAM_DIR_PERMUTATIONS[dirOrderSalt and 3]

        /** 33ms 标准帧下的单步像素上界（宽度恒小于安全轨道带，从数学上杜绝离散步长跨过格心导致的来回震荡）。 */
        fun maxStepPxForSpeed(speedLevel: Int): Int =
            ((speedLevel.coerceIn(1, 12) * 33 + 29) / 30).coerceAtLeast(2)

        /**
         * 判断 `posX` 是否已落入第 `col` 列轨道带 `[centerX - halfTol, centerX + halfTol]`（带宽 `2*halfTol + 1 > stepTol`）。
         */
        fun isOnColRail(posX: Int, centerX: Int, stepTol: Int): Boolean {
            val halfTol = (stepTol + 1) / 2
            return posX in (centerX - halfTol)..(centerX + halfTol)
        }

        /**
         * 判断 `posY` 是否已落入第 `row` 行零下探安全轨道带 `[centerY - stepTol, centerY + 1]`：
         * - 带宽 `stepTol + 2 > stepTol`，任意档移速 100% 单调落入不震荡；
         * - 下界严格锁死 `<= 40r + 40`（`centerY + 1`），保证 `32×15` 脚底框对下方 `r+1` 行与上方 `r-1` 行均为 **`0 px` 零探出**！
         */
        fun isOnRowRail(posY: Int, centerY: Int, stepTol: Int): Boolean =
            posY in (centerY - stepTol)..(centerY + 1)
    }
}
