package bnbemu.server.bot.control

import bnbemu.server.bot.model.BotHazardModel
import bnbemu.server.bot.nav.BotSippNavigator
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimKinematicCursor
import kotlin.math.abs
import kotlin.math.max

/**
 * Phase 3 近场滚动时域运动学树搜索控制器（Event-Driven Receding-Horizon Kinematic MPC，零堆分配）。
 *
 * 仅在**高微操敏感区**自动激活（常规格心远距离赶路直接走 O(1) [RailMotionController]）：
 * 1. **亚格偏移 + 邻域水泡/火焰逼近**：角色尚未对齐格心轨道且周围 `3×3` 格存在活跃火焰或水柱威胁；
 * 2. **近身受困目标救援 / 补刀（`<= 72px` 曼哈顿距离）**：通过深度 3 事件驱动宏步树（每宏步推进 `1..3` 帧 `30..90ms`，
 *    在对齐格心、进入 `32px` 碰触半径、碰撞或受火边界前切分），自然涌现出“站在安全邻格边缘隔火线探手 `4px` 救出火海队友”
 *    及“避开转角墙卡位最快补刀”的像素级最优轨迹，同时在叶子节点强制校验碰触后的全身而退（存活安全窗衔接）。
 */
internal class NearFieldMpcController {

    // 定长扁平树节点池（上限 96 节点，纯原语数组零 GC）
    private val nodeX = IntArray(MAX_NODES)
    private val nodeY = IntArray(MAX_NODES)
    private val nodeRem = LongArray(MAX_NODES)
    private val nodeMs = IntArray(MAX_NODES)
    private val nodeDepth = IntArray(MAX_NODES)
    private val nodeFirstDir = IntArray(MAX_NODES)
    private val nodeLastDir = IntArray(MAX_NODES)
    private val nodeHitEvent = IntArray(MAX_NODES) // 0=无, 1=补刀敌, 2=救队友

    private val simCursor = SimKinematicCursor()

    fun shouldEngage(
        plan: MacroPlan,
        hazard: BotHazardModel,
        selfRow: Int,
        selfCol: Int,
        selfPosX: Int,
        selfPosY: Int,
        speedLevel: Int,
        allyPosX: IntArray,
        allyPosY: IntArray,
        allyTrapped: BooleanArray,
        allyCount: Int,
        enemyPosX: IntArray,
        enemyPosY: IntArray,
        enemyTrapped: BooleanArray,
        enemyCount: Int,
    ): Boolean {
        if (plan.mode == MacroPlan.Mode.PUSH_BOX) return false
        if (plan.mode == MacroPlan.Mode.SELF_BLAST && plan.allowHitOnStandCell) return false

        // 1) 近距存在受困队友或受困敌人（<= 72px，覆盖同格及相邻格边缘跨界碰触）
        for (i in 0 until allyCount) {
            if (!allyTrapped[i] || (allyPosX[i] == 0 && allyPosY[i] == 0)) continue
            if (abs(allyPosX[i] - selfPosX) + abs(allyPosY[i] - selfPosY) <= NEAR_TOUCH_ENGAGE_PX) return true
        }
        for (i in 0 until enemyCount) {
            if (!enemyTrapped[i] || (enemyPosX[i] == 0 && enemyPosY[i] == 0)) continue
            if (abs(enemyPosX[i] - selfPosX) + abs(enemyPosY[i] - selfPosY) <= NEAR_TOUCH_ENGAGE_PX) return true
        }

        // 2) 处于非安全轨道带的亚格偏移位（尤其是假安全带）且 3×3 邻域内存在活跃火焰或待爆水柱威胁
        val stepTol = BotSippNavigator.maxStepPxForSpeed(speedLevel)
        val onSafeRail = BotSippNavigator.isOnColRail(selfPosX, BotHazardModel.cellCenterX(selfCol), stepTol) &&
            BotSippNavigator.isOnRowRail(selfPosY, BotHazardModel.cellCenterY(selfRow), stepTol)
        if (!onSafeRail) {
            for (dr in -1..1) {
                val r = selfRow + dr
                if (r !in 0 until hazard.rows) continue
                val base = r * hazard.cols
                for (dc in -1..1) {
                    val c = selfCol + dc
                    if (c !in 0 until hazard.cols) continue
                    val idx = base + c
                    if (hazard.cellFlameRemMs[idx] > 0 ||
                        (hazard.cellBombMask[idx] != 0L && hazard.firstCellUnsafeMs(idx, 0, IMMINENT_ENGAGE_MS) <= IMMINENT_ENGAGE_MS)
                    ) {
                        return true
                    }
                }
            }
        }
        return false
    }

