package bnbemu.server.bot.planner

import bnbemu.data.BattleItemCategory
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.model.BotHazardModel
import bnbemu.server.bot.nav.BotSippNavigator
import kotlin.math.abs
import kotlin.math.max

/**
 * 基于 1ms [BotHazardModel] 与 [BotSippNavigator] 安全站位表构建的零堆分配推箱规划器。
 *
 * 输出结构化的 `(standCell, pushDirIdx, firstDir, firstWaypointCell)` 供 30Hz [bnbemu.server.bot.control.RailMotionController]
 * 自动完成格心精确归位并持续顶箱触发推动。
 */
internal class TacticalBoxPushPlanner {

    private var bufCells = 0
    private var baseReachable = BooleanArray(0)
    private var bfsQueue = IntArray(0)
    private var bfsDist = IntArray(0)
    private var simVisited = BooleanArray(0)
    private var simDist = IntArray(0)
    private var simQueue = IntArray(0)
    private var simWalkCost = IntArray(0)
    private var simWalkVisited = BooleanArray(0)

    private val candStand = IntArray(TOP_PUSH_CANDIDATES)
    private val candDir = IntArray(TOP_PUSH_CANDIDATES)
    private val candBox = IntArray(TOP_PUSH_CANDIDATES)
    private val candDst = IntArray(TOP_PUSH_CANDIDATES)
    private val candPrio = IntArray(TOP_PUSH_CANDIDATES)
    private val candCrushesItem = BooleanArray(TOP_PUSH_CANDIDATES)

    private var lastPushFromCell: Int = -1
    private var lastPushDstCell: Int = -1
    private var lastPushAtMs: Long = Long.MIN_VALUE / 4

    var outFirstDir: Int = -1
        private set
    var outFirstWaypointCell: Int = -1
        private set
    var outStandCell: Int = -1
        private set
    var outPushDirIdx: Int = -1
        private set
    var outScore: Int = Int.MIN_VALUE
        private set
    var outIsMustBreakout: Boolean = false
        private set
    var outIsImmediatePush: Boolean = false
        private set

    fun reset() {
        lastPushFromCell = -1
        lastPushDstCell = -1
        lastPushAtMs = Long.MIN_VALUE / 4
        clearOutput()
    }

    private fun clearOutput() {
        outFirstDir = -1
        outFirstWaypointCell = -1
        outStandCell = -1
        outPushDirIdx = -1
        outScore = Int.MIN_VALUE
        outIsMustBreakout = false
        outIsImmediatePush = false
    }

    private fun ensureBuffers(cellCount: Int) {
        if (bufCells >= cellCount) return
        bufCells = cellCount
        baseReachable = BooleanArray(cellCount)
        bfsQueue = IntArray(cellCount)
        bfsDist = IntArray(cellCount)
        simVisited = BooleanArray(cellCount)
        simDist = IntArray(cellCount)
        simQueue = IntArray(cellCount)
        simWalkCost = IntArray(cellCount)
        simWalkVisited = BooleanArray(cellCount)
    }

    fun isActivePushInProgress(obs: BattleObservationView, selfRow: Int, selfCol: Int, dirIdx: Int): Boolean {
        if (dirIdx !in 0..3 || obs.selfCanPassBox) return false
        val boxR = selfRow + BotHazardModel.DIR_DR[dirIdx]
        val boxC = selfCol + BotHazardModel.DIR_DC[dirIdx]
        if (!obs.inBounds(boxR, boxC) || !obs.isMovableBox(boxR, boxC)) return false
        val dirEnum = BotHazardModel.DIR_ENUMS[dirIdx]
        if (obs.selfCanPushMovableBox(boxR, boxC, dirEnum)) return true
        return obs.boxSlideRemainingMsAt(boxR, boxC) > 0 && canTargetAcceptSlidingBox(obs, boxR, boxC, dirEnum)
    }