    /**
     * 运行深度 3 的近场精确运动学树搜索；若找到严格安全且优于/兼容远场目标的微操首步，返回 `-1..3`（`-1` 为原地等待），
     * 若所有叶子均无法衔接安全逃生窗则返回 [NO_OVERRIDE] 交由下游 [KinematicSafetyShield] 接管。
     */
    fun solveNearFieldDir(
        plan: MacroPlan,
        hazard: BotHazardModel,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        cellStaticScore: IntArray?,
        allyPosX: IntArray,
        allyPosY: IntArray,
        allyTrapped: BooleanArray,
        allyTrappedRemMs: LongArray,
        allyCount: Int,
        enemyPosX: IntArray,
        enemyPosY: IntArray,
        enemyTrapped: BooleanArray,
        enemyTrappedRemMs: LongArray,
        enemyCount: Int,
        fallbackRailDir: Int,
    ): Int {
        // 若起点此刻已踩在活跃火中，直接交由 SafetyShield 走最短面积逃离
        if (invulnEndMs <= 0 && hazard.isHitboxUnsafeAtMs(selfPosX, selfPosY, 0)) {
            return NO_OVERRIDE
        }

        val cols = hazard.cols
        val rows = hazard.rows
        val goalMinX: Int
        val goalMaxX: Int
        val goalMinY: Int
        val goalMaxY: Int
        if (plan.mode == MacroPlan.Mode.TOUCH_RECT) {
            goalMinX = plan.rectMinX
            goalMaxX = plan.rectMaxX
            goalMinY = plan.rectMinY
            goalMaxY = plan.rectMaxY
        } else {
            val goalCell = when {
                plan.secondWaypointCell in 0 until hazard.cellCount -> plan.secondWaypointCell
                plan.firstWaypointCell in 0 until hazard.cellCount -> plan.firstWaypointCell
                plan.goalCell in 0 until hazard.cellCount -> plan.goalCell
                else -> SimConfig.pixelToGridRow(selfPosY, rows) * cols + SimConfig.pixelToGridCol(selfPosX, cols)
            }
            val gx = BotHazardModel.cellCenterX(goalCell % cols)
            val gy = BotHazardModel.cellCenterY(goalCell / cols)
            goalMinX = gx
            goalMaxX = gx
            goalMinY = gy
            goalMaxY = gy
        }

        nodeX[0] = selfPosX
        nodeY[0] = selfPosY
        nodeRem[0] = selfRemSubPx
        nodeMs[0] = 0
        nodeDepth[0] = 0
        nodeFirstDir[0] = -1
        nodeLastDir[0] = -2
        nodeHitEvent[0] = checkTouchEvent(
            selfPosX, selfPosY, 0,
            allyPosX, allyPosY, allyTrapped, allyTrappedRemMs, allyCount,
            enemyPosX, enemyPosY, enemyTrapped, enemyTrappedRemMs, enemyCount,
        )

        var head = 0
        var tail = 1
        var bestScore = Int.MIN_VALUE
        var bestDir = NO_OVERRIDE

        while (head < tail) {
            val cur = head++
            val cx = nodeX[cur]
            val cy = nodeY[cur]
            val cRem = nodeRem[cur]
            val cMs = nodeMs[cur]
            val depth = nodeDepth[cur]
            val fDir = nodeFirstDir[cur]
            val lDir = nodeLastDir[cur]
            val event = nodeHitEvent[cur]

            // 评估当前节点作为叶子的存活可行性与综合微操收益
            if (cur > 0 || event > 0) {
                val leafScore = evaluateLeaf(
                    hazard = hazard,
                    posX = cx,
                    posY = cy,
                    timeMs = cMs,
                    firstDir = fDir,
                    hitEvent = event,
                    speedLevel = speedLevel,
                    canPassBox = canPassBox,
                    invulnEndMs = invulnEndMs,
                    urgentPlan = plan.isUrgentOrDanger,
                    goalMinX = goalMinX,
                    goalMaxX = goalMaxX,
                    goalMinY = goalMinY,
                    goalMaxY = goalMaxY,
                    cellStaticScore = cellStaticScore,
                    fallbackRailDir = fallbackRailDir,
                )
                if (leafScore > bestScore) {
                    bestScore = leafScore
                    bestDir = fDir
                }
            }

            if (depth >= MAX_DEPTH || event > 0 || tail >= MAX_NODES - 5) continue

            // 展开动作：根节点包含原地驻留 (-1) 与四向 (0..3)；后续深度不重复 180° 原路折返以保持树紧凑
            val startAct = if (depth == 0) -1 else 0
            for (act in startAct..3) {
                if (act in 0..3 && lDir in 0..3 && act == BotHazardModel.oppositeDirIndex(lDir)) continue
                if (tail >= MAX_NODES) break

                if (act < 0) {
                    // 原地驻留 90ms (3 ticks)
                    val nextMs = cMs + 90
                    val checkFrom = max(cMs, invulnEndMs)
                    if (checkFrom <= nextMs && hazard.isHitboxUnsafeMsRange(cx, cy, checkFrom, nextMs)) {
                        continue
                    }
                    nodeX[tail] = cx
                    nodeY[tail] = cy
                    nodeRem[tail] = 0L
                    nodeMs[tail] = nextMs
                    nodeDepth[tail] = depth + 1
                    nodeFirstDir[tail] = if (depth == 0) -1 else fDir
                    nodeLastDir[tail] = -1
                    nodeHitEvent[tail] = checkTouchEvent(
                        cx, cy, nextMs,
                        allyPosX, allyPosY, allyTrapped, allyTrappedRemMs, allyCount,
                        enemyPosX, enemyPosY, enemyTrapped, enemyTrappedRemMs, enemyCount,
                    )
                    tail++
                    continue
                }

                // 沿方向 act 推进 1..3 帧事件驱动宏步
                simCursor.set(cx, cy, cRem)
                var curT = cMs
                var valid = false
                var hitEv = 0
                val dirEnum = BotHazardModel.DIR_ENUMS[act]

                for (step in 1..MACRO_TICKS) {
                    val pxBefore = simCursor.posX
                    val pyBefore = simCursor.posY
                    hazard.stepKinematics(simCursor, dirEnum, speedLevel, SimConfig.CLIENT_TICK_MS, curT, canPassBox)
                    if (!simCursor.moved || (simCursor.posX == pxBefore && simCursor.posY == pyBefore)) {
                        break
                    }
                    val nextT = curT + SimConfig.CLIENT_TICK_MS.toInt()
                    val checkFrom = max(curT, invulnEndMs)
                    if (checkFrom <= nextT &&
                        hazard.isHitboxUnsafeMsRange(simCursor.posX, simCursor.posY, checkFrom, nextT)
                    ) {
                        // 若第一步就撞火，整条宏步非法；若已安全推进过 >=1 帧，则在火线前 1 帧精确刹停收尾！
                        break
                    }
                    curT = nextT
                    valid = true
                    hitEv = checkTouchEvent(
                        simCursor.posX, simCursor.posY, curT,
                        allyPosX, allyPosY, allyTrapped, allyTrappedRemMs, allyCount,
                        enemyPosX, enemyPosY, enemyTrapped, enemyTrappedRemMs, enemyCount,
                    )
                    if (hitEv > 0 || BotHazardModel.isCellCenterAligned(simCursor.posX, simCursor.posY)) {
                        break
                    }
                }

                if (!valid) continue
                nodeX[tail] = simCursor.posX
                nodeY[tail] = simCursor.posY
                nodeRem[tail] = simCursor.moveRemainderSubPx
                nodeMs[tail] = curT
                nodeDepth[tail] = depth + 1
                nodeFirstDir[tail] = if (depth == 0) act else fDir
                nodeLastDir[tail] = act
                nodeHitEvent[tail] = hitEv
                tail++
            }
        }

        return bestDir
    }