    /** 绝境推箱逃生：同时校验归心+蓄力+入箱位全过程 `32×15` 受火安全。 */
    fun planEmergencyPushDir(
        obs: BattleObservationView,
        hazard: BotHazardModel,
        simHazard: BotHazardModel,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        speedLevel: Int,
        stepMs: Int,
        invulnEndMs: Int,
        blockMask: Int,
    ): Int {
        if (obs.selfCanPassBox || hazard.movableBoxCount == 0) return -1
        val rows = hazard.rows
        val cols = hazard.cols
        if (selfCell !in 0 until hazard.cellCount) return -1
        val selfR = selfCell / cols
        val selfC = selfCell % cols
        val centerX = BotHazardModel.cellCenterX(selfC)
        val centerY = BotHazardModel.cellCenterY(selfR)
        val alignPx = abs(selfPosX - centerX) + abs(selfPosY - centerY)
        val alignMs = BotHazardModel.pxToDurationMs(alignPx, speedLevel, roundUp = true)
        val pushHoldMs = obs.boxPushHoldMs.toInt().coerceAtLeast(0)

        var bestDir = -1
        var bestScore = Int.MIN_VALUE

        for (d in 0 until 4) {
            if ((blockMask and (1 shl d)) != 0) continue
            val dr = BotHazardModel.DIR_DR[d]
            val dc = BotHazardModel.DIR_DC[d]
            val boxR = selfR + dr
            val boxC = selfC + dc
            if (boxR !in 0 until rows || boxC !in 0 until cols) continue
            val boxCell = boxR * cols + boxC
            if (!hazard.isMovableBox[boxCell]) continue
            val dirEnum = BotHazardModel.DIR_ENUMS[d]
            if (!obs.selfCanPushMovableBox(boxR, boxC, dirEnum)) continue
            val dstR = boxR + dr
            val dstC = boxC + dc
            if (dstR !in 0 until rows || dstC !in 0 until cols) continue
            val dstCell = dstR * cols + dstC

            val pushDoneMs = alignMs + pushHoldMs
            val exitSelfMs = pushDoneMs + BotHazardModel.railExitHurtboxMs(d, stepMs)
            val enterMs = pushDoneMs + stepMs
            // 归心与蓄力及脱离当前格前，当前位姿与格心均不得受火
            if (invulnEndMs <= alignMs && hazard.isHitboxUnsafeMsRange(selfPosX, selfPosY, max(0, invulnEndMs), alignMs)) {
                continue
            }
            if (invulnEndMs <= exitSelfMs && hazard.isCellUnsafeMsRange(selfCell, max(alignMs, invulnEndMs), exitSelfMs)) {
                continue
            }

            if (!simHazard.build(obs, pushFromCell = boxCell, pushToCell = dstCell)) continue

            val checkFrom = max(pushDoneMs, invulnEndMs)
            val endHorizon = max(enterMs, simHazard.latestEventMs)
            if (simHazard.isCellSafeMsRange(boxCell, checkFrom, endHorizon)) {
                val score = 10_000 - enterMs
                if (score > bestScore) {
                    bestScore = score
                    bestDir = d
                }
                continue
            }
            if (simHazard.isCellSafeMsRange(boxCell, checkFrom, enterMs)) {
                val step2End = max(enterMs + stepMs, simHazard.latestEventMs)
                for (d2 in 0 until 4) {
                    val nr = boxR + BotHazardModel.DIR_DR[d2]
                    val nc = boxC + BotHazardModel.DIR_DC[d2]
                    if (nr !in 0 until rows || nc !in 0 until cols) continue
                    val nCell = nr * cols + nc
                    if (nCell == selfCell) continue
                    if (!simHazard.isPassableAt(nCell, enterMs, canPassBox = false, avoidObstacles = false)) continue
                    if (simHazard.isCellSafeMsRange(nCell, max(enterMs, invulnEndMs), step2End)) {
                        val score = 6_000 - enterMs
                        if (score > bestScore) {
                            bestScore = score
                            bestDir = d
                        }
                        break
                    }
                }
            }
        }

        if (bestDir in 0..3) {
            if (BotHazardModel.DIR_DC[bestDir] != 0 && selfPosY != centerY) {
                return if (selfPosY < centerY) 3 else 1
            } else if (BotHazardModel.DIR_DR[bestDir] != 0 && selfPosX != centerX) {
                return if (selfPosX < centerX) 2 else 0
            }
        }
        return bestDir
    }

    fun planPushBox(
        obs: BattleObservationView,
        hazard: BotHazardModel,
        simHazard: BotHazardModel,
        navigator: BotSippNavigator,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        stepMs: Int,
        invulnEndMs: Int,
        blockMask: Int,
        hasOpenPathToEnemy: Boolean,
        enemyCells: IntArray,
        enemyTrapped: BooleanArray,
        enemyCount: Int,
        allyCells: IntArray,
        allyPosX: IntArray,
        allyPosY: IntArray,
        allyTrapped: BooleanArray,
        allyCount: Int,
        walkCostBefore: Int,
        hasChosenMove: Boolean,
    ): Boolean {
        clearOutput()
        if (obs.selfCanPassBox || hazard.movableBoxCount == 0) return false
        val rows = hazard.rows
        val cols = hazard.cols
        val cellCount = hazard.cellCount
        if (selfCell !in 0 until cellCount) return false
        ensureBuffers(cellCount)

        val power = obs.selfBombPower
        val fuseMs = (obs.bombFuseMs.toInt() - 150).coerceAtLeast(350)
        val maxEscapeSteps = ((fuseMs - 250) / stepMs.coerceAtLeast(100)).coerceIn(2, 10)

        // 1) 全连通域扫描（判断是否处于锁闭困局）
        baseReachable.fill(false, 0, cellCount)
        bfsDist.fill(-1, 0, cellCount)
        baseReachable[selfCell] = true
        bfsDist[selfCell] = 0
        var head = 0
        var tail = 0
        bfsQueue[tail++] = selfCell

        var reachBefore = 0
        var hasBombSiteBefore = false
        var hasIncomingBoxBreak = false
        while (head < tail) {
            val cur = bfsQueue[head++]
            reachBefore++
            val d = bfsDist[cur]
            if (!hasBombSiteBefore && hazard.bombAtCell[cur] < 0 && !hazard.isCellUnsafeEver(cur)) {
                if (hazard.countNewBoxesHitAt(cur, power) > 0 &&
                    hazard.hasLocalEscapeForBomb(cur, power, maxEscapeSteps, canPassBox = false, avoidObstacles = false)
                ) {
                    hasBombSiteBefore = true
                }
            }
            val r = cur / cols
            val c = cur % cols
            for (dir in 0 until 4) {
                if (d == 0 && (blockMask and (1 shl dir)) != 0) continue
                val nr = r + BotHazardModel.DIR_DR[dir]
                val nc = c + BotHazardModel.DIR_DC[dir]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (baseReachable[nCell]) continue
                if (!hazard.isPassableAt(nCell, 0, canPassBox = false, avoidObstacles = false)) {
                    if (hazard.terrain[nCell] == BotHazardModel.TERRAIN_BOX &&
                        hazard.boxDestroyMs[nCell] < BotHazardModel.INF_TIME
                    ) {
                        hasIncomingBoxBreak = true
                    }
                    continue
                }
                baseReachable[nCell] = true
                bfsDist[nCell] = d + 1
                bfsQueue[tail++] = nCell
            }
        }

        var hasUnreachableTrappedAlly = false
        for (a in 0 until allyCount) {
            if (allyTrapped[a] && !baseReachable[allyCells[a]]) {
                hasUnreachableTrappedAlly = true
                break
            }
        }
        var hasUnreachableTrappedEnemy = false
        for (e in 0 until enemyCount) {
            if (enemyTrapped[e] && !baseReachable[enemyCells[e]]) {
                hasUnreachableTrappedEnemy = true
                break
            }
        }

        val isBoxedIn = !hasOpenPathToEnemy && !hasBombSiteBefore && obs.selfActiveBombs == 0 && !hasIncomingBoxBreak
        val canFallbackBreakout = !hasChosenMove && !hasOpenPathToEnemy && obs.selfActiveBombs == 0 && !hasIncomingBoxBreak
        if (!isBoxedIn && !hasUnreachableTrappedAlly && !hasUnreachableTrappedEnemy && !canFallbackBreakout) {
            return false
        }

        val maxStandDist = when {
            isBoxedIn -> MAX_PUSH_STAND_DIST
            canFallbackBreakout -> 4
            hasUnreachableTrappedAlly -> 3
            else -> 2
        }

        // 2) 使用 BotSippNavigator 计算经 32×15 运动学桥接验证的全程安全站位表
        val standCnt = navigator.computeSafeStandReachability(
            hazard = hazard,
            startCell = selfCell,
            startPosX = selfPosX,
            startPosY = selfPosY,
            startRemSubPx = selfRemSubPx,
            speedLevel = speedLevel,
            maxDist = maxStandDist,
            canPassBox = false,
            avoidObstacles = false,
            invulnEndMs = invulnEndMs,
            startBlockedMask = blockMask,
        )
        if (standCnt == 0) return false

        var candCount = 0
        for (qIdx in 0 until standCnt) {
            val standCell = navigator.standQueue[qIdx]
            val dist = navigator.standDist[standCell]
            if (dist !in 0..maxStandDist || hazard.isCellUnsafeEver(standCell)) continue
            val standR = standCell / cols
            val standC = standCell % cols

            for (dir in 0 until 4) {
                if (dist == 0 && (blockMask and (1 shl dir)) != 0) continue
                val dr = BotHazardModel.DIR_DR[dir]
                val dc = BotHazardModel.DIR_DC[dir]
                val boxR = standR + dr
                val boxC = standC + dc
                if (boxR !in 0 until rows || boxC !in 0 until cols) continue
                val boxCell = boxR * cols + boxC
                if (!hazard.isMovableBox[boxCell]) continue

                val dirEnum = BotHazardModel.DIR_ENUMS[dir]
                val canPushNow = obs.selfCanPushMovableBox(boxR, boxC, dirEnum)
                val canPushAfterSlide = !canPushNow &&
                    obs.boxSlideRemainingMsAt(boxR, boxC) > 0 &&
                    canTargetAcceptSlidingBox(obs, boxR, boxC, dirEnum)
                if (!canPushNow && !canPushAfterSlide) continue

                val dstR = boxR + dr
                val dstC = boxC + dc
                if (dstR !in 0 until rows || dstC !in 0 until cols) continue
                val dstCell = dstR * cols + dstC

                if (!isBoxedIn && isRecentReversePush(boxCell, dstCell, obs.nowMs)) continue
                val crushesGood = isGoodGroundItemAt(obs, dstR, dstC)
                if (crushesGood && !isBoxedIn) continue

                var sideOpen = 0
                for (sd in 0 until 4) {
                    val sr = boxR + BotHazardModel.DIR_DR[sd]
                    val sc = boxC + BotHazardModel.DIR_DC[sd]
                    if (sr !in 0 until rows || sc !in 0 until cols) continue
                    val sCell = sr * cols + sc
                    if (sCell == standCell || sCell == dstCell) continue
                    if (hazard.terrain[sCell] == BotHazardModel.TERRAIN_EMPTY) sideOpen++
                }
                var prio = sideOpen * 260 - dist * 95
                if (!baseReachable[dstCell]) prio += 320
                if (canPushAfterSlide) prio -= 120
                if (crushesGood) prio -= 800

                if (candCount < TOP_PUSH_CANDIDATES) {
                    var pos = candCount
                    while (pos > 0 && prio > candPrio[pos - 1]) {
                        candPrio[pos] = candPrio[pos - 1]
                        candStand[pos] = candStand[pos - 1]
                        candDir[pos] = candDir[pos - 1]
                        candBox[pos] = candBox[pos - 1]
                        candDst[pos] = candDst[pos - 1]
                        candCrushesItem[pos] = candCrushesItem[pos - 1]
                        pos--
                    }
                    candPrio[pos] = prio
                    candStand[pos] = standCell
                    candDir[pos] = dir
                    candBox[pos] = boxCell
                    candDst[pos] = dstCell
                    candCrushesItem[pos] = crushesGood
                    candCount++
                } else if (prio > candPrio[TOP_PUSH_CANDIDATES - 1]) {
                    var pos = TOP_PUSH_CANDIDATES - 1
                    while (pos > 0 && prio > candPrio[pos - 1]) {
                        candPrio[pos] = candPrio[pos - 1]
                        candStand[pos] = candStand[pos - 1]
                        candDir[pos] = candDir[pos - 1]
                        candBox[pos] = candBox[pos - 1]
                        candDst[pos] = candDst[pos - 1]
                        candCrushesItem[pos] = candCrushesItem[pos - 1]
                        pos--
                    }
                    candPrio[pos] = prio
                    candStand[pos] = standCell
                    candDir[pos] = dir
                    candBox[pos] = boxCell
                    candDst[pos] = dstCell
                    candCrushesItem[pos] = crushesGood
                }
            }
        }
        if (candCount == 0) return false

        var bestScore = Int.MIN_VALUE
        var bestFirstDir = -1
        var bestFirstWp = -1
        var bestStandCell = -1
        var bestPushDir = -1
        var bestBoxCell = -1
        var bestDstCell = -1

        val pushHoldMs = obs.boxPushHoldMs.toInt().coerceAtLeast(0)
        for (i in 0 until candCount) {
            val standCell = candStand[i]
            val pushDir = candDir[i]
            val boxCell = candBox[i]
            val dstCell = candDst[i]
            val dist = navigator.standDist[standCell]
            val arriveMs = navigator.standArriveMs[standCell]
            val pushDoneMs = arriveMs + pushHoldMs

            if (!simHazard.build(obs, pushFromCell = boxCell, pushToCell = dstCell)) continue
            if (simHazard.isCellUnsafeMsRange(standCell, arriveMs, pushDoneMs)) continue
            if (simHazard.isCellUnsafeEver(standCell)) continue
            if (!isBoxedIn && simHazard.isCellUnsafeEver(boxCell)) continue

            // 保护队友（含 32×15 脚底框暴露检查）
            var hurtsAlly = false
            for (a in 0 until allyCount) {
                val aCell = allyCells[a]
                val ax = allyPosX[a]
                val ay = allyPosY[a]
                val exposedNow = if (ax > 0 || ay > 0) {
                    !hazard.isHitboxUnsafeEver(ax, ay) && simHazard.isHitboxUnsafeEver(ax, ay)
                } else {
                    !hazard.isCellUnsafeEver(aCell) && simHazard.isCellUnsafeEver(aCell)
                }
                if (exposedNow) {
                    if (allyTrapped[a] || simHazard.countEscapeDirsAtMs(aCell, 0, stepMs, false, false) == 0) {
                        hurtsAlly = true
                        break
                    }
                }
                if (!allyTrapped[a] &&
                    hazard.countEscapeDirsAtMs(aCell, 0, stepMs, false, false) > 0 &&
                    simHazard.countEscapeDirsAtMs(aCell, 0, stepMs, false, false) == 0
                ) {
                    hurtsAlly = true
                    break
                }
            }
            if (hurtsAlly) continue

            simVisited.fill(false, 0, cellCount)
            simDist.fill(-1, 0, cellCount)
            simVisited[standCell] = true
            simDist[standCell] = 0
            var sHead = 0
            var sTail = 0
            simQueue[sTail++] = standCell

            var reachAfter = 0
            var hasBombSiteAfter = false
            while (sHead < sTail) {
                val cur = simQueue[sHead++]
                reachAfter++
                val sd = simDist[cur]
                if (!hasBombSiteAfter && sd <= MAX_PUSH_STAND_DIST && simHazard.bombAtCell[cur] < 0 && !simHazard.isCellUnsafeEver(cur)) {
                    if (simHazard.countNewBoxesHitAt(cur, power) > 0 &&
                        simHazard.hasLocalEscapeForBomb(cur, power, maxEscapeSteps, canPassBox = false, avoidObstacles = false)
                    ) {
                        hasBombSiteAfter = true
                    }
                }
                val r = cur / cols
                val c = cur % cols
                for (d in 0 until 4) {
                    val nr = r + BotHazardModel.DIR_DR[d]
                    val nc = c + BotHazardModel.DIR_DC[d]
                    if (nr !in 0 until rows || nc !in 0 until cols) continue
                    val nCell = nr * cols + nc
                    if (simVisited[nCell]) continue
                    if (!simHazard.isPassableAt(nCell, pushDoneMs, canPassBox = false, avoidObstacles = false)) continue
                    simVisited[nCell] = true
                    simDist[nCell] = sd + 1
                    simQueue[sTail++] = nCell
                }
            }

            var reachesEnemyAfter = false
            var openedTrappedEnemy = false
            for (e in 0 until enemyCount) {
                val eCell = enemyCells[e]
                if (simVisited[eCell]) {
                    reachesEnemyAfter = true
                    if (enemyTrapped[e] && !baseReachable[eCell]) openedTrappedEnemy = true
                }
            }
            var openedTrappedAlly = false
            for (a in 0 until allyCount) {
                if (allyTrapped[a] && !baseReachable[allyCells[a]] && simVisited[allyCells[a]]) {
                    openedTrappedAlly = true
                    break
                }
            }

            val reachGain = reachAfter - reachBefore
            val unlockedBombSite = !hasBombSiteBefore && hasBombSiteAfter
            val openedEnemyPath = !hasOpenPathToEnemy && reachesEnemyAfter

            var walkSaved = 0
            if (isBoxedIn && enemyCount > 0 && walkCostBefore < INF_WALK_COST) {
                val afterCost = computeWalkCostAt(simHazard, cols, cellCount, enemyCells, enemyCount, selfCell)
                walkSaved = (walkCostBefore - afterCost).coerceAtLeast(0)
            }

            var score = Int.MIN_VALUE
            when {
                isBoxedIn && (unlockedBombSite || reachGain > 0 || openedEnemyPath || openedTrappedAlly || openedTrappedEnemy) -> {
                    score = 3_000 +
                        (if (unlockedBombSite) 2_000 else 0) +
                        (if (openedEnemyPath) 1_500 else 0) +
                        (if (openedTrappedAlly) 1_200 else 0) +
                        (if (openedTrappedEnemy) 1_000 else 0) +
                        reachGain * 260 +
                        walkSaved * 140 -
                        dist * 120
                }
                openedTrappedAlly -> {
                    score = 2_400 + reachGain * 140 - dist * 140
                }
                openedTrappedEnemy && dist <= 2 -> {
                    score = 2_100 + reachGain * 100 - dist * 140
                }
                canFallbackBreakout && (unlockedBombSite || reachGain > 0 || openedEnemyPath) -> {
                    score = 1_500 +
                        (if (unlockedBombSite) 1_000 else 0) +
                        (if (openedEnemyPath) 800 else 0) +
                        reachGain * 160 -
                        dist * 140
                }
            }
            if (score == Int.MIN_VALUE) continue
            if (candCrushesItem[i]) score -= 1_500

            val firstDir = if (standCell == selfCell) {
                val navDir = navigator.standFirstDir[standCell]
                if (navDir in 0..3) navDir else pushDir
            } else {
                navigator.standFirstDir[standCell]
            }
            if (firstDir !in 0..3) continue

            if (score > bestScore) {
                bestScore = score
                bestFirstDir = firstDir
                bestFirstWp = navigator.standFirstWaypoint[standCell]
                bestStandCell = standCell
                bestPushDir = pushDir
                bestBoxCell = boxCell
                bestDstCell = dstCell
            }
        }

        if (bestFirstDir !in 0..3) return false

        val selfR = selfCell / cols
        val selfC = selfCell % cols
        val cx = BotHazardModel.cellCenterX(selfC)
        val cy = BotHazardModel.cellCenterY(selfR)
        var finalDir = bestFirstDir
        if (bestStandCell == selfCell) {
            if (BotHazardModel.DIR_DC[bestPushDir] != 0 && selfPosY != cy) {
                finalDir = if (selfPosY < cy) 3 else 1
            } else if (BotHazardModel.DIR_DR[bestPushDir] != 0 && selfPosX != cx) {
                finalDir = if (selfPosX < cx) 2 else 0
            }
        }

        outFirstDir = finalDir
        outFirstWaypointCell = bestFirstWp
        outStandCell = bestStandCell
        outPushDirIdx = bestPushDir
        outScore = bestScore
        outIsMustBreakout = isBoxedIn
        outIsImmediatePush = bestStandCell == selfCell && selfPosX == cx && selfPosY == cy
        if (outIsImmediatePush) {
            lastPushFromCell = bestBoxCell
            lastPushDstCell = bestDstCell
            lastPushAtMs = obs.nowMs
        }
        return true
    }