    private fun evaluateLeaf(
        hazard: BotHazardModel,
        posX: Int,
        posY: Int,
        timeMs: Int,
        firstDir: Int,
        hitEvent: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        urgentPlan: Boolean,
        goalMinX: Int,
        goalMaxX: Int,
        goalMinY: Int,
        goalMaxY: Int,
        cellStaticScore: IntArray?,
        fallbackRailDir: Int,
    ): Int {
        val checkFrom = max(timeMs, invulnEndMs)
        val firstUnsafe = hazard.firstHitboxUnsafeMs(posX, posY, checkFrom, BotHazardModel.MAX_HORIZON_MS)

        // 叶子存活约束：要么当前像素点本身已永久安全，要么在起火前有充裕时间滑入就近永久安全格心
        if (firstUnsafe != BotHazardModel.INF_TIME) {
            if (!canReachPermanentSafeRailFromLeaf(hazard, posX, posY, timeMs, firstUnsafe, speedLevel, canPassBox, invulnEndMs)) {
                return Int.MIN_VALUE
            }
        }

        val r = SimConfig.pixelToGridRow(posY, hazard.rows)
        val c = SimConfig.pixelToGridCol(posX, hazard.cols)
        val cell = r * hazard.cols + c
        val distToGoalPx = axisDist(posX, goalMinX, goalMaxX) + axisDist(posY, goalMinY, goalMaxY)
        val centerDistPx = abs(BotHazardModel.cellCenterX(c) - posX) + abs(BotHazardModel.cellCenterY(r) - posY)

        var score = 0
        when (hitEvent) {
            2 -> score += 60_000 - timeMs * 24 // 救出队友最高优
            1 -> score += 42_000 - timeMs * 18 // 补刀敌人次高优
        }
        val remUnsafeMs = if (firstUnsafe == BotHazardModel.INF_TIME) Int.MAX_VALUE else firstUnsafe - timeMs
        if (firstUnsafe == BotHazardModel.INF_TIME) {
            score += 8_000
        } else if (!urgentPlan && remUnsafeMs > BotHazardModel.URGENT_HAZARD_MS) {
            // 非紧急巡航期经过长引信水柱（剩余 > URGENT_HAZARD_MS）时，避免因 3×3 内另有临爆泡触发 MPC 而施加 8,000 分悬崖回拉
            score += 7_940
        } else {
            score += remUnsafeMs.coerceIn(0, 3_000)
        }

        score += (cellStaticScore?.get(cell) ?: 0)
        score -= distToGoalPx * 18
        // 鼓励归回格心轨道（无探出风险）
        score -= centerDistPx * 8
        if (firstDir == fallbackRailDir && firstDir >= 0) {
            score += 24
        }
        return score
    }

    private fun canReachPermanentSafeRailFromLeaf(
        hazard: BotHazardModel,
        posX: Int,
        posY: Int,
        leafMs: Int,
        leafUnsafeMs: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
    ): Boolean {
        val rows = hazard.rows
        val cols = hazard.cols
        val baseR = SimConfig.pixelToGridRow(posY, rows)
        val baseC = SimConfig.pixelToGridCol(posX, cols)

        for (dr in -1..1) {
            for (dc in -1..1) {
                if (abs(dr) + abs(dc) > 1) continue
                val nr = baseR + dr
                val nc = baseC + dc
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (!hazard.isPassableAt(nCell, leafMs, canPassBox, avoidObstacles = false)) continue
                val travelMs = BotHazardModel.manhattanTimeMs(posX, posY, nr, nc, speedLevel)
                // 必须在当前点起火前走出一半以上脱离脚底框，并在抵达目标格心后拥有永久安全窗（或至少多方向再逃生余量）
                if (leafMs + (travelMs * 2) / 3 >= leafUnsafeMs) continue
                val arrMs = leafMs + travelMs
                val k = hazard.findSafeIntervalContaining(nCell, max(arrMs, invulnEndMs))
                if (k >= 0) {
                    val safeEnd = hazard.safeEndFlat[hazard.intervalBase(nCell) + k]
                    if (safeEnd == BotHazardModel.INF_TIME || safeEnd >= arrMs + 600) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun checkTouchEvent(
        posX: Int,
        posY: Int,
        timeMs: Int,
        allyPosX: IntArray,
        allyPosY: IntArray,
        allyTrapped: BooleanArray,
        allyTrappedRemMs: LongArray,
        allyCount: Int,
        enemyPosX: IntArray,
        enemyPosY: IntArray,
        enemyTrapped: BooleanArray,
        enemyTrappedRemMs: LongArray,
        enemyCount: Int,
    ): Int {
        val rPx = SimConfig.TOUCH_RADIUS_PX
        for (i in 0 until allyCount) {
            if (!allyTrapped[i]) continue
            val tx = allyPosX[i]
            val ty = allyPosY[i]
            if (tx == 0 && ty == 0) continue
            val rem = allyTrappedRemMs[i]
            if (rem in 1L..timeMs.toLong()) continue
            if (abs(tx - posX) <= rPx && abs(ty - posY) <= rPx) return 2
        }
        for (i in 0 until enemyCount) {
            if (!enemyTrapped[i]) continue
            val tx = enemyPosX[i]
            val ty = enemyPosY[i]
            if (tx == 0 && ty == 0) continue
            val rem = enemyTrappedRemMs[i]
            if (rem in 1L..timeMs.toLong()) continue
            if (abs(tx - posX) <= rPx && abs(ty - posY) <= rPx) return 1
        }
        return 0
    }

    companion object {
        const val NO_OVERRIDE = -99
        private const val MAX_NODES = 96
        private const val MAX_DEPTH = 3
        private const val MACRO_TICKS = 3
        private const val NEAR_TOUCH_ENGAGE_PX = 72
        private const val IMMINENT_ENGAGE_MS = 600

        private fun axisDist(pos: Int, minBound: Int, maxBound: Int): Int = when {
            pos < minBound -> minBound - pos
            pos > maxBound -> pos - maxBound
            else -> 0
        }
    }
}