    private fun isRecentReversePush(boxCell: Int, dstCell: Int, nowMs: Long): Boolean {
        if (lastPushFromCell < 0 || lastPushDstCell < 0) return false
        if (nowMs - lastPushAtMs > ANTI_UNDO_MS) return false
        return boxCell == lastPushDstCell && dstCell == lastPushFromCell
    }

    private fun isGoodGroundItemAt(obs: BattleObservationView, row: Int, col: Int): Boolean {
        if (obs.selfCannotEatItem || !obs.hasItemAt(row, col)) return false
        val cat = obs.itemCategoryAt(row, col) ?: return false
        return cat != BattleItemCategory.OTHER && cat != BattleItemCategory.LUCCI
    }

    private fun canTargetAcceptSlidingBox(
        obs: BattleObservationView,
        boxRow: Int,
        boxCol: Int,
        dir: BotMoveDirection,
    ): Boolean {
        val toRow = boxRow + dir.dy
        val toCol = boxCol + dir.dx
        if (!obs.inBounds(toRow, toCol) || !obs.tileKindAt(toRow, toCol).walkable) return false
        if (obs.hasBombAt(toRow, toCol) || obs.hasObstacleAt(toRow, toCol)) return false
        val itemType = obs.itemTypeAt(toRow, toCol)
        if (itemType == 138 || itemType == 139) return false
        for (s in 0 until MAX_SESSION_SLOTS) {
            if (!obs.slotHasSeat(s) || !obs.slotIsAlive(s)) continue
            if (obs.slotGridRow(s) == toRow && obs.slotGridCol(s) == toCol) return false
        }
        return true
    }

    private fun computeWalkCostAt(
        g: BotHazardModel,
        cols: Int,
        cellCount: Int,
        enemyCells: IntArray,
        enemyCount: Int,
        targetCell: Int,
    ): Int {
        simWalkCost.fill(INF_WALK_COST, 0, cellCount)
        simWalkVisited.fill(false, 0, cellCount)
        for (i in 0 until enemyCount) {
            simWalkCost[enemyCells[i]] = 0
        }
        val rows = g.rows
        for (iter in 0 until cellCount) {
            var u = -1
            var best = INF_WALK_COST
            for (c in 0 until cellCount) {
                if (!simWalkVisited[c] && simWalkCost[c] < best) {
                    best = simWalkCost[c]
                    u = c
                }
            }
            if (u < 0) break
            if (u == targetCell) return best
            simWalkVisited[u] = true
            val stepCost = if (g.terrain[u] == BotHazardModel.TERRAIN_BOX &&
                g.boxDestroyMs[u] == BotHazardModel.INF_TIME
            ) {
                4
            } else {
                1
            }
            val r = u / cols
            val c = u % cols
            val cand = best + stepCost
            for (d in 0 until 4) {
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val v = nr * cols + nc
                if (!BotHazardModel.blocksMove(g.terrain[v]) && cand < simWalkCost[v]) {
                    simWalkCost[v] = cand
                }
            }
        }
        return simWalkCost[targetCell]
    }

    companion object {
        private const val MAX_PUSH_STAND_DIST = 6
        private const val TOP_PUSH_CANDIDATES = 6
        private const val ANTI_UNDO_MS = 3_000L
        private const val INF_WALK_COST = 1_000
    }
}
