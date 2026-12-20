package bnbemu.server.bot

import bnbemu.data.ActiveItemKind
import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.bot.control.KinematicSafetyShield
import bnbemu.server.bot.control.MacroPlan
import bnbemu.server.bot.control.NearFieldMpcController
import bnbemu.server.bot.control.RailMotionController
import bnbemu.server.bot.model.BotHazardModel
import bnbemu.server.bot.nav.BotSippNavigator
import bnbemu.server.bot.planner.TacticalActiveItemPlanner
import bnbemu.server.bot.planner.TacticalBoxPushPlanner
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimKinematicCursor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * [TacticalBotBrain] 可进化调优的战术参数组（零分配纯值对象，保持与无头进化评测及锦标赛接口兼容）。
 */
data class TacticalParams(
    val replanIntervalMs: Long = 60L,
    /** 道具价值按步衰减（每步扣分）。 */
    val itemDecayPerStep: Int = 280,
    /** 敌方追击基础分（按空地/穿箱距离递减）。 */
    val enemyChaseBase: Int = 3400,
    val enemyChaseStepDecay: Int = 240,
    /** 敌方逃生咽喉/封口位加分。 */
    val interceptBonus: Int = 460,
    val chokepointBonus: Int = 260,
    /** 与敌方处于直线水柱射程内的压迫加分。 */
    val linePressureBonus: Int = 180,
    /** 前期发育期高效多箱点权重倍率（百分比，100 = 1.0x）。 */
    val boxFarmWeightPct: Int = 115,
    /** 放泡：彻底封死敌人（可达格归 0）奖励。 */
    val bombKillTrapScore: Int = 2600,
    /** 放泡：将敌人逃生空间压缩至 <= 2 格奖励（诱导二连泡封杀）。 */
    val bombCornerScore: Int = 650,
    /** 放泡：每压缩 1 格敌人可达空间的收益。 */
    val bombCompressPerCell: Int = 28,
    /** 放泡：水柱直接覆盖敌人收益。 */
    val bombDirectHitScore: Int = 140,
    /** 放泡：触发提前连锁并覆盖敌人的瞬爆收益。 */
    val bombChainSurpriseScore: Int = 380,
    /** 放泡：每炸毁 1 个新箱子的基础收益。 */
    val bombBoxBaseScore: Int = 260,
    /** 踩地面陷阱惩罚（非逃生绝境）。 */
    val obstaclePenalty: Int = 900,
    /** 延续上一步移动方向的防抖惯性加分。 */
    val dirInertiaBonus: Int = 16,
    /** 是否启用龟速载具（慢乌龟/破飞艇等）主动自炸下马策略。 */
    val enableSlowVehicleSelfBlast: Boolean = true,
)

/**
 * 三阶段彻底重构后的新一代战术大脑（id = `"tactical"`，全路径零堆分配、线程隔离）：
 *
 * 1. **Phase 1 双频分层与零信任护盾**：
 *    - 15Hz 战术层产出结构化航点契约 [MacroPlan]，不再直接跨帧盲发裸方向；
 *    - 30Hz 每帧必跑 [RailMotionController]（强制执行换轴格心轨道不变量，从源头杜绝 `posY ∈ [40r+50, 40r+58]` 假安全带漂移）；
 *    - 30Hz 最终不可绕过闸门 [KinematicSafetyShield]（调用与仿真内核同源的 [bnbemu.server.sim.SimKinematics]，覆盖 33ms/45ms 抖动步长、
 *      亚像素余数进位与 `tryAlignOrNudge` 拐角辅助滑移，拦截横擦入火、拐角滑入火区并执行主动回拉或 `NONE` 急停）。
 * 2. **Phase 2 1ms 精确危险模型与连续时间 SIPP 导航**：
 *    - [BotHazardModel] 基于临界时刻定理做 1ms 精确 `32×15` 多格面积叠加判定，并为每格构建紧凑 `SafeIntervals`；
 *    - [BotSippNavigator] 以近场同源运动学桥接 + 远场非对称受击边（`DOWN 7px` / `L,R 15px` / `UP 30px`）安全时间窗搜索，
 *      统一收口逃生、战术寻路、放泡脱身、救人补刀、移动放泡、推箱与战略弹簧鞋。
 * 3. **Phase 3 近场运动学微树搜索（Kinematic MPC）**：
 *    - [NearFieldMpcController] 在亚格危险邻域及近距受困目标（`<= 72px`）自动展开事件驱动宏步树，
 *      解锁隔火线安全探身 `32px` 救队友/补刀敌人及亚格精细避险。
 */
class TacticalBotBrain(
    private val params: TacticalParams = TacticalParams(),
) : BotBrain {
    override val id: String = BRAIN_ID

    private val hazard = BotHazardModel()
    private val simHazard = BotHazardModel()
    private val navigator = BotSippNavigator()
    private val pushPlanner = TacticalBoxPushPlanner()
    private val activePlanner = TacticalActiveItemPlanner()
    private val macroPlan = MacroPlan()
    private val railController = RailMotionController()
    private val mpcController = NearFieldMpcController()
    private val safetyShield = KinematicSafetyShield()
    private val wakeupCursor = SimKinematicCursor()

    // 每实例复用原语工作区（运行期零 GC）
    private var bufCells = 0
    private var itemField = IntArray(0)
    private var directItemValue = IntArray(0)
    private var rawItemValue = IntArray(0)
    private var avoidOverwriteItem = BooleanArray(0)
    private var hasAvoidOverwriteItems = false
    private var preferWireBreakout = false
    private var boxField = IntArray(0)
    private var interceptField = IntArray(0)
    private var distToEnemy = IntArray(0)
    private var walkCost = IntArray(0)
    private var walkVisited = BooleanArray(0)
    private var safeDist = IntArray(0)
    private var cellStaticScore = IntArray(0)
    private var allyCrowdPenalty = IntArray(0)
    private var dangerCrowdPenalty = IntArray(0)
    private var bfsQueue = IntArray(0)
    private var bfsInQueue = BooleanArray(0)
    private var enemyBfsDist = IntArray(0)
    private val topCandCells = IntArray(TOP_BOMB_CANDIDATES)
    private val topCandPriorities = IntArray(TOP_BOMB_CANDIDATES)

    // 敌友实时快照与同队协同分流缓冲
    private val enemyCells = IntArray(MAX_SESSION_SLOTS)
    private val enemyPosX = IntArray(MAX_SESSION_SLOTS)
    private val enemyPosY = IntArray(MAX_SESSION_SLOTS)
    private val enemyTrapped = BooleanArray(MAX_SESSION_SLOTS)
    private val enemyTrappedRemMs = LongArray(MAX_SESSION_SLOTS)
    private val enemySpeedLevel = IntArray(MAX_SESSION_SLOTS)
    private val enemyCanDropSoon = BooleanArray(MAX_SESSION_SLOTS)
    private val enemyCanPassBox = BooleanArray(MAX_SESSION_SLOTS)
    private val enemyReachBefore = IntArray(MAX_SESSION_SLOTS)
    private val enemyTargetOffset = IntArray(MAX_SESSION_SLOTS)
    private var enemyCount = 0

    private val allySlotIds = IntArray(MAX_SESSION_SLOTS)
    private val allyCells = IntArray(MAX_SESSION_SLOTS)
    private val allyPosX = IntArray(MAX_SESSION_SLOTS)
    private val allyPosY = IntArray(MAX_SESSION_SLOTS)
    private val allyTrapped = BooleanArray(MAX_SESSION_SLOTS)
    private val allyTrappedRemMs = LongArray(MAX_SESSION_SLOTS)
    private val allyFacingDirIdx = IntArray(MAX_SESSION_SLOTS)
    private val allyMovingDirIdx = IntArray(MAX_SESSION_SLOTS)
    private val allyCannotEatItem = BooleanArray(MAX_SESSION_SLOTS)
    private var allyCount = 0
    private var untrappedAllyCount = 0
    private var selfTeamRank = 0
    private var hasCloseUntrappedAlly = false

    private val prevSlotPosX = IntArray(MAX_SESSION_SLOTS) { Int.MIN_VALUE }
    private val prevSlotPosY = IntArray(MAX_SESSION_SLOTS) { Int.MIN_VALUE }
    private val prevSlotDirIdx = IntArray(MAX_SESSION_SLOTS) { -1 }
    private val prevSlotMovedAtMs = LongArray(MAX_SESSION_SLOTS) { Long.MIN_VALUE / 4 }

    private val teamFirstDirPenalty = IntArray(5)
    private val dangerFirstDirPenalty = IntArray(5)
    private val filteredTrappedFlags = BooleanArray(MAX_SESSION_SLOTS)
    private val teamOrderedSlots = IntArray(MAX_SESSION_SLOTS)
    private val teamOrderedCells = IntArray(MAX_SESSION_SLOTS)

    // 节流、防卡死与巡航防抖状态
    private var lastDirIdx: Int = -1
    private var plannedMove: BotMoveDirection = BotMoveDirection.NONE
    private var lastPlanAtMs: Long = Long.MIN_VALUE / 4
    private var lastBombCount: Int = -1
    private var lastPendingDartCount: Int = 0
    private var pendingDartSimHazardActive: Boolean = false
    private var lastSelfCell: Int = -1
    private var lastTrappedMask: Int = 0

    private var oscAnchorPosX: Int = Int.MIN_VALUE
    private var oscAnchorPosY: Int = Int.MIN_VALUE
    private var oscFlipCount: Int = 0
    private var oscLastFlipAtMs: Long = Long.MIN_VALUE / 4
    private var oscBlockedCell: Int = -1
    private var oscBlockedDir: Int = -1
    private var oscBlockedUntilMs: Long = 0L
    private var oscBlockedBombCount: Int = -1

    private var stallTrackPosX: Int = Int.MIN_VALUE
    private var stallTrackPosY: Int = Int.MIN_VALUE
    private var stallTrackSinceMs: Long = 0L
    private var stallTrackDir: Int = -1
    private var blockedCell: Int = -1
    private var blockedDir: Int = -1
    private var blockedUntilMs: Long = 0L
    private var activeSandwichBlockMask: Int = 0
    private var lastEvaluatedSandwichMask: Int = 0
    private var spacingYieldActive: Boolean = false
    private var spacingYieldSinceMs: Long = 0L
    private var spacingCooldownUntilMs: Long = 0L

    override fun reset() {
        lastDirIdx = -1
        plannedMove = BotMoveDirection.NONE
        lastPlanAtMs = Long.MIN_VALUE / 4
        lastBombCount = -1
        lastPendingDartCount = 0
        pendingDartSimHazardActive = false
        lastSelfCell = -1
        lastTrappedMask = 0
        oscAnchorPosX = Int.MIN_VALUE
        oscAnchorPosY = Int.MIN_VALUE
        oscFlipCount = 0
        oscLastFlipAtMs = Long.MIN_VALUE / 4
        oscBlockedCell = -1
        oscBlockedDir = -1
        oscBlockedUntilMs = 0L
        oscBlockedBombCount = -1
        stallTrackPosX = Int.MIN_VALUE
        stallTrackPosY = Int.MIN_VALUE
        stallTrackSinceMs = 0L
        stallTrackDir = -1
        blockedCell = -1
        blockedDir = -1
        blockedUntilMs = 0L
        activeSandwichBlockMask = 0
        lastEvaluatedSandwichMask = 0
        spacingYieldActive = false
        spacingYieldSinceMs = 0L
        spacingCooldownUntilMs = 0L
        prevSlotPosX.fill(Int.MIN_VALUE)
        prevSlotPosY.fill(Int.MIN_VALUE)
        prevSlotDirIdx.fill(-1)
        prevSlotMovedAtMs.fill(Long.MIN_VALUE / 4)
        pushPlanner.reset()
        activePlanner.reset()
        macroPlan.clearAll()
    }

    override fun decideRoom(obs: BotRoomObservation): BotRoomIntent =
        if (!obs.selfReady) BotRoomIntent(ready = true) else BotRoomIntent()

    override fun decideBattle(obs: BattleObservationView): BotBattleIntent {
        if (!obs.selfHasSeat || !obs.selfIsAlive) {
            plannedMove = BotMoveDirection.NONE
            macroPlan.clearAll()
            return IDLE_INTENT
        }
        if (obs.selfIsTrapped) {
            plannedMove = BotMoveDirection.NONE
            macroPlan.clearAll()
            if (activePlanner.shouldUseNeedle(obs)) {
                lastPlanAtMs = Long.MIN_VALUE / 4
                return USE_ITEM_NO_MOVE_INTENT
            }
            return IDLE_INTENT
        }
        if (obs.selfIsSpringJumping || obs.selfRideAnimLockRemainingMs > 0L) {
            plannedMove = BotMoveDirection.NONE
            macroPlan.clearAll()
            return IDLE_INTENT
        }

        val rows = obs.boardRows
        val cols = obs.boardCols
        val cellCount = rows * cols
        if (cellCount <= 0) return IDLE_INTENT
        ensureBuffers(cellCount)

        val selfRow = obs.selfGridRow
        val selfCol = obs.selfGridCol
        if (!obs.inBounds(selfRow, selfCol)) return IDLE_INTENT
        val selfCell = selfRow * cols + selfCol
        val nowMs = obs.nowMs

        updateStallDetector(obs, selfCell, nowMs)

        // 每帧（30Hz）构建 1ms 精确连续时间危险模型（195 格仅需 ~2.5µs，零堆分配），驱动 30Hz 轨道控制、近场 MPC 与安全护盾
        if (!hazard.build(obs)) {
            macroPlan.clearAll()
            return IDLE_INTENT
        }
        collectEntities(obs, cols)

        val selfPosX = obs.selfPosX
        val selfPosY = obs.selfPosY
        val selfRemSubPx = obs.selfMoveRemainderSubPx
        val speedLevel = obs.selfSpeedLevel
        val stepMs = BotHazardModel.stepTimeMs(speedLevel)
        val canPassBox = obs.selfCanPassBox
        val invulnEndMs = obs.selfInvulnRemainingMs.coerceIn(0L, BotHazardModel.MAX_HORIZON_MS.toLong()).toInt()

        val curFirstHitboxUnsafeMs = hazard.firstHitboxUnsafeMs(
            selfPosX, selfPosY, invulnEndMs, BotHazardModel.MAX_HORIZON_MS,
        )
        val curFirstCellUnsafeMs = hazard.firstCellUnsafeMs(
            selfCell, invulnEndMs, BotHazardModel.MAX_HORIZON_MS,
        )
        val curFirstHazardMs = min(curFirstHitboxUnsafeMs, curFirstCellUnsafeMs)
        // selfOnHazard：当前格或 32×15 脚底框未来存在水柱波及（用于禁用顺手放泡/推箱/防抖拉黑等保护性护栏）
        val selfOnHazard = curFirstHitboxUnsafeMs != BotHazardModel.INF_TIME || hazard.isCellUnsafeEver(selfCell)
        // selfUrgentDanger：仅当已踩火或最早受火时刻进入紧急阈值时切入纯逃生模式，与巡航 SIPP 跨线余量/安全护盾对齐
        val selfUrgentDanger = (invulnEndMs <= 0 && obs.selfIsPoseOnFlame) ||
            curFirstHazardMs <= BotHazardModel.URGENT_HAZARD_MS
        val dangerWakeupMs = BotHazardModel.URGENT_HAZARD_MS + 50

        var trappedMask = 0
        for (s in 0 until MAX_SESSION_SLOTS) {
            if (obs.slotHasSeat(s) && obs.slotIsAlive(s) && obs.slotIsTrapped(s)) {
                trappedMask = trappedMask or (1 shl s)
            }
        }

        // 检查下一步（按 45ms 抖动上界）是否会横擦或拐角滑入近期危险带，若是则立即强制唤醒重规划
        val nextStepEntersDanger = if (plannedMove != BotMoveDirection.NONE) {
            wakeupCursor.set(selfPosX, selfPosY, selfRemSubPx)
            hazard.stepKinematics(wakeupCursor, plannedMove, speedLevel, 45L, 0, canPassBox)
            hazard.firstHitboxUnsafeMs(wakeupCursor.posX, wakeupCursor.posY, invulnEndMs, dangerWakeupMs) != BotHazardModel.INF_TIME
        } else {
            false
        }
        val stepTol = BotSippNavigator.maxStepPxForSpeed(speedLevel)
        val onCurrentRail = BotSippNavigator.isOnColRail(selfPosX, BotHazardModel.cellCenterX(selfCol), stepTol) &&
            BotSippNavigator.isOnRowRail(selfPosY, BotHazardModel.cellCenterY(selfRow), stepTol)
        val reachedFinalWaypoint = macroPlan.mode == MacroPlan.Mode.RAIL_WAYPOINTS &&
            macroPlan.firstWaypointCell == selfCell &&
            macroPlan.secondWaypointCell < 0 &&
            onCurrentRail

        val sandwichBlockMask = if (!selfUrgentDanger && invulnEndMs <= 0 && enemyCount > 0 && obs.bombCount > 0) {
            computeCorridorSandwichBlockMask(
                rows = rows,
                cols = cols,
                selfRow = selfRow,
                selfCol = selfCol,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                speedLevel = speedLevel,
                stepMs = stepMs,
                canPassBox = canPassBox,
            )
        } else {
            0
        }
        val plannedExitDir = if (sandwichBlockMask != 0) plannedExitDirFromSelf(selfRow, selfCol, cols) else -1
        val planHitsNewSandwich = plannedExitDir in 0..3 &&
            (sandwichBlockMask and (1 shl plannedExitDir)) != 0 &&
            (lastEvaluatedSandwichMask and (1 shl plannedExitDir)) == 0

        val needReplan = nowMs - lastPlanAtMs >= params.replanIntervalMs ||
            selfCell != lastSelfCell ||
            obs.bombCount != lastBombCount ||
            obs.pendingDartCount != lastPendingDartCount ||
            trappedMask != lastTrappedMask ||
            macroPlan.mode == MacroPlan.Mode.TOUCH_RECT ||
            obs.selfIsPoseOnFlame ||
            curFirstHitboxUnsafeMs <= dangerWakeupMs ||
            nextStepEntersDanger ||
            planHitsNewSandwich ||
            reachedFinalWaypoint

        pendingDartSimHazardActive = false
        if (needReplan) {
            lastPlanAtMs = nowMs
            lastSelfCell = selfCell
            lastBombCount = obs.bombCount
            lastPendingDartCount = obs.pendingDartCount
            lastTrappedMask = trappedMask

            runTacticalPlanner(
                obs = obs,
                rows = rows,
                cols = cols,
                cellCount = cellCount,
                selfRow = selfRow,
                selfCol = selfCol,
                selfCell = selfCell,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                selfRemSubPx = selfRemSubPx,
                speedLevel = speedLevel,
                stepMs = stepMs,
                canPassBox = canPassBox,
                invulnEndMs = invulnEndMs,
                selfOnHazard = selfOnHazard,
                selfUrgentDanger = selfUrgentDanger,
                sandwichBlockMask = sandwichBlockMask,
                nowMs = nowMs,
            )
        }

        // ====================================================================
        // 30Hz 高频执行层（每帧必跑，绝不被 replanIntervalMs 节流跳过）
        // ====================================================================

        var shouldPlaceBomb = macroPlan.pendingPlaceBomb
        macroPlan.pendingPlaceBomb = false
        var shouldUseActiveItem = macroPlan.pendingUseActiveItem
        var activeItemDirIdx = macroPlan.pendingActiveItemDirIdx
        macroPlan.pendingUseActiveItem = false
        macroPlan.pendingActiveItemDirIdx = -1

        // 发射飞镖的当帧，用预演提前引爆后的 simHazard 复核轨道追踪与运动学安全护盾，防止同帧步入刚狙爆的水柱
        val execHazard = if (pendingDartSimHazardActive && shouldUseActiveItem && activeItemDirIdx in 0..3) {
            simHazard
        } else {
            hazard
        }

        // 1) 格心轨道追踪器（保证换轴先归心、跨帧自动衔接航点、推箱先对齐格心）
        var chosenDir = if (shouldUseActiveItem && activeItemDirIdx in 0..3 && macroPlan.mode == MacroPlan.Mode.IDLE) {
            -1
        } else {
            railController.track(
                plan = macroPlan,
                hazard = execHazard,
                selfCell = selfCell,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                selfRemSubPx = selfRemSubPx,
                speedLevel = speedLevel,
                canPassBox = canPassBox,
                invulnEndMs = invulnEndMs,
            )
        }

        // 2) Phase 3 近场运动学微树控制器（在亚格危险邻域及 <=72px 受困目标救援/补刀时精细接管）
        val railDirBeforeMpc = chosenDir
        if (!shouldPlaceBomb && !shouldUseActiveItem &&
            mpcController.shouldEngage(
                plan = macroPlan,
                hazard = hazard,
                selfRow = selfRow,
                selfCol = selfCol,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                speedLevel = speedLevel,
                allyPosX = allyPosX,
                allyPosY = allyPosY,
                allyTrapped = allyTrapped,
                allyCount = allyCount,
                enemyPosX = enemyPosX,
                enemyPosY = enemyPosY,
                enemyTrapped = enemyTrapped,
                enemyCount = enemyCount,
            )
        ) {
            val mpcDir = mpcController.solveNearFieldDir(
                plan = macroPlan,
                hazard = hazard,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                selfRemSubPx = selfRemSubPx,
                speedLevel = speedLevel,
                canPassBox = canPassBox,
                invulnEndMs = invulnEndMs,
                cellStaticScore = if (!selfUrgentDanger) cellStaticScore else null,
                allyPosX = allyPosX,
                allyPosY = allyPosY,
                allyTrapped = allyTrapped,
                allyTrappedRemMs = allyTrappedRemMs,
                allyCount = allyCount,
                enemyPosX = enemyPosX,
                enemyPosY = enemyPosY,
                enemyTrapped = enemyTrapped,
                enemyTrappedRemMs = enemyTrappedRemMs,
                enemyCount = enemyCount,
                fallbackRailDir = chosenDir,
            )
            val effectiveSandwichBlock = activeSandwichBlockMask and sandwichBlockMask
            val mpcBlocked = !selfUrgentDanger && mpcDir in 0..3 && (
                (nowMs < blockedUntilMs && blockedCell == selfCell && mpcDir == blockedDir) ||
                    (nowMs < oscBlockedUntilMs && oscBlockedCell == selfCell && mpcDir == oscBlockedDir && obs.bombCount == oscBlockedBombCount) ||
                    ((effectiveSandwichBlock and (1 shl mpcDir)) != 0 && mpcDir != railDirBeforeMpc)
                )
            if (mpcDir != NearFieldMpcController.NO_OVERRIDE && !mpcBlocked) {
                chosenDir = mpcDir
            }
        }

        // 2.5) 单行道跟车防重叠礼让：仅在完全安全巡航态下，若无侧向分岔导致僚机仍与前锋同向重叠，短暂松油门拉开 >1 格纵深队形
        if (!macroPlan.isUrgentOrDanger && !selfUrgentDanger && !selfOnHazard &&
            !shouldPlaceBomb && !shouldUseActiveItem &&
            invulnEndMs <= 0 && untrappedAllyCount > 0 && chosenDir in 0..3
        ) {
            if (shouldYieldSingleFileOverlap(
                    selfSlotId = obs.selfSlotId,
                    selfPosX = selfPosX,
                    selfPosY = selfPosY,
                    chosenDir = chosenDir,
                    cols = cols,
                    nowMs = nowMs,
                )
            ) {
                chosenDir = -1
            }
        } else {
            spacingYieldActive = false
        }

        // 3) 巡航防抖阻尼：在非紧迫巡航态（!selfUrgentDanger）下介入，避免长引信评分期跨格来回翻转；进入紧急阈值后立即让位给逃生与护盾
        if (!macroPlan.isUrgentOrDanger && !selfUrgentDanger && !shouldPlaceBomb && !shouldUseActiveItem &&
            chosenDir in 0..3 && lastDirIdx in 0..3 &&
            chosenDir == BotHazardModel.oppositeDirIndex(lastDirIdx)
        ) {
            val anchorDist = if (oscAnchorPosX == Int.MIN_VALUE) {
                Int.MAX_VALUE
            } else {
                abs(selfPosX - oscAnchorPosX) + abs(selfPosY - oscAnchorPosY)
            }
            if (anchorDist <= OSC_ANCHOR_RADIUS_PX && nowMs - oscLastFlipAtMs <= OSC_FLIP_WINDOW_MS) {
                oscFlipCount++
            } else {
                oscFlipCount = 1
                oscAnchorPosX = selfPosX
                oscAnchorPosY = selfPosY
            }
            oscLastFlipAtMs = nowMs
            if (oscFlipCount >= 2) {
                oscBlockedCell = selfCell
                oscBlockedDir = chosenDir
                oscBlockedUntilMs = nowMs + OSC_BLOCK_MS
                oscBlockedBombCount = obs.bombCount
                chosenDir = -1
                lastDirIdx = -1
                oscFlipCount = 0
                lastPlanAtMs = nowMs - params.replanIntervalMs
            }
        } else if (chosenDir in 0..3 && oscAnchorPosX != Int.MIN_VALUE &&
            abs(selfPosX - oscAnchorPosX) + abs(selfPosY - oscAnchorPosY) >= OSC_CLEAR_DIST_PX
        ) {
            oscFlipCount = 0
        }

        // 4) 最终不可绕过出口：同源物理前向安全护盾（拦截一切步入火线 / 拐角滑死 / 假安全带悬停 / 钉子落泡）
        val allowHitCell = if (macroPlan.mode == MacroPlan.Mode.SELF_BLAST && macroPlan.allowHitOnStandCell) {
            macroPlan.blastStandCell
        } else {
            -1
        }
        safetyShield.filter(
            obs = obs,
            hazard = execHazard,
            selfRow = selfRow,
            selfCol = selfCol,
            selfPosX = selfPosX,
            selfPosY = selfPosY,
            selfRemSubPx = selfRemSubPx,
            speedLevel = speedLevel,
            canPassBox = canPassBox,
            invulnEndMs = invulnEndMs,
            proposedDirIdx = chosenDir,
            proposedPlaceBomb = shouldPlaceBomb,
            alreadyUsingActiveItem = shouldUseActiveItem,
            allowIntentionalHitAtCell = allowHitCell,
        )
        // 近端必爆撤离期（<= 900ms）内，若 MPC 覆盖了轨道方向却被安全护盾拦截成原地急停，回退再验一次轨道原方向避免白白停帧
        if (allowHitCell < 0 &&
            curFirstHitboxUnsafeMs <= KinematicSafetyShield.PULLBACK_TRIGGER_MS &&
            chosenDir != railDirBeforeMpc &&
            railDirBeforeMpc in 0..3 &&
            safetyShield.outDirIdx !in 0..3
        ) {
            safetyShield.filter(
                obs = obs,
                hazard = execHazard,
                selfRow = selfRow,
                selfCol = selfCol,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                selfRemSubPx = selfRemSubPx,
                speedLevel = speedLevel,
                canPassBox = canPassBox,
                invulnEndMs = invulnEndMs,
                proposedDirIdx = railDirBeforeMpc,
                proposedPlaceBomb = shouldPlaceBomb,
                alreadyUsingActiveItem = shouldUseActiveItem,
            )
        }
        chosenDir = safetyShield.outDirIdx
        shouldPlaceBomb = safetyShield.outPlaceBomb
        if (safetyShield.outForceShield) {
            shouldUseActiveItem = true
            activeItemDirIdx = -1
        }

        if (chosenDir in 0..3) {
            lastDirIdx = chosenDir
            plannedMove = BotHazardModel.DIR_ENUMS[chosenDir]
        } else {
            plannedMove = BotMoveDirection.NONE
        }

        if (shouldUseActiveItem) {
            lastPlanAtMs = Long.MIN_VALUE / 4
            val itemDir = if (activeItemDirIdx in 0..3) BotHazardModel.DIR_ENUMS[activeItemDirIdx] else BotMoveDirection.NONE
            return cachedActiveIntent(plannedMove, shouldPlaceBomb, itemDir)
        }
        return cachedIntent(plannedMove, shouldPlaceBomb)
    }

    private fun runTacticalPlanner(
        obs: BattleObservationView,
        rows: Int,
        cols: Int,
        cellCount: Int,
        selfRow: Int,
        selfCol: Int,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        stepMs: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        selfOnHazard: Boolean,
        selfUrgentDanger: Boolean,
        sandwichBlockMask: Int,
        nowMs: Long,
    ) {
        macroPlan.clearAll()

        val farmNeed = computeFarmNeed(obs)
        // 紧急危险期绝不让防抖/防卡死掩码屏蔽潜在的回拉求生方向
        var blockMask = if (!selfUrgentDanger && nowMs < blockedUntilMs && blockedCell == selfCell && blockedDir in 0..3) {
            1 shl blockedDir
        } else {
            0
        }
        if (!selfUrgentDanger && nowMs < oscBlockedUntilMs && oscBlockedCell == selfCell &&
            oscBlockedDir in 0..3 && obs.bombCount == oscBlockedBombCount
        ) {
            blockMask = blockMask or (1 shl oscBlockedDir)
        }

        // 1) 构建同队协同分流场与战术势场
        computeTeamCoordinationFields(
            selfSlotId = obs.selfSlotId,
            selfRow = selfRow,
            selfCol = selfCol,
            selfCell = selfCell,
            selfPosX = selfPosX,
            selfPosY = selfPosY,
            rows = rows,
            cols = cols,
            cellCount = cellCount,
        )
        computeEnemyDistBfs(cols, cellCount)
        computeWalkCostDijkstra(hazard, cols, cellCount, allowBarbedWire = false)
        val separatedByBarrier = enemyCount > 0 && walkCost[selfCell] >= INF_WALK_COST
        val allowWireWalk = separatedByBarrier &&
            obs.selfActiveItemKind == ActiveItemKind.SPRING &&
            obs.selfActiveItemCount > 0
        preferWireBreakout = allowWireWalk
        if (allowWireWalk) {
            computeWalkCostDijkstra(hazard, cols, cellCount, allowBarbedWire = true)
        }
        buildMarginalItemField(obs, cols, cellCount, stepMs, separatedByBarrier)
        computeSafeDistBfs(hazard, cols, cellCount, canPassBox, stepMs)
        buildBoxYieldField(obs, cols, cellCount, farmNeed, stepMs, canPassBox)
        buildEnemyInterceptField(obs.selfSlotId, selfRow, selfCol, cols, cellCount, stepMs)
        val boxSupply = computeBoxSupply(hazard, cellCount)
        val canPlaceBomb = obs.selfCanPlaceBombNow
        if (!selfUrgentDanger) {
            buildStaticScores(hazard, obs.selfSlotId, obs.selfBombPower, farmNeed, boxSupply, canPlaceBomb)
        }

        // 2) 连续时间 SIPP 基准寻路（含近场 32×15 同源运动学桥接；巡航期软屏蔽会走入单行道反夹杀的方向，无解时自动放开）
        var effectiveDangerMode = selfUrgentDanger
        val activeDirectItems = if (!effectiveDangerMode) directItemValue else null
        lastEvaluatedSandwichMask = sandwichBlockMask
        var effectiveSandwichMask = if (!effectiveDangerMode) sandwichBlockMask else 0
        var baseFound = searchBaseWithOverwriteFallback(
            selfCell = selfCell,
            selfPosX = selfPosX,
            selfPosY = selfPosY,
            selfRemSubPx = selfRemSubPx,
            speedLevel = speedLevel,
            inDangerMode = effectiveDangerMode,
            selfOnHazard = selfOnHazard,
            invulnEndMs = invulnEndMs,
            canPassBox = canPassBox,
            startBlockedMask = blockMask,
            originEdgeBlockedMask = effectiveSandwichMask,
            activeDirectItems = activeDirectItems,
        )
        if (!baseFound && effectiveSandwichMask != 0) {
            effectiveSandwichMask = 0
            baseFound = searchBaseWithOverwriteFallback(
                selfCell = selfCell,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                selfRemSubPx = selfRemSubPx,
                speedLevel = speedLevel,
                inDangerMode = effectiveDangerMode,
                selfOnHazard = selfOnHazard,
                invulnEndMs = invulnEndMs,
                canPassBox = canPassBox,
                startBlockedMask = blockMask,
                originEdgeBlockedMask = 0,
                activeDirectItems = activeDirectItems,
            )
        }
        // 已站在长引信水柱上但巡航跨线余量/避障下找不到永久安全落点时，立即升级为纯逃生模式重新寻路
        if (!baseFound && selfOnHazard && !effectiveDangerMode) {
            effectiveDangerMode = true
            effectiveSandwichMask = 0
            baseFound = searchBaseWithOverwriteFallback(
                selfCell = selfCell,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                selfRemSubPx = selfRemSubPx,
                speedLevel = speedLevel,
                inDangerMode = true,
                selfOnHazard = selfOnHazard,
                invulnEndMs = invulnEndMs,
                canPassBox = canPassBox,
                startBlockedMask = 0,
                originEdgeBlockedMask = 0,
                activeDirectItems = null,
            )
        }
        activeSandwichBlockMask = effectiveSandwichMask

        val baseGoalCell = if (baseFound) navigator.outGoalCell else -1
        val baseGoalArriveMs = if (baseFound) navigator.outBestArriveMs else Int.MAX_VALUE
        var chosenDir = if (baseFound) navigator.outBestDir else navigator.outFallbackDir
        if (baseFound) {
            macroPlan.setRailWaypoints(
                firstDir = navigator.outBestDir,
                firstWp = navigator.outFirstWaypointCell,
                secondWp = navigator.outSecondWaypointCell,
                goal = navigator.outGoalCell,
                urgent = effectiveDangerMode,
            )
        } else {
            macroPlan.setRailWaypoints(
                firstDir = navigator.outFallbackDir,
                firstWp = -1,
                secondWp = -1,
                goal = selfCell,
                urgent = effectiveDangerMode || selfOnHazard,
            )
        }

        // 3) 绝境主动道具 / 推箱逃生兜底
        if (!baseFound && selfOnHazard) {
            val springEscapeDir = activePlanner.planEmergencySpringDir(
                obs = obs,
                hazard = hazard,
                selfCell = selfCell,
                speedLevel = speedLevel,
                invulnEndMs = invulnEndMs,
            )
            if (springEscapeDir in 0..3) {
                macroPlan.setIdle(urgent = true)
                macroPlan.pendingUseActiveItem = true
                macroPlan.pendingActiveItemDirIdx = springEscapeDir
                chosenDir = -1
            } else {
                val pushEscape = pushPlanner.planEmergencyPushDir(
                    obs = obs,
                    hazard = hazard,
                    simHazard = simHazard,
                    selfCell = selfCell,
                    selfPosX = selfPosX,
                    selfPosY = selfPosY,
                    speedLevel = speedLevel,
                    stepMs = stepMs,
                    invulnEndMs = invulnEndMs,
                    blockMask = blockMask,
                )
                if (pushEscape in 0..3) {
                    chosenDir = pushEscape
                    macroPlan.setRailWaypoints(pushEscape, -1, -1, selfCell, urgent = true)
                }
            }
        }

        if (!macroPlan.pendingUseActiveItem && activePlanner.shouldActivateShield(
                obs = obs,
                hazard = hazard,
                selfDangerNow = selfOnHazard,
                baseFound = baseFound,
                chosenDir = chosenDir,
                selfPosX = selfPosX,
                selfPosY = selfPosY,
                speedLevel = speedLevel,
            )
        ) {
            macroPlan.pendingUseActiveItem = true
            macroPlan.pendingActiveItemDirIdx = -1
        }

        // 4) 紧急受困交互：优先安全救队友，其次冲刺补刀受困敌人（支持同格 & 隔格边缘 32px 探身碰触；队友已贴脸处理时避免全队远距扎堆）
        var urgentAction = false
        if (baseFound && !obs.selfIsPoseOnFlame) {
            val anyAllyResponderTarget = filterUrgentTargetsForTeam(
                selfSlotId = obs.selfSlotId,
                selfRow = selfRow,
                selfCol = selfCol,
                cols = cols,
                targetCells = allyCells,
                targetTrapped = allyTrapped,
                targetCount = allyCount,
                isAllyRescue = true,
            )
            if (anyAllyResponderTarget && navigator.searchUrgentTrappedTarget(
                    hazard = hazard,
                    startCell = selfCell,
                    startPosX = selfPosX,
                    startPosY = selfPosY,
                    startRemSubPx = selfRemSubPx,
                    speedLevel = speedLevel,
                    canPassBox = canPassBox,
                    invulnEndMs = invulnEndMs,
                    startBlockedMask = blockMask,
                    targetCells = allyCells,
                    targetPosX = allyPosX,
                    targetPosY = allyPosY,
                    targetTrapped = filteredTrappedFlags,
                    targetTrappedRemMs = allyTrappedRemMs,
                    targetCount = allyCount,
                )
            ) {
                macroPlan.setTouchRect(
                    firstDir = navigator.urgentFirstDir,
                    firstWp = navigator.urgentFirstWaypointCell,
                    approachCell = navigator.urgentApproachCell,
                    minX = navigator.urgentTouchMinX,
                    maxX = navigator.urgentTouchMaxX,
                    minY = navigator.urgentTouchMinY,
                    maxY = navigator.urgentTouchMaxY,
                )
                urgentAction = true
            } else {
                val anyEnemyResponderTarget = filterUrgentTargetsForTeam(
                    selfSlotId = obs.selfSlotId,
                    selfRow = selfRow,
                    selfCol = selfCol,
                    cols = cols,
                    targetCells = enemyCells,
                    targetTrapped = enemyTrapped,
                    targetCount = enemyCount,
                    isAllyRescue = false,
                )
                if (anyEnemyResponderTarget && navigator.searchUrgentTrappedTarget(
                        hazard = hazard,
                        startCell = selfCell,
                        startPosX = selfPosX,
                        startPosY = selfPosY,
                        startRemSubPx = selfRemSubPx,
                        speedLevel = speedLevel,
                        canPassBox = canPassBox,
                        invulnEndMs = invulnEndMs,
                        startBlockedMask = blockMask,
                        targetCells = enemyCells,
                        targetPosX = enemyPosX,
                        targetPosY = enemyPosY,
                        targetTrapped = filteredTrappedFlags,
                        targetTrappedRemMs = enemyTrappedRemMs,
                        targetCount = enemyCount,
                    )
                ) {
                    macroPlan.setTouchRect(
                        firstDir = navigator.urgentFirstDir,
                        firstWp = navigator.urgentFirstWaypointCell,
                        approachCell = navigator.urgentApproachCell,
                        minX = navigator.urgentTouchMinX,
                        maxX = navigator.urgentTouchMaxX,
                        minY = navigator.urgentTouchMinY,
                        maxY = navigator.urgentTouchMaxY,
                    )
                    urgentAction = true
                }
            }
        }

        // 4.5) 龟速载具主动自炸下马（慢乌龟/破飞艇等骑上后体感龟速时，通过 MacroPlan.Mode.SELF_BLAST 安全吃火脱掉载具）
        if (!urgentAction && shouldDismountSlowVehicle(obs)) {
            if (planSlowVehicleDismount(
                    obs = obs,
                    rows = rows,
                    cols = cols,
                    selfRow = selfRow,
                    selfCol = selfCol,
                    selfCell = selfCell,
                    selfPosX = selfPosX,
                    selfPosY = selfPosY,
                    selfRemSubPx = selfRemSubPx,
                    speedLevel = speedLevel,
                    stepMs = stepMs,
                    canPassBox = canPassBox,
                    invulnEndMs = invulnEndMs,
                    selfOnHazard = selfOnHazard,
                    canPlaceBomb = canPlaceBomb,
                    blockMask = blockMask,
                )
            ) {
                urgentAction = true
            }
        }

        // 5) 放泡反事实前瞻（必须从当前真实像素位姿通过 SIPP 运动学桥接验证 100% 可安全撤离）
        val walkCostBefore = walkCost[selfCell]
        if (!urgentAction && !selfOnHazard && canPlaceBomb && hazard.bombAtCell[selfCell] < 0) {
            val fuseMs = (obs.bombFuseMs.toInt() - 150).coerceAtLeast(350)
            val fullHorizonMs = (fuseMs + obs.flameWindowMs.toInt() + 100).coerceAtMost(BotHazardModel.MAX_HORIZON_MS)
            val tacticalHorizonMs = min(fullHorizonMs, 1_800)

            for (i in 0 until enemyCount) {
                enemyReachBefore[i] = if (!enemyTrapped[i]) {
                    navigator.countReachableSafeArea(hazard, enemyCells[i], enemySpeedLevel[i], tacticalHorizonMs)
                } else {
                    0
                }
            }

            val simOk = simHazard.build(
                obs = obs,
                extraCell1 = selfCell,
                extraPower1 = obs.selfBombPower,
                extraFuseMs1 = fuseMs,
                extraOwner1 = obs.selfSlotId,
            )
            if (simOk) {
                val newBombIdx = simHazard.bombCount - 1
                computeSafeDistBfs(simHazard, cols, cellCount, canPassBox, stepMs)

                var hurtsAlly = wouldBurnCriticalGroundItem(obs, simHazard, cols, newBombIdx, separatedByBarrier)
                if (!hurtsAlly) {
                    for (i in 0 until allyCount) {
                        val aCell = allyCells[i]
                        val ax = allyPosX[i]
                        val ay = allyPosY[i]
                        val hitByNew = isAffectedByNewBomb(hazard, simHazard, aCell, newBombIdx) ||
                            ((ax > 0 || ay > 0) && !hazard.isHitboxUnsafeEver(ax, ay) && simHazard.isHitboxUnsafeEver(ax, ay))
                        if (!hitByNew) continue
                        if (allyTrapped[i]) {
                            hurtsAlly = true
                            break
                        }
                        val allyOk = navigator.searchTacticalOrEscape(
                            hazard = simHazard,
                            startCell = aCell,
                            startMs = 0,
                            startPosX = ax,
                            startPosY = ay,
                            startRemSubPx = 0L,
                            speedLevel = DEFAULT_ALLY_SPEED_LEVEL,
                            minEvalMs = fullHorizonMs,
                            maxSearchMs = BotHazardModel.MAX_HORIZON_MS,
                            requireEscapeAtEnd = true,
                            scoringMode = false,
                            inDangerMode = true,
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
                        if (!allyOk) {
                            hurtsAlly = true
                            break
                        }
                    }
                }

                if (!hurtsAlly) {
                    val activeDangerCrowd = if (untrappedAllyCount > 0) dangerCrowdPenalty else null
                    val selfCanEscape = navigator.searchTacticalOrEscape(
                        hazard = simHazard,
                        startCell = selfCell,
                        startMs = 0,
                        startPosX = selfPosX,
                        startPosY = selfPosY,
                        startRemSubPx = selfRemSubPx,
                        speedLevel = speedLevel,
                        minEvalMs = 0,
                        maxSearchMs = BotHazardModel.MAX_HORIZON_MS,
                        requireEscapeAtEnd = true,
                        scoringMode = true,
                        inDangerMode = true,
                        invulnEndMs = invulnEndMs,
                        canPassBox = canPassBox,
                        avoidObstacles = false,
                        cellStaticScore = null,
                        safeDist = safeDist,
                        distToEnemy = distToEnemy,
                        localThreatDist = LOCAL_THREAT_DIST,
                        prevDirIdx = lastDirIdx,
                        dirInertiaBonus = params.dirInertiaBonus,
                        startBlockedMask = blockMask,
                        avoidOverwrite = if (hasAvoidOverwriteItems) avoidOverwriteItem else null,
                        dangerCrowdPenalty = activeDangerCrowd,
                        dirOrderSalt = -1,
                    )
                    if (selfCanEscape) {
                        val escapeDir = navigator.outBestDir
                        val escapeWp1 = navigator.outFirstWaypointCell
                        val escapeWp2 = navigator.outSecondWaypointCell
                        val escapeGoal = navigator.outGoalCell
                        val escapeFreedom = navigator.outBestEscapeDirs
                        // 须在二连泡前瞻覆写 simHazard 之前采集，避免误判新泡是否烧毁我方近身高价值道具
                        val burnsHighValueItem = wouldBurnHighValueGroundItem(
                            obs = obs,
                            sim = simHazard,
                            cols = cols,
                            selfRow = selfRow,
                            selfCol = selfCol,
                            newBombIdx = newBombIdx,
                        )

                        var newBoxesDestroyed = 0
                        var chippedBoxes = 0
                        for (c in 0 until cellCount) {
                            if (simHazard.terrain[c] == BotHazardModel.TERRAIN_BOX) {
                                if (simHazard.boxDestroyMs[c] < hazard.boxDestroyMs[c]) {
                                    newBoxesDestroyed++
                                } else if (simHazard.simBoxHp[c] < hazard.simBoxHp[c]) {
                                    chippedBoxes++
                                }
                            }
                        }

                        var killTraps = 0
                        var cornerTraps = 0
                        var compressCells = 0
                        var directHits = 0
                        var chainSurprises = 0
                        var minEnemyAfter = Int.MAX_VALUE
                        var closestEnemyIdx = -1

                        for (i in 0 until enemyCount) {
                            if (enemyTrapped[i]) continue
                            val eCell = enemyCells[i]
                            val after = navigator.countReachableSafeArea(
                                simHazard, eCell, enemySpeedLevel[i], tacticalHorizonMs,
                            )
                            if (after < minEnemyAfter) {
                                minEnemyAfter = after
                                closestEnemyIdx = i
                            }
                            val before = enemyReachBefore[i]
                            val delta = (before - after).coerceAtLeast(0)
                            compressCells += delta
                            if (before > 0 && after == 0) {
                                killTraps++
                            } else if (delta > 0 && after <= 3) {
                                cornerTraps++
                            }
                            if (simHazard.isCellHitByBomb(eCell, newBombIdx)) {
                                directHits++
                            }
                            if (hasAcceleratedChainHit(hazard, simHazard, eCell)) {
                                chainSurprises++
                            }
                        }

                        val spareBombsAfter = obs.selfBombCapacity - obs.selfActiveBombs - 1
                        var doubleTrapBonus = 0
                        if (spareBombsAfter >= 1 &&
                            killTraps == 0 &&
                            closestEnemyIdx >= 0 &&
                            minEnemyAfter in 1..8 &&
                            escapeDir in 0..3 &&
                            allyCount == 0
                        ) {
                            val nr = selfRow + BotHazardModel.DIR_DR[escapeDir]
                            val nc = selfCol + BotHazardModel.DIR_DC[escapeDir]
                            if (nr in 0 until rows && nc in 0 until cols) {
                                val followCell = nr * cols + nc
                                val followOk = simHazard.build(
                                    obs = obs,
                                    extraCell1 = selfCell,
                                    extraPower1 = obs.selfBombPower,
                                    extraFuseMs1 = fuseMs,
                                    extraOwner1 = obs.selfSlotId,
                                    extraCell2 = followCell,
                                    extraPower2 = obs.selfBombPower,
                                    extraFuseMs2 = fuseMs + stepMs,
                                    extraOwner2 = obs.selfSlotId,
                                )
                                if (followOk) {
                                    val afterTwo = navigator.countReachableSafeArea(
                                        simHazard,
                                        enemyCells[closestEnemyIdx],
                                        enemySpeedLevel[closestEnemyIdx],
                                        tacticalHorizonMs,
                                    )
                                    if (afterTwo == 0) {
                                        doubleTrapBonus = 950
                                    } else if (afterTwo < minEnemyAfter && afterTwo <= 2) {
                                        doubleTrapBonus = 420
                                    }
                                }
                            }
                        }

                        var walkCostSaved = 0
                        if (newBoxesDestroyed > 0 && walkCostBefore < INF_WALK_COST) {
                            computeWalkCostDijkstra(
                                simHazard,
                                cols,
                                cellCount,
                                allowBarbedWire = separatedByBarrier && obs.selfActiveItemKind == ActiveItemKind.SPRING,
                            )
                            walkCostSaved = (walkCostBefore - walkCost[selfCell]).coerceAtLeast(0)
                        }

                        val combatValue = killTraps * params.bombKillTrapScore +
                            cornerTraps * params.bombCornerScore +
                            compressCells * params.bombCompressPerCell +
                            directHits * params.bombDirectHitScore +
                            chainSurprises * params.bombChainSurpriseScore +
                            doubleTrapBonus

                        val enemyNearby = distToEnemy[selfCell] <= 5
                        val boxProgressHalfUnits = newBoxesDestroyed * 2 + chippedBoxes
                        val effectiveBoxHalfUnits = if (combatValue == 0 && enemyNearby && farmNeed < 0.25f && spareBombsAfter <= 0 && walkCostSaved == 0) {
                            0
                        } else if (combatValue == 0 && distToEnemy[selfCell] < INF_DIST && walkCostSaved == 0 && farmNeed < 0.15f) {
                            0
                        } else {
                            boxProgressHalfUnits
                        }

                        val boxValue = ((effectiveBoxHalfUnits * params.bombBoxBaseScore * (0.65f + 0.75f * farmNeed)) / 2f).toInt() +
                            walkCostSaved * 90

                        val totalBombScore = combatValue + boxValue
                        val minThreshold = if (escapeFreedom <= 1 && distToEnemy[selfCell] <= LOCAL_THREAT_DIST) 420 else 120
                        val eDistSelf = distToEnemy[selfCell]
                        val deferForNearHighValueItem = baseGoalCell >= 0 &&
                            baseGoalCell != selfCell &&
                            directItemValue[baseGoalCell] >= HIGH_VALUE_ITEM_PROTECT_SCORE &&
                            ((baseGoalArriveMs <= stepMs && eDistSelf > 2) ||
                                (baseGoalArriveMs <= stepMs * NEAR_ITEM_DEFER_BOMB_STEPS && eDistSelf > 4))
                        val allowItemProtect = if (eDistSelf <= 5) combatValue == 0 else combatValue < params.bombDirectHitScore
                        val protectItem = allowItemProtect && (burnsHighValueItem || deferForNearHighValueItem)

                        if (totalBombScore >= minThreshold && !protectItem) {
                            macroPlan.pendingPlaceBomb = true
                            macroPlan.setRailWaypoints(
                                firstDir = escapeDir,
                                firstWp = escapeWp1,
                                secondWp = escapeWp2,
                                goal = escapeGoal,
                                urgent = true,
                            )
                            chosenDir = escapeDir
                        }
                    }
                }
            }
        }

        // 5.5) 移动-再放泡规划（Move-Then-Bomb）
        val sealedNeedBreakout = distToEnemy[selfCell] == INF_DIST &&
            obs.selfActiveBombs == 0 &&
            itemField[selfCell] == 0
        val allowBoxBreakout = distToEnemy[selfCell] == INF_DIST || farmNeed >= 0.15f
        if (!urgentAction && !selfOnHazard && canPlaceBomb && !macroPlan.pendingPlaceBomb && allowBoxBreakout &&
            (chosenDir < 0 || sealedNeedBreakout)
        ) {
            if (planMoveToBombSite(
                    obs = obs,
                    selfCell = selfCell,
                    selfPosX = selfPosX,
                    selfPosY = selfPosY,
                    selfRemSubPx = selfRemSubPx,
                    speedLevel = speedLevel,
                    stepMs = stepMs,
                    canPassBox = canPassBox,
                    invulnEndMs = invulnEndMs,
                    farmNeed = farmNeed,
                    blockMask = blockMask,
                    walkCostBefore = walkCostBefore,
                    allowBarbedWire = allowWireWalk,
                    separatedByBarrier = separatedByBarrier,
                )
            ) {
                chosenDir = macroPlan.preferredFirstDir
            }
        }

        // 5.6) 主动推可移动箱子规划
        val hasOpenPathToEnemy = distToEnemy[selfCell] < INF_DIST
        if (!urgentAction && !selfOnHazard && !macroPlan.pendingPlaceBomb && !canPassBox && hazard.movableBoxCount > 0) {
            var hasTrappedTarget = false
            for (a in 0 until allyCount) {
                if (allyTrapped[a]) { hasTrappedTarget = true; break }
            }
            if (!hasTrappedTarget) {
                for (e in 0 until enemyCount) {
                    if (enemyTrapped[e]) { hasTrappedTarget = true; break }
                }
            }
            if (chosenDir < 0 || !hasOpenPathToEnemy || hasTrappedTarget) {
                if (pushPlanner.planPushBox(
                        obs = obs,
                        hazard = hazard,
                        simHazard = simHazard,
                        navigator = navigator,
                        selfCell = selfCell,
                        selfPosX = selfPosX,
                        selfPosY = selfPosY,
                        selfRemSubPx = selfRemSubPx,
                        speedLevel = speedLevel,
                        stepMs = stepMs,
                        invulnEndMs = invulnEndMs,
                        blockMask = blockMask,
                        hasOpenPathToEnemy = hasOpenPathToEnemy,
                        enemyCells = enemyCells,
                        enemyTrapped = enemyTrapped,
                        enemyCount = enemyCount,
                        allyCells = allyCells,
                        allyPosX = allyPosX,
                        allyPosY = allyPosY,
                        allyTrapped = allyTrapped,
                        allyCount = allyCount,
                        walkCostBefore = walkCostBefore,
                        hasChosenMove = chosenDir >= 0,
                    )
                ) {
                    var standClaimedByLeadAlly = false
                    for (a in 0 until allyCount) {
                        if (!allyTrapped[a] && allySlotIds[a] < obs.selfSlotId && allyCells[a] == pushPlanner.outStandCell) {
                            standClaimedByLeadAlly = true
                            break
                        }
                    }
                    if (!standClaimedByLeadAlly) {
                        macroPlan.setPushBox(
                            firstDir = pushPlanner.outFirstDir,
                            firstWp = pushPlanner.outFirstWaypointCell,
                            standCell = pushPlanner.outStandCell,
                            pushDirIdx = pushPlanner.outPushDirIdx,
                            mustBreakout = pushPlanner.outIsMustBreakout,
                        )
                        chosenDir = pushPlanner.outFirstDir
                    }
                }
            }
        }

        // 5.7) 主动道具进攻（飞镖狙爆）与战略弹簧鞋跨网
        if (!selfOnHazard && !macroPlan.pendingUseActiveItem) {
            if (obs.selfCanUseDartNow && obs.bombCount > 0) {
                val dartDir = activePlanner.planDartShotDir(
                    obs = obs,
                    hazard = hazard,
                    simHazard = simHazard,
                    selfCell = selfCell,
                    selfPosX = selfPosX,
                    selfPosY = selfPosY,
                    stepMs = stepMs,
                    invulnEndMs = invulnEndMs,
                    enemyCells = enemyCells,
                    enemyPosX = enemyPosX,
                    enemyPosY = enemyPosY,
                    enemyTrapped = enemyTrapped,
                    enemyCount = enemyCount,
                    allyCells = allyCells,
                    allyPosX = allyPosX,
                    allyPosY = allyPosY,
                    allyTrapped = allyTrapped,
                    allyCount = allyCount,
                )
                if (dartDir in 0..3) {
                    macroPlan.pendingUseActiveItem = true
                    macroPlan.pendingActiveItemDirIdx = dartDir
                    if (activePlanner.outDartBombId >= 0) {
                        pendingDartSimHazardActive = simHazard.build(
                            obs,
                            detonateBombId = activePlanner.outDartBombId,
                            detonateAtMs = activePlanner.outDartDelayMs,
                        )
                    }
                }
            }

            if (!macroPlan.pendingUseActiveItem && !urgentAction &&
                (!macroPlan.pendingPlaceBomb || separatedByBarrier) &&
                obs.selfActiveItemKind == ActiveItemKind.SPRING && obs.selfActiveItemCount > 0
            ) {
                val springFound = activePlanner.planStrategicSpringCrossing(
                    obs = obs,
                    hazard = hazard,
                    navigator = navigator,
                    selfCell = selfCell,
                    selfPosX = selfPosX,
                    selfPosY = selfPosY,
                    selfRemSubPx = selfRemSubPx,
                    speedLevel = speedLevel,
                    stepMs = stepMs,
                    invulnEndMs = invulnEndMs,
                    blockMask = blockMask,
                    enemyCells = enemyCells,
                    enemyTrapped = enemyTrapped,
                    enemyCount = enemyCount,
                    allyCells = allyCells,
                    allyTrapped = allyTrapped,
                    allyCount = allyCount,
                    avoidCells = if (hasAvoidOverwriteItems) avoidOverwriteItem else null,
                )
                if (springFound) {
                    if (activePlanner.outImmediateSpring) {
                        macroPlan.pendingPlaceBomb = false
                        macroPlan.pendingUseActiveItem = true
                        macroPlan.pendingActiveItemDirIdx = activePlanner.outDir
                        macroPlan.setIdle(urgent = true)
                    } else if (separatedByBarrier || (!macroPlan.pendingPlaceBomb && activePlanner.outScore >= 3_500)) {
                        macroPlan.pendingPlaceBomb = false
                        macroPlan.setRailWaypoints(
                            firstDir = activePlanner.outDir,
                            firstWp = activePlanner.outFirstWaypointCell,
                            secondWp = -1,
                            goal = activePlanner.outStandCell,
                            urgent = true,
                        )
                    }
                }
            }
        }
    }

    private fun planMoveToBombSite(
        obs: BattleObservationView,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        stepMs: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        farmNeed: Float,
        blockMask: Int,
        walkCostBefore: Int,
        allowBarbedWire: Boolean,
        separatedByBarrier: Boolean,
    ): Boolean {
        val cols = hazard.cols
        val cellCount = hazard.cellCount
        val selfRow = selfCell / cols
        val selfCol = selfCell % cols
        val selfSlotId = obs.selfSlotId
        val navDirSalt = if (untrappedAllyCount > 0) (selfTeamRank and 3) else -1
        val activeDangerCrowd = if (untrappedAllyCount > 0) dangerCrowdPenalty else null
        val power = obs.selfBombPower
        val fuseMs = (obs.bombFuseMs.toInt() - 150).coerceAtLeast(350)
        val maxEscapeSteps = ((fuseMs - 250) / stepMs.coerceAtLeast(100)).coerceIn(2, 10)

        val standCnt = navigator.computeSafeStandReachability(
            hazard = hazard,
            startCell = selfCell,
            startPosX = selfPosX,
            startPosY = selfPosY,
            startRemSubPx = selfRemSubPx,
            speedLevel = speedLevel,
            maxDist = MAX_BOMB_SITE_DIST,
            canPassBox = canPassBox,
            avoidObstacles = true,
            invulnEndMs = invulnEndMs,
            startBlockedMask = blockMask,
            avoidOverwrite = if (hasAvoidOverwriteItems) avoidOverwriteItem else null,
            dirOrderSalt = navDirSalt,
        )
        if (standCnt == 0) return false

        var candCount = 0
        for (qIdx in 0 until standCnt) {
            val cur = navigator.standQueue[qIdx]
            val d = navigator.standDist[cur]
            if (d <= 0 || hazard.bombAtCell[cur] >= 0 || hazard.isCellUnsafeEver(cur)) continue
            val hits = hazard.countNewBoxesHitAt(cur, power)
            if (hits <= 0 || !hazard.hasLocalEscapeForBomb(cur, power, maxEscapeSteps, canPassBox, avoidObstacles = false)) {
                continue
            }
            val cr = cur / cols
            val cc = cur % cols
            val selfManh = abs(cr - selfRow) + abs(cc - selfCol)
            var prio = hits * 280 - d * 150
            if (isBoxSiteClaimedByAlly(cr, cc, selfManh, selfSlotId, cols)) {
                prio -= 320
            }
            if (candCount < TOP_BOMB_CANDIDATES) {
                var pos = candCount
                while (pos > 0 && prio > topCandPriorities[pos - 1]) {
                    topCandPriorities[pos] = topCandPriorities[pos - 1]
                    topCandCells[pos] = topCandCells[pos - 1]
                    pos--
                }
                topCandPriorities[pos] = prio
                topCandCells[pos] = cur
                candCount++
            } else if (prio > topCandPriorities[TOP_BOMB_CANDIDATES - 1]) {
                var pos = TOP_BOMB_CANDIDATES - 1
                while (pos > 0 && prio > topCandPriorities[pos - 1]) {
                    topCandPriorities[pos] = topCandPriorities[pos - 1]
                    topCandCells[pos] = topCandCells[pos - 1]
                    pos--
                }
                topCandPriorities[pos] = prio
                topCandCells[pos] = cur
            }
        }
        if (candCount == 0) return false

        var bestCand = -1
        var bestScore = Int.MIN_VALUE
        val flameMs = obs.flameWindowMs.toInt()

        for (i in 0 until candCount) {
            val cand = topCandCells[i]
            val dist = navigator.standDist[cand]
            val arriveMs = navigator.standArriveMs[cand]
            if (arriveMs >= BotHazardModel.MAX_HORIZON_MS - flameMs - 400) continue
            val totalFuseMs = (arriveMs + fuseMs).coerceAtMost(BotHazardModel.MAX_HORIZON_MS - flameMs)
            val fullHorizonMs = (totalFuseMs + flameMs + 100).coerceAtMost(BotHazardModel.MAX_HORIZON_MS)

            if (!simHazard.build(
                    obs = obs,
                    extraCell1 = cand,
                    extraPower1 = power,
                    extraFuseMs1 = totalFuseMs,
                    extraOwner1 = obs.selfSlotId,
                )
            ) {
                continue
            }
            val newBombIdx = simHazard.bombCount - 1
            computeSafeDistBfs(simHazard, cols, cellCount, canPassBox, stepMs)

            var hurtsAlly = wouldBurnCriticalGroundItem(obs, simHazard, cols, newBombIdx, separatedByBarrier) ||
                wouldBurnHighValueGroundItem(obs, simHazard, cols, selfCell / cols, selfCell % cols, newBombIdx)
            if (!hurtsAlly) {
                for (a in 0 until allyCount) {
                    val aCell = allyCells[a]
                    if (!isAffectedByNewBomb(hazard, simHazard, aCell, newBombIdx)) continue
                    if (allyTrapped[a]) {
                        hurtsAlly = true
                        break
                    }
                    val allyOk = navigator.searchTacticalOrEscape(
                        hazard = simHazard,
                        startCell = aCell,
                        startMs = 0,
                        startPosX = allyPosX[a],
                        startPosY = allyPosY[a],
                        startRemSubPx = 0L,
                        speedLevel = DEFAULT_ALLY_SPEED_LEVEL,
                        minEvalMs = fullHorizonMs,
                        maxSearchMs = BotHazardModel.MAX_HORIZON_MS,
                        requireEscapeAtEnd = true,
                        scoringMode = false,
                        inDangerMode = true,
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
                    if (!allyOk) {
                        hurtsAlly = true
                        break
                    }
                }
            }
            if (hurtsAlly) continue

            val selfCanEscape = navigator.searchTacticalOrEscape(
                hazard = simHazard,
                startCell = cand,
                startMs = arriveMs,
                startPosX = -1,
                startPosY = -1,
                startRemSubPx = 0L,
                speedLevel = speedLevel,
                minEvalMs = arriveMs,
                maxSearchMs = BotHazardModel.MAX_HORIZON_MS,
                requireEscapeAtEnd = true,
                scoringMode = true,
                inDangerMode = true,
                invulnEndMs = invulnEndMs,
                canPassBox = canPassBox,
                avoidObstacles = false,
                cellStaticScore = null,
                safeDist = safeDist,
                distToEnemy = distToEnemy,
                localThreatDist = LOCAL_THREAT_DIST,
                prevDirIdx = -1,
                dirInertiaBonus = 0,
                startBlockedMask = 0,
                avoidOverwrite = if (hasAvoidOverwriteItems) avoidOverwriteItem else null,
                dangerCrowdPenalty = activeDangerCrowd,
                dirOrderSalt = -1,
            )
            if (!selfCanEscape) continue
            val escapeFreedom = navigator.outBestEscapeDirs

            var newBoxesDestroyed = 0
            var chippedBoxes = 0
            for (c in 0 until cellCount) {
                if (simHazard.terrain[c] == BotHazardModel.TERRAIN_BOX) {
                    if (simHazard.boxDestroyMs[c] < hazard.boxDestroyMs[c]) {
                        newBoxesDestroyed++
                    } else if (simHazard.simBoxHp[c] < hazard.simBoxHp[c]) {
                        chippedBoxes++
                    }
                }
            }
            val boxProgressHalfUnits = newBoxesDestroyed * 2 + chippedBoxes
            if (boxProgressHalfUnits == 0) continue

            var walkSaved = 0
            if (newBoxesDestroyed > 0 && walkCostBefore < INF_WALK_COST) {
                computeWalkCostDijkstra(simHazard, cols, cellCount, allowBarbedWire = allowBarbedWire)
                walkSaved = (walkCostBefore - walkCost[selfCell]).coerceAtLeast(0)
            }
            val boxValue = ((boxProgressHalfUnits * params.bombBoxBaseScore * (0.65f + 0.75f * farmNeed)) / 2f).toInt() +
                walkSaved * 90
            val minThreshold = if (escapeFreedom <= 1 && distToEnemy[cand] <= LOCAL_THREAT_DIST) 420 else 120
            if (boxValue < minThreshold) continue

            val cr = cand / cols
            val cc = cand % cols
            var candScore = 1000 + boxValue - dist * 130 - allyCrowdPenalty[cand]
            if (isBoxSiteClaimedByAlly(cr, cc, abs(cr - selfRow) + abs(cc - selfCol), selfSlotId, cols)) {
                candScore -= 380
            }
            if (candScore > bestScore) {
                bestScore = candScore
                bestCand = cand
            }
        }

        if (bestCand < 0) return false
        val firstDir = navigator.standFirstDir[bestCand]
        if (firstDir !in 0..3) return false
        macroPlan.setRailWaypoints(
            firstDir = firstDir,
            firstWp = navigator.standFirstWaypoint[bestCand],
            secondWp = -1,
            goal = bestCand,
            urgent = false,
        )
        return true
    }

    private fun ensureBuffers(cellCount: Int) {
        if (bufCells >= cellCount) return
        bufCells = cellCount
        itemField = IntArray(cellCount)
        directItemValue = IntArray(cellCount)
        rawItemValue = IntArray(cellCount)
        avoidOverwriteItem = BooleanArray(cellCount)
        boxField = IntArray(cellCount)
        interceptField = IntArray(cellCount)
        distToEnemy = IntArray(cellCount)
        walkCost = IntArray(cellCount)
        walkVisited = BooleanArray(cellCount)
        safeDist = IntArray(cellCount)
        cellStaticScore = IntArray(cellCount)
        allyCrowdPenalty = IntArray(cellCount)
        dangerCrowdPenalty = IntArray(cellCount)
        bfsQueue = IntArray(cellCount)
        bfsInQueue = BooleanArray(cellCount)
        enemyBfsDist = IntArray(cellCount)
    }

    private fun updateStallDetector(obs: BattleObservationView, selfCell: Int, nowMs: Long) {
        val curDir = BotHazardModel.dirToIndex(plannedMove)
        if (curDir < 0) {
            stallTrackDir = -1
            stallTrackPosX = obs.selfPosX
            stallTrackPosY = obs.selfPosY
            stallTrackSinceMs = nowMs
            return
        }
        val movedPx = abs(obs.selfPosX - stallTrackPosX) + abs(obs.selfPosY - stallTrackPosY)
        if (curDir != stallTrackDir || movedPx >= 2) {
            stallTrackDir = curDir
            stallTrackPosX = obs.selfPosX
            stallTrackPosY = obs.selfPosY
            stallTrackSinceMs = nowMs
            return
        }
        val spd = obs.selfSpeedPxPerSec.coerceAtLeast(60L)
        var thresholdMs = ((40_000L / spd) + 120L).coerceIn(260L, 600L)
        if (pushPlanner.isActivePushInProgress(obs, obs.selfGridRow, obs.selfGridCol, curDir)) {
            thresholdMs = max(thresholdMs, obs.boxPushHoldMs + 500L)
        }
        if (nowMs - stallTrackSinceMs >= thresholdMs) {
            blockedCell = selfCell
            blockedDir = curDir
            blockedUntilMs = nowMs + 1_000L
            lastPlanAtMs = nowMs - params.replanIntervalMs
            stallTrackSinceMs = nowMs
        }
    }

    private fun computeFarmNeed(obs: BattleObservationView): Float {
        val bombRatio = (obs.selfBombCapacity.toFloat() / min(obs.selfMaxBombCapacity, 4).coerceAtLeast(1)).coerceIn(0f, 1f)
        val powerRatio = (obs.selfBombPower.toFloat() / min(obs.selfMaxBombPower, 4).coerceAtLeast(1)).coerceIn(0f, 1f)
        val speedGap = (obs.selfMaxSpeedLevel - obs.selfSpeedLevel).coerceAtLeast(0)
        val speedRatio = (1f - speedGap / 3f).coerceIn(0f, 1f)
        val progress = 0.45f * bombRatio + 0.30f * powerRatio + 0.25f * speedRatio
        return (1f - progress).coerceIn(0f, 1f)
    }

    private fun marginalItemValue(
        obs: BattleObservationView,
        cat: BattleItemCategory,
        itemType: Int,
        separatedByBarrier: Boolean,
    ): Int {
        if (obs.selfCannotEatItem) return 0
        val heldKind = obs.selfActiveItemKind
        val heldCount = obs.selfActiveItemCount
        val groundKind = BattleAttrCatalog.activeItemKind(itemType)
        if (separatedByBarrier && heldKind == ActiveItemKind.SPRING && heldCount > 0 &&
            ((BattleAttrCatalog.isPocketActiveItem(itemType) && groundKind != ActiveItemKind.SPRING) ||
                cat == BattleItemCategory.VEHICLE)
        ) {
            return 0
        }
        if (heldKind in SUPPORTED_ACTIVE_KINDS && heldCount > 0 && groundKind == ActiveItemKind.OTHER) {
            return 0
        }
        return when (cat) {
            BattleItemCategory.BOMB -> {
                val cur = obs.selfBombCapacity
                if (cur >= obs.selfMaxBombCapacity) 0
                else when (cur) {
                    1 -> 2500
                    2 -> 2000
                    3 -> 1500
                    4 -> 1000
                    else -> 600
                }
            }
            BattleItemCategory.SPEED -> {
                val gap = obs.selfMaxSpeedLevel - obs.selfSpeedLevel
                if (gap <= 0) 0
                else when {
                    gap >= 3 -> 2400
                    gap == 2 -> 1850
                    else -> 1300
                }
            }
            BattleItemCategory.MAX_SPEED -> if (obs.selfSpeedLevel < obs.selfMaxSpeedLevel) 2700 else 0
            BattleItemCategory.POWER -> {
                val cur = obs.selfBombPower
                if (cur >= obs.selfMaxBombPower) 0
                else when (cur) {
                    1 -> 2100
                    2 -> 1700
                    3 -> 1250
                    4 -> 850
                    else -> 450
                }
            }
            BattleItemCategory.MAX_POWER -> if (obs.selfBombPower < obs.selfMaxBombPower) 2550 else 0
            BattleItemCategory.SUPERMAN ->
                if (obs.selfBombCapacity < obs.selfMaxBombCapacity ||
                    obs.selfBombPower < obs.selfMaxBombPower ||
                    (!obs.selfIsRiding && obs.selfSpeedLevel < obs.selfMaxSpeedLevel)
                ) 650 else 0
            BattleItemCategory.RED_DEVIL -> when {
                obs.selfSpeedLevel < obs.selfMaxSpeedLevel && !obs.selfCanKick -> 2950
                obs.selfSpeedLevel < obs.selfMaxSpeedLevel -> 2700
                !obs.selfCanKick -> 1100
                else -> 0
            }
            BattleItemCategory.VEHICLE -> {
                if (obs.selfIsRiding) return 0
                val ship = BattleAttrCatalog.shipSpecForItem(itemType)
                if (ship == null) 1400
                else {
                    val shipPx = BattleAttrCatalog.speedLevelToPxPerSec(ship.speedLevel)
                    when {
                        ship.canPassBox -> 2500
                        shipPx >= obs.selfSpeedPxPerSec -> 2100
                        else -> 700
                    }
                }
            }
            BattleItemCategory.SPRING -> when {
                separatedByBarrier && heldKind != ActiveItemKind.SPRING -> 4500
                separatedByBarrier && heldCount < 2 -> 2200
                heldKind == ActiveItemKind.NONE -> 1350
                heldKind == ActiveItemKind.SPRING && heldCount < 3 -> 550
                else -> 450
            }
            BattleItemCategory.SHIELD -> when {
                heldKind == ActiveItemKind.NONE -> 2400
                heldKind == ActiveItemKind.DART -> 1350
                heldKind == ActiveItemKind.SPRING -> 950
                heldKind == ActiveItemKind.SHIELD && heldCount < 2 -> 950
                heldKind == ActiveItemKind.SHIELD -> 0
                else -> 450
            }
            BattleItemCategory.NEEDLE -> when {
                heldKind == ActiveItemKind.NONE -> 2350
                heldKind == ActiveItemKind.NEEDLE -> 0
                heldKind == ActiveItemKind.DART -> 1250
                heldKind == ActiveItemKind.SPRING -> 900
                else -> 300
            }
            BattleItemCategory.DART -> when {
                heldKind == ActiveItemKind.NONE -> 1200
                heldKind == ActiveItemKind.DART && heldCount < 3 -> 450
                else -> 250
            }
            BattleItemCategory.KICK -> if (!obs.selfCanKick) 1100 else 0
            BattleItemCategory.PUNCH -> if (!obs.selfCanPunch) 950 else 0
            BattleItemCategory.SPECIAL -> if (heldKind in SUPPORTED_ACTIVE_KINDS && heldCount > 0) 0 else 400
            BattleItemCategory.LUCCI,
            BattleItemCategory.OTHER -> 0
        }
    }

    private fun buildMarginalItemField(
        obs: BattleObservationView,
        cols: Int,
        cellCount: Int,
        stepMs: Int,
        separatedByBarrier: Boolean,
    ) {
        itemField.fill(0, 0, cellCount)
        directItemValue.fill(0, 0, cellCount)
        rawItemValue.fill(0, 0, cellCount)
        avoidOverwriteItem.fill(false, 0, cellCount)
        hasAvoidOverwriteItems = false
        if (obs.selfCannotEatItem) return
        val selfRow = obs.selfGridRow
        val selfCol = obs.selfGridCol
        val selfSlotId = obs.selfSlotId
        val heldKind = obs.selfActiveItemKind
        val heldCount = obs.selfActiveItemCount
        bfsInQueue.fill(false, 0, cellCount)
        var head = 0
        var tail = 0
        var qSize = 0
        val n = obs.groundItemCount
        for (i in 0 until n) {
            val r = obs.groundItemRowAt(i)
            val c = obs.groundItemColAt(i)
            if (!obs.inBounds(r, c)) continue
            val cell = r * cols + c
            if (hazard.terrain[cell] != BotHazardModel.TERRAIN_EMPTY &&
                hazard.terrain[cell] != BotHazardModel.TERRAIN_BREAKING_BOX
            ) continue
            val cat = obs.groundItemCategoryAt(i)
            val itemType = obs.groundItemTypeAt(i)
            val groundKind = BattleAttrCatalog.activeItemKind(itemType)
            val overwritesCriticalSpring = separatedByBarrier && heldKind == ActiveItemKind.SPRING && heldCount > 0 &&
                ((BattleAttrCatalog.isPocketActiveItem(itemType) && groundKind != ActiveItemKind.SPRING) ||
                    cat == BattleItemCategory.VEHICLE)
            val overwritesWithUnsupported = heldKind in SUPPORTED_ACTIVE_KINDS && heldCount > 0 &&
                groundKind == ActiveItemKind.OTHER
            if (overwritesCriticalSpring || overwritesWithUnsupported) {
                avoidOverwriteItem[cell] = true
                hasAvoidOverwriteItems = true
                continue
            }
            val rawVal = marginalItemValue(obs, cat, itemType, separatedByBarrier)
            if (rawVal <= 0) continue
            if (!hazard.isCellUnsafeEver(cell) && rawVal > rawItemValue[cell]) {
                rawItemValue[cell] = rawVal
            }
            var value = rawVal
            if (untrappedAllyCount > 0) {
                val selfManh = abs(r - selfRow) + abs(c - selfCol)
                var closerAllyDist = INF_DIST
                for (a in 0 until allyCount) {
                    if (allyTrapped[a] || allyCannotEatItem[a]) continue
                    val ac = allyCells[a]
                    val dAlly = abs(r - ac / cols) + abs(c - ac % cols)
                    val allyPriority = dAlly < selfManh || (dAlly == selfManh && allySlotIds[a] < selfSlotId)
                    if (allyPriority && dAlly < closerAllyDist) {
                        closerAllyDist = dAlly
                    }
                }
                if (closerAllyDist < INF_DIST) {
                    value = when {
                        closerAllyDist <= 2 && selfManh > closerAllyDist -> (value * 20) / 100
                        closerAllyDist <= 2 -> (value * 30) / 100
                        else -> (value * 40) / 100
                    }
                }
            }
            if (value <= 0) continue
            if (!hazard.isCellUnsafeEver(cell) && value > directItemValue[cell]) {
                directItemValue[cell] = value
            }
            val danger = obs.dangerAt(r, c)
            val adjValue = if (danger in 0..stepMs) value / 3 else value
            if (adjValue > itemField[cell]) {
                itemField[cell] = adjValue
                if (!bfsInQueue[cell]) {
                    bfsInQueue[cell] = true
                    bfsQueue[tail] = cell
                    tail = if (tail + 1 == cellCount) 0 else tail + 1
                    qSize++
                }
            }
        }
        val rows = hazard.rows
        val decay = params.itemDecayPerStep
        while (qSize > 0) {
            val cur = bfsQueue[head]
            head = if (head + 1 == cellCount) 0 else head + 1
            qSize--
            bfsInQueue[cur] = false
            val nextVal = itemField[cur] - decay
            if (nextVal <= 0) continue
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                val nt = hazard.terrain[nCell]
                if ((nt == BotHazardModel.TERRAIN_EMPTY || nt == BotHazardModel.TERRAIN_BREAKING_BOX) &&
                    hazard.bombAtCell[nCell] < 0 &&
                    nextVal > itemField[nCell]
                ) {
                    itemField[nCell] = nextVal
                    if (!bfsInQueue[nCell]) {
                        bfsInQueue[nCell] = true
                        bfsQueue[tail] = nCell
                        tail = if (tail + 1 == cellCount) 0 else tail + 1
                        qSize++
                    }
                }
            }
        }
    }

    private fun buildBoxYieldField(
        obs: BattleObservationView,
        cols: Int,
        cellCount: Int,
        farmNeed: Float,
        stepMs: Int,
        canPassBox: Boolean,
    ) {
        boxField.fill(0, 0, cellCount)
        if (obs.selfActiveBombs >= obs.selfBombCapacity) return
        bfsInQueue.fill(false, 0, cellCount)
        val power = obs.selfBombPower
        val selfRow = obs.selfGridRow
        val selfCol = obs.selfGridCol
        val selfSlotId = obs.selfSlotId
        val fuseMs = (obs.bombFuseMs.toInt() - 150).coerceAtLeast(350)
        val maxEscapeSteps = ((fuseMs - 250) / stepMs.coerceAtLeast(100)).coerceIn(2, 10)
        val scale = (0.35f + 0.95f * farmNeed) * (params.boxFarmWeightPct / 100f)
        var head = 0
        var tail = 0
        var qSize = 0
        for (cell in 0 until cellCount) {
            val tc = hazard.terrain[cell]
            if ((tc != BotHazardModel.TERRAIN_EMPTY && tc != BotHazardModel.TERRAIN_BREAKING_BOX) ||
                hazard.bombAtCell[cell] >= 0
            ) continue
            val hits = hazard.countNewBoxesHitAt(cell, power)
            if (hits <= 0) continue
            if (!hazard.hasLocalEscapeForBomb(cell, power, maxEscapeSteps, canPassBox, avoidObstacles = false)) continue
            val base = when (hits) {
                1 -> 460
                2 -> 960
                3 -> 1420
                else -> 1820
            }
            var score = (base * scale).toInt()
            if (untrappedAllyCount > 0) {
                val r = cell / cols
                val c = cell % cols
                if (isBoxSiteClaimedByAlly(r, c, abs(r - selfRow) + abs(c - selfCol), selfSlotId, cols)) {
                    score = (score * 45) / 100
                }
            }
            if (score > boxField[cell]) {
                boxField[cell] = score
                if (!bfsInQueue[cell]) {
                    bfsInQueue[cell] = true
                    bfsQueue[tail] = cell
                    tail = if (tail + 1 == cellCount) 0 else tail + 1
                    qSize++
                }
            }
        }
        val rows = hazard.rows
        while (qSize > 0) {
            val cur = bfsQueue[head]
            head = if (head + 1 == cellCount) 0 else head + 1
            qSize--
            bfsInQueue[cur] = false
            val nextVal = boxField[cur] - 180
            if (nextVal <= 0) continue
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                val nt = hazard.terrain[nCell]
                if ((nt == BotHazardModel.TERRAIN_EMPTY || nt == BotHazardModel.TERRAIN_BREAKING_BOX) &&
                    hazard.bombAtCell[nCell] < 0 &&
                    nextVal > boxField[nCell]
                ) {
                    boxField[nCell] = nextVal
                    if (!bfsInQueue[nCell]) {
                        bfsInQueue[nCell] = true
                        bfsQueue[tail] = nCell
                        tail = if (tail + 1 == cellCount) 0 else tail + 1
                        qSize++
                    }
                }
            }
        }
    }

    private fun buildEnemyInterceptField(
        selfSlotId: Int,
        selfRow: Int,
        selfCol: Int,
        cols: Int,
        cellCount: Int,
        stepMs: Int,
    ) {
        interceptField.fill(0, 0, cellCount)
        val rows = hazard.rows
        val maxBfsDepth = if (untrappedAllyCount > 0) 6 else 5
        val maxScoreDist = if (untrappedAllyCount > 0) 5 else 4
        for (i in 0 until enemyCount) {
            if (enemyTrapped[i]) continue
            val ec = enemyCells[i]
            val er = ec / cols
            val ecol = ec % cols

            // 找到距离该敌人最近的存活未受困队友，用于构造对侧钳形包夹势场
            var refAllyIdx = -1
            if (untrappedAllyCount > 0) {
                var bestAllyDist = Int.MAX_VALUE
                for (a in 0 until allyCount) {
                    if (allyTrapped[a]) continue
                    val ac = allyCells[a]
                    val d = abs(ac / cols - er) + abs(ac % cols - ecol)
                    if (d < bestAllyDist) {
                        bestAllyDist = d
                        refAllyIdx = a
                    }
                }
            }

            enemyBfsDist.fill(INF_DIST, 0, cellCount)
            enemyBfsDist[ec] = 0
            var head = 0
            var tail = 0
            bfsQueue[tail++] = ec
            while (head < tail) {
                val cur = bfsQueue[head++]
                val dist = enemyBfsDist[cur]
                if (dist >= maxBfsDepth) continue
                val r = cur / cols
                val c = cur % cols
                for (d in 0 until 4) {
                    val nr = r + BotHazardModel.DIR_DR[d]
                    val nc = c + BotHazardModel.DIR_DC[d]
                    if (nr !in 0 until rows || nc !in 0 until cols) continue
                    val nCell = nr * cols + nc
                    if (enemyBfsDist[nCell] != INF_DIST) continue
                    val nt = hazard.terrain[nCell]
                    if ((nt != BotHazardModel.TERRAIN_EMPTY && nt != BotHazardModel.TERRAIN_BREAKING_BOX) ||
                        hazard.bombAtCell[nCell] >= 0
                    ) continue
                    enemyBfsDist[nCell] = dist + 1
                    bfsQueue[tail++] = nCell
                }
            }

            for (k in 1 until tail) {
                val cell = bfsQueue[k]
                val d = enemyBfsDist[cell]
                if (d !in 1..maxScoreDist) continue
                val exits = hazard.countEscapeDirsAtMs(cell, 0, stepMs, canPassBox = false, avoidObstacles = false)
                var bonus = if (d <= 4) (params.interceptBonus - d * 75) else 90
                if (d <= 4 && exits in 1..2) {
                    bonus += params.chokepointBonus
                }
                if (refAllyIdx >= 0) {
                    val ar = allyCells[refAllyIdx] / cols
                    val ac = allyCells[refAllyIdx] % cols
                    val isWingman = selfSlotId > allySlotIds[refAllyIdx]
                    val r = cell / cols
                    val c = cell % cols
                    val vcr = r - er
                    val vcc = c - ecol
                    val vay = ar - er
                    val vax = ac - ecol
                    if (vay != 0 || vax != 0) {
                        val dot = vay * vcr + vax * vcc
                        val cross = vay * vcc - vax * vcr
                        val cellSafe = !hazard.isCellUnsafeEver(cell)
                        when {
                            dot < 0 -> if (d >= 2 && cellSafe) bonus += PINCER_OPPOSITE_BONUS
                            dot == 0 -> if (d >= 2 && cellSafe) bonus += PINCER_FLANK_BONUS
                            else -> {
                                val allyNearSelf = abs(selfRow - ar) + abs(selfCol - ac) <= 3
                                val cellNearAlly = abs(r - ar) + abs(c - ac) <= 2
                                if (allyNearSelf) {
                                    val preferPosCross = (selfTeamRank and 1) == 1
                                    if ((preferPosCross && cross > 0) || (!preferPosCross && cross < 0)) {
                                        if (cellSafe) bonus += 130
                                    } else if (cross == 0 && isWingman) {
                                        bonus = 0
                                    } else if (isWingman) {
                                        bonus = (bonus - 160).coerceAtLeast(0)
                                    }
                                } else if (cellNearAlly && isWingman) {
                                    bonus = (bonus - 200).coerceAtLeast(0)
                                }
                            }
                        }
                    } else {
                        val prefHoriz = (selfTeamRank and 1) == 0
                        if ((prefHoriz && abs(vcc) >= abs(vcr)) || (!prefHoriz && abs(vcr) > abs(vcc))) {
                            if (!hazard.isCellUnsafeEver(cell)) bonus += 80
                        }
                    }
                    if (enemyTargetOffset[i] > 0) {
                        bonus /= 2
                    }
                }
                if (bonus > interceptField[cell]) {
                    interceptField[cell] = bonus
                }
            }
        }
    }

    private fun collectEntities(obs: BattleObservationView, cols: Int) {
        enemyCount = 0
        allyCount = 0
        untrappedAllyCount = 0
        selfTeamRank = 0
        val selfSlot = obs.selfSlotId
        val selfTeam = obs.selfTeamId
        for (slot in 0 until MAX_SESSION_SLOTS) {
            if (slot == selfSlot || !obs.slotHasSeat(slot) || !obs.slotIsAlive(slot)) continue
            val r = obs.slotGridRow(slot)
            val c = obs.slotGridCol(slot)
            if (!obs.inBounds(r, c)) continue
            val cell = r * cols + c
            if (obs.slotTeamId(slot) == selfTeam) {
                val trapped = obs.slotIsTrapped(slot)
                val px = obs.slotPosX(slot)
                val py = obs.slotPosY(slot)
                val prevX = prevSlotPosX[slot]
                val prevY = prevSlotPosY[slot]
                var moveDir = -1
                if (prevX != Int.MIN_VALUE && (px != prevX || py != prevY)) {
                    val dpx = px - prevX
                    val dpy = py - prevY
                    moveDir = if (abs(dpx) >= abs(dpy)) {
                        if (dpx < 0) 0 else 2
                    } else {
                        if (dpy < 0) 1 else 3
                    }
                    prevSlotDirIdx[slot] = moveDir
                    prevSlotMovedAtMs[slot] = obs.nowMs
                } else if (obs.nowMs - prevSlotMovedAtMs[slot] <= 70L) {
                    moveDir = prevSlotDirIdx[slot]
                }
                prevSlotPosX[slot] = px
                prevSlotPosY[slot] = py

                allySlotIds[allyCount] = slot
                allyCells[allyCount] = cell
                allyPosX[allyCount] = px
                allyPosY[allyCount] = py
                allyTrapped[allyCount] = trapped
                allyTrappedRemMs[allyCount] = obs.slotTrappedRemainingMs(slot)
                allyFacingDirIdx[allyCount] = BotHazardModel.dirToIndex(obs.slotFacingDir(slot))
                allyMovingDirIdx[allyCount] = moveDir
                allyCannotEatItem[allyCount] = obs.slotCannotEatItem(slot)
                if (!trapped) {
                    untrappedAllyCount++
                    if (slot < selfSlot) selfTeamRank++
                }
                allyCount++
            } else {
                enemyCells[enemyCount] = cell
                enemyPosX[enemyCount] = obs.slotPosX(slot)
                enemyPosY[enemyCount] = obs.slotPosY(slot)
                enemyTrapped[enemyCount] = obs.slotIsTrapped(slot)
                enemyTrappedRemMs[enemyCount] = obs.slotTrappedRemainingMs(slot)
                val eSpeed = obs.slotSpeedLevel(slot)
                enemySpeedLevel[enemyCount] = eSpeed
                enemyCanPassBox[enemyCount] = obs.slotCanPassBox(slot)
                var canDrop = !obs.slotIsTrapped(slot) &&
                    !obs.slotIsSpringJumping(slot) &&
                    obs.slotActiveBombs(slot) < obs.slotBombCapacity(slot)
                if (!canDrop && !obs.slotIsTrapped(slot) && !obs.slotIsSpringJumping(slot) && obs.slotBombCapacity(slot) > 0) {
                    val reloadWindowMs = BotHazardModel.stepTimeMs(eSpeed) * 2
                    for (b in 0 until hazard.bombCount) {
                        if (hazard.bombOwner[b] == slot && hazard.bombExplodeMs[b] <= reloadWindowMs) {
                            canDrop = true
                            break
                        }
                    }
                }
                enemyCanDropSoon[enemyCount] = canDrop
                enemyCount++
            }
        }
    }

    private fun searchBaseWithOverwriteFallback(
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        inDangerMode: Boolean,
        selfOnHazard: Boolean,
        invulnEndMs: Int,
        canPassBox: Boolean,
        startBlockedMask: Int,
        originEdgeBlockedMask: Int,
        activeDirectItems: IntArray?,
    ): Boolean {
        val staticScores = if (!inDangerMode) cellStaticScore else null
        val activeFirstDirPen = when {
            untrappedAllyCount <= 0 -> null
            inDangerMode -> dangerFirstDirPenalty
            else -> teamFirstDirPenalty
        }
        val activeDangerCrowd = if (untrappedAllyCount > 0) dangerCrowdPenalty else null
        val navDirSalt = if (untrappedAllyCount > 0 && (!inDangerMode || hasCloseUntrappedAlly)) (selfTeamRank and 3) else -1
        val found = navigator.searchTacticalOrEscape(
            hazard = hazard,
            startCell = selfCell,
            startMs = 0,
            startPosX = selfPosX,
            startPosY = selfPosY,
            startRemSubPx = selfRemSubPx,
            speedLevel = speedLevel,
            minEvalMs = 0,
            maxSearchMs = BotHazardModel.MAX_HORIZON_MS,
            requireEscapeAtEnd = false,
            scoringMode = true,
            inDangerMode = inDangerMode,
            invulnEndMs = invulnEndMs,
            canPassBox = canPassBox,
            avoidObstacles = !inDangerMode,
            cellStaticScore = staticScores,
            safeDist = safeDist,
            distToEnemy = distToEnemy,
            localThreatDist = LOCAL_THREAT_DIST,
            prevDirIdx = lastDirIdx,
            dirInertiaBonus = params.dirInertiaBonus,
            startBlockedMask = startBlockedMask,
            originEdgeBlockedMask = originEdgeBlockedMask,
            avoidOverwrite = if (hasAvoidOverwriteItems) avoidOverwriteItem else null,
            directItemValue = activeDirectItems,
            firstDirPenalty = activeFirstDirPen,
            dangerCrowdPenalty = activeDangerCrowd,
            dirOrderSalt = navDirSalt,
        )
        if (found || !hasAvoidOverwriteItems) return found
        return navigator.searchTacticalOrEscape(
            hazard = hazard,
            startCell = selfCell,
            startMs = 0,
            startPosX = selfPosX,
            startPosY = selfPosY,
            startRemSubPx = selfRemSubPx,
            speedLevel = speedLevel,
            minEvalMs = 0,
            maxSearchMs = BotHazardModel.MAX_HORIZON_MS,
            requireEscapeAtEnd = false,
            scoringMode = true,
            inDangerMode = inDangerMode,
            invulnEndMs = invulnEndMs,
            canPassBox = canPassBox,
            avoidObstacles = !inDangerMode,
            cellStaticScore = staticScores,
            safeDist = safeDist,
            distToEnemy = distToEnemy,
            localThreatDist = LOCAL_THREAT_DIST,
            prevDirIdx = lastDirIdx,
            dirInertiaBonus = params.dirInertiaBonus,
            startBlockedMask = startBlockedMask,
            originEdgeBlockedMask = originEdgeBlockedMask,
            avoidOverwrite = null,
            directItemValue = activeDirectItems,
            firstDirPenalty = activeFirstDirPen,
            dangerCrowdPenalty = activeDangerCrowd,
            dirOrderSalt = navDirSalt,
        )
    }

    private fun plannedExitDirFromSelf(selfRow: Int, selfCol: Int, cols: Int): Int {
        if (macroPlan.mode != MacroPlan.Mode.RAIL_WAYPOINTS) return -1
        val selfCell = selfRow * cols + selfCol
        val nextCell = if (macroPlan.firstWaypointCell >= 0 && macroPlan.firstWaypointCell != selfCell) {
            macroPlan.firstWaypointCell
        } else {
            macroPlan.secondWaypointCell
        }
        if (nextCell < 0) return -1
        val dr = nextCell / cols - selfRow
        val dc = nextCell % cols - selfCol
        return when {
            dr == 0 && dc == -1 -> 0
            dr == -1 && dc == 0 -> 1
            dr == 0 && dc == 1 -> 2
            dr == 1 && dc == 0 -> 3
            else -> -1
        }
    }

    /**
     * 非紧急巡航期单行道反夹杀风险掩码：
     * 当角色正踩在/重叠一颗尚未爆炸的水泡（离开后背后立即固化成墙）时，若沿方向 `d` 跨出水泡会直接进入无侧向出口的单行道，
     * 且在抵达首个侧向岔口前存在可立即（或极快恢复）放泡的活跃敌人能先于我方前缘探入而落泡封口，则屏蔽方向 `d` 的出边。
     */
    private fun computeCorridorSandwichBlockMask(
        rows: Int,
        cols: Int,
        selfRow: Int,
        selfCol: Int,
        selfPosX: Int,
        selfPosY: Int,
        speedLevel: Int,
        stepMs: Int,
        canPassBox: Boolean,
    ): Int {
        val cellPx = SimConfig.CELL_PX
        val inset = SimConfig.BOMB_COLLISION_INSET_PX
        val hasPose = selfPosX != 0 || selfPosY != 0
        val effX = if (hasPose) selfPosX else BotHazardModel.cellCenterX(selfCol)
        val effY = if (hasPose) selfPosY else BotHazardModel.cellCenterY(selfRow)
        val curMinCol = (effX + inset) / cellPx
        val curMaxCol = (effX + cellPx - 1 - inset) / cellPx
        val curMinRow = (effY - (cellPx - 1) + inset) / cellPx
        val curMaxRow = (effY - inset) / cellPx

        var mask = 0
        for (d in 0 until 4) {
            if (isDirCorridorSandwichRisk(
                    rows = rows,
                    cols = cols,
                    selfRow = selfRow,
                    selfCol = selfCol,
                    effX = effX,
                    effY = effY,
                    curMinRow = curMinRow,
                    curMaxRow = curMaxRow,
                    curMinCol = curMinCol,
                    curMaxCol = curMaxCol,
                    dirIdx = d,
                    speedLevel = speedLevel,
                    stepMs = stepMs,
                    canPassBox = canPassBox,
                )
            ) {
                mask = mask or (1 shl d)
            }
        }
        return mask
    }

    private fun isDirCorridorSandwichRisk(
        rows: Int,
        cols: Int,
        selfRow: Int,
        selfCol: Int,
        effX: Int,
        effY: Int,
        curMinRow: Int,
        curMaxRow: Int,
        curMinCol: Int,
        curMaxCol: Int,
        dirIdx: Int,
        speedLevel: Int,
        stepMs: Int,
        canPassBox: Boolean,
    ): Boolean {
        val dr = BotHazardModel.DIR_DR[dirIdx]
        val dc = BotHazardModel.DIR_DC[dirIdx]

        fun hasAnchorBomb(r: Int, c: Int): Boolean {
            if (r !in 0 until rows || c !in 0 until cols) return false
            val bIdx = hazard.bombAtCell[r * cols + c]
            return bIdx >= 0 && hazard.bombExplodeMs[bIdx] > stepMs
        }

        val fwdR = selfRow + dr
        val fwdC = selfCol + dc
        val backR = selfRow - dr
        val backC = selfCol - dc
        val bombRow: Int
        val bombCol: Int
        when {
            fwdR in curMinRow..curMaxRow && fwdC in curMinCol..curMaxCol && hasAnchorBomb(fwdR, fwdC) -> {
                bombRow = fwdR
                bombCol = fwdC
            }
            hasAnchorBomb(selfRow, selfCol) -> {
                bombRow = selfRow
                bombCol = selfCol
            }
            backR in curMinRow..curMaxRow && backC in curMinCol..curMaxCol && hasAnchorBomb(backR, backC) -> {
                bombRow = backR
                bombCol = backC
            }
            else -> return false
        }

        val cellPx = SimConfig.CELL_PX
        val p1 = (dirIdx + 1) and 3
        val p2 = (dirIdx + 3) and 3
        val p1r = BotHazardModel.DIR_DR[p1]
        val p1c = BotHazardModel.DIR_DC[p1]
        val p2r = BotHazardModel.DIR_DR[p2]
        val p2c = BotHazardModel.DIR_DC[p2]

        fun hasSideExit(r: Int, c: Int, atMs: Int): Boolean {
            val r1 = r + p1r
            val c1 = c + p1c
            if (r1 in 0 until rows && c1 in 0 until cols &&
                hazard.isPassableAt(r1 * cols + c1, atMs, canPassBox, avoidObstacles = false)
            ) {
                return true
            }
            val r2 = r + p2r
            val c2 = c + p2c
            return r2 in 0 until rows && c2 in 0 until cols &&
                hazard.isPassableAt(r2 * cols + c2, atMs, canPassBox, avoidObstacles = false)
        }

        for (step in 1..MAX_CORRIDOR_SANDWICH_STEPS) {
            val curR = bombRow + dr * step
            val curC = bombCol + dc * step
            if (curR !in 0 until rows || curC !in 0 until cols) return false
            val curCell = curR * cols + curC
            val targetLeft = curC * cellPx
            val targetRight = targetLeft + cellPx - 1
            val targetTop = curR * cellPx
            val targetBottom = targetTop + cellPx - 1
            val dx = when {
                effX + cellPx - 1 < targetLeft -> targetLeft - (effX + cellPx - 1)
                effX > targetRight -> effX - targetRight
                else -> 0
            }
            val dy = when {
                effY < targetTop -> targetTop - effY
                effY - (cellPx - 1) > targetBottom -> (effY - (cellPx - 1)) - targetBottom
                else -> 0
            }
            val distPx = dx + dy
            val touchMs = if (distPx <= 0) 0 else BotHazardModel.pxToDurationMs(distPx, speedLevel, roundUp = true)
            if (!hazard.isPassableAt(curCell, touchMs, canPassBox, avoidObstacles = false)) {
                return false
            }
            val sideOpen = hasSideExit(curR, curC, touchMs)
            if (step == 1 && sideOpen) return false
            if (canArmedEnemySealCell(cols, curR, curC, touchMs + CORRIDOR_SEAL_MARGIN_MS)) {
                return true
            }
            if (sideOpen) return false
        }
        return false
    }

    private fun canArmedEnemySealCell(cols: Int, targetR: Int, targetC: Int, deadlineMs: Int): Boolean {
        val cellPx = SimConfig.CELL_PX
        val halfPx = cellPx / 2
        val targetLeft = targetC * cellPx
        val targetRight = targetLeft + cellPx - 1
        val targetTop = targetR * cellPx
        val targetBottom = targetTop + cellPx - 1

        for (i in 0 until enemyCount) {
            if (!enemyCanDropSoon[i]) continue
            val eCell = enemyCells[i]
            val er = eCell / cols
            val ec = eCell % cols
            val drAbs = abs(er - targetR)
            val dcAbs = abs(ec - targetC)
            val manh = drAbs + dcAbs
            if (manh > MAX_ENEMY_SEAL_MANH) continue
            if (manh == 0) return true

            val ePassBox = enemyCanPassBox[i]
            val pathOpen = when {
                manh == 1 -> true
                drAbs == 0 || dcAbs == 0 -> {
                    val midCell = ((er + targetR) / 2) * cols + ((ec + targetC) / 2)
                    hazard.isPassableAt(midCell, 0, ePassBox, avoidObstacles = false)
                }
                else -> {
                    hazard.isPassableAt(er * cols + targetC, 0, ePassBox, avoidObstacles = false) ||
                        hazard.isPassableAt(targetR * cols + ec, 0, ePassBox, avoidObstacles = false)
                }
            }
            if (!pathOpen) continue

            val rawEx = enemyPosX[i]
            val rawEy = enemyPosY[i]
            val ex = if (rawEx != 0 || rawEy != 0) rawEx else BotHazardModel.cellCenterX(ec)
            val ey = if (rawEx != 0 || rawEy != 0) rawEy else BotHazardModel.cellCenterY(er)
            val anchorX = ex + halfPx
            val anchorY = ey - (halfPx - 1)
            val dx = when {
                anchorX < targetLeft -> targetLeft - anchorX
                anchorX > targetRight -> anchorX - targetRight
                else -> 0
            }
            val dy = when {
                anchorY < targetTop -> targetTop - anchorY
                anchorY > targetBottom -> anchorY - targetBottom
                else -> 0
            }
            val distPx = dx + dy
            val dropMs = if (distPx <= 0) 0 else BotHazardModel.pxToDurationMs(distPx, enemySpeedLevel[i], roundUp = true)
            if (dropMs <= deadlineMs) return true
        }
        return false
    }

    private fun computeTeamCoordinationFields(
        selfSlotId: Int,
        selfRow: Int,
        selfCol: Int,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        rows: Int,
        cols: Int,
        cellCount: Int,
    ) {
        enemyTargetOffset.fill(0, 0, enemyCount)
        hasCloseUntrappedAlly = false
        if (allyCount == 0) return

        allyCrowdPenalty.fill(0, 0, cellCount)
        dangerCrowdPenalty.fill(0, 0, cellCount)
        teamFirstDirPenalty.fill(0)
        dangerFirstDirPenalty.fill(0)
        if (untrappedAllyCount == 0) return

        // 1) 多敌人分工盯防：按槽位顺序对存活未受困队友与敌人做确定性贪心指派（<= 64 次整数比较，零分配）
        var untrappedEnemyMask = 0
        var untrappedEnemies = 0
        for (e in 0 until enemyCount) {
            if (!enemyTrapped[e]) {
                untrappedEnemyMask = untrappedEnemyMask or (1 shl e)
                untrappedEnemies++
            }
        }
        if (untrappedEnemies >= 2) {
            var memberCount = 0
            var insertedSelf = false
            for (a in 0 until allyCount) {
                if (allyTrapped[a]) continue
                if (!insertedSelf && selfSlotId < allySlotIds[a]) {
                    teamOrderedSlots[memberCount] = selfSlotId
                    teamOrderedCells[memberCount] = selfCell
                    memberCount++
                    insertedSelf = true
                }
                teamOrderedSlots[memberCount] = allySlotIds[a]
                teamOrderedCells[memberCount] = allyCells[a]
                memberCount++
            }
            if (!insertedSelf) {
                teamOrderedSlots[memberCount] = selfSlotId
                teamOrderedCells[memberCount] = selfCell
                memberCount++
            }

            var availMask = untrappedEnemyMask
            var myPrimaryEnemy = -1
            for (m in 0 until memberCount) {
                if (availMask == 0) availMask = untrappedEnemyMask
                val mCell = teamOrderedCells[m]
                val mr = mCell / cols
                val mc = mCell % cols
                val reverseScan = (m and 1) == 1
                var bestE = -1
                var bestDist = Int.MAX_VALUE
                for (step in 0 until enemyCount) {
                    val e = if (reverseScan) (enemyCount - 1 - step) else step
                    if ((availMask and (1 shl e)) == 0) continue
                    val ec = enemyCells[e]
                    val d = abs(ec / cols - mr) + abs(ec % cols - mc)
                    if (d < bestDist) {
                        bestDist = d
                        bestE = e
                    }
                }
                if (bestE >= 0) {
                    availMask = availMask and (1 shl bestE).inv()
                    if (teamOrderedSlots[m] == selfSlotId) {
                        myPrimaryEnemy = bestE
                        break
                    }
                }
            }
            if (myPrimaryEnemy >= 0) {
                for (e in 0 until enemyCount) {
                    if (e == myPrimaryEnemy || enemyTrapped[e]) continue
                    val ec = enemyCells[e]
                    val dSelf = abs(ec / cols - selfRow) + abs(ec % cols - selfCol)
                    if (dSelf > 2) {
                        enemyTargetOffset[e] = SECONDARY_ENEMY_DIST_OFFSET
                    }
                }
            }
        }

        // 2) 队友占位软排斥（巡航终点 & 躲泡终点）、前进走廊投影与近身重叠首步拆分
        for (a in 0 until allyCount) {
            if (allyTrapped[a]) continue
            val isWingman = selfSlotId > allySlotIds[a]
            val aCell = allyCells[a]
            val ar = aCell / cols
            val ac = aCell % cols
            // 仅使用基于真实位移判定的移动方向（停步 >70ms 即置 -1），防止静止队友的朝向误锁空置邻格
            val aDir = allyMovingDirIdx[a]

            dangerCrowdPenalty[aCell] += if (isWingman) 140 else 55
            for (d in 0 until 4) {
                val nr = ar + BotHazardModel.DIR_DR[d]
                val nc = ac + BotHazardModel.DIR_DC[d]
                if (nr in 0 until rows && nc in 0 until cols) {
                    dangerCrowdPenalty[nr * cols + nc] += if (isWingman) 45 else 18
                }
            }
            if (aDir in 0..3) {
                val dr = BotHazardModel.DIR_DR[aDir]
                val dc = BotHazardModel.DIR_DC[aDir]
                val p1 = (aDir + 1) and 3
                val p2 = (aDir + 3) and 3
                for (step in 1..3) {
                    val pr = ar + dr * step
                    val pc = ac + dc * step
                    if (pr !in 0 until rows || pc !in 0 until cols) break
                    val pCell = pr * cols + pc
                    val t = hazard.terrain[pCell]
                    if (BotHazardModel.blocksMove(t) || t == BotHazardModel.TERRAIN_BOX) break
                    dangerCrowdPenalty[pCell] += if (isWingman) (75 - step * 15) else (30 - step * 6)
                    allyCrowdPenalty[pCell] += if (isWingman) (420 - step * 95) else (120 - step * 30)
                    if (step <= 2) {
                        val lr1 = pr + BotHazardModel.DIR_DR[p1]
                        val lc1 = pc + BotHazardModel.DIR_DC[p1]
                        if (lr1 in 0 until rows && lc1 in 0 until cols) {
                            val lCell1 = lr1 * cols + lc1
                            dangerCrowdPenalty[lCell1] += if (isWingman) (45 - step * 10) else 15
                            allyCrowdPenalty[lCell1] += if (isWingman) (180 - step * 45) else 45
                        }
                        val lr2 = pr + BotHazardModel.DIR_DR[p2]
                        val lc2 = pc + BotHazardModel.DIR_DC[p2]
                        if (lr2 in 0 until rows && lc2 in 0 until cols) {
                            val lCell2 = lr2 * cols + lc2
                            dangerCrowdPenalty[lCell2] += if (isWingman) (45 - step * 10) else 15
                            allyCrowdPenalty[lCell2] += if (isWingman) (180 - step * 45) else 45
                        }
                    }
                }
            }

            for (dr in -2..2) {
                val nr = ar + dr
                if (nr !in 0 until rows) continue
                for (dc in -2..2) {
                    val manh = abs(dr) + abs(dc)
                    if (manh > 2) continue
                    val nc = ac + dc
                    if (nc !in 0 until cols) continue
                    val pen = when (manh) {
                        0 -> if (isWingman) 1_350 else 360
                        1 -> if (isWingman) 340 else 110
                        else -> if (isWingman) 110 else 35
                    }
                    allyCrowdPenalty[nr * cols + nc] += pen
                }
            }

            val manhCells = abs(selfRow - ar) + abs(selfCol - ac)
            if (manhCells <= 2) hasCloseUntrappedAlly = true
            val ax = allyPosX[a]
            val ay = allyPosY[a]
            val manhPx = if (ax != 0 || ay != 0) {
                abs(selfPosX - ax) + abs(selfPosY - ay)
            } else {
                manhCells * SimConfig.CELL_PX
            }
            if (manhCells == 0 || manhPx <= 38) {
                if (isWingman && aDir in 0..3) {
                    teamFirstDirPenalty[aDir] += 720
                    dangerFirstDirPenalty[aDir] += 110
                    val perpA = (aDir + 1) and 3
                    val perpB = (aDir + 3) and 3
                    val nonPrefPerp = if ((selfTeamRank and 1) == 1) perpB else perpA
                    teamFirstDirPenalty[nonPrefPerp] += 55
                } else if (aDir < 0) {
                    // 同格同时静止（如开局同点重叠或同躲一格）：按奇偶槽位对 左/上 vs 右/下 施加互补偏置，第 0 帧即反向散开
                    if ((selfTeamRank and 1) == 0) {
                        teamFirstDirPenalty[2] += 110
                        teamFirstDirPenalty[3] += 110
                        dangerFirstDirPenalty[2] += 55
                        dangerFirstDirPenalty[3] += 55
                    } else {
                        teamFirstDirPenalty[0] += 110
                        teamFirstDirPenalty[1] += 110
                        dangerFirstDirPenalty[0] += 55
                        dangerFirstDirPenalty[1] += 55
                    }
                }
            } else if (manhCells == 1) {
                val dirToAlly = when {
                    ar == selfRow && ac == selfCol - 1 -> 0
                    ar == selfRow - 1 && ac == selfCol -> 1
                    ar == selfRow && ac == selfCol + 1 -> 2
                    else -> 3
                }
                teamFirstDirPenalty[dirToAlly] += if (isWingman) 380 else 140
                if (isWingman && aDir == dirToAlly) {
                    teamFirstDirPenalty[dirToAlly] += 220
                }
            }
        }
    }

    private fun isBoxSiteClaimedByAlly(r: Int, c: Int, selfManh: Int, selfSlotId: Int, cols: Int): Boolean {
        if (untrappedAllyCount == 0) return false
        for (a in 0 until allyCount) {
            if (allyTrapped[a]) continue
            val ac = allyCells[a]
            val dAlly = abs(r - ac / cols) + abs(c - ac % cols)
            if (dAlly > 3) continue
            if (dAlly < selfManh || (dAlly == selfManh && allySlotIds[a] < selfSlotId)) {
                return true
            }
        }
        return false
    }

    private fun filterUrgentTargetsForTeam(
        selfSlotId: Int,
        selfRow: Int,
        selfCol: Int,
        cols: Int,
        targetCells: IntArray,
        targetTrapped: BooleanArray,
        targetCount: Int,
        isAllyRescue: Boolean,
    ): Boolean {
        var anyKeep = false
        for (t in 0 until targetCount) {
            if (!targetTrapped[t]) {
                filteredTrappedFlags[t] = false
                continue
            }
            if (untrappedAllyCount == 0) {
                filteredTrappedFlags[t] = true
                anyKeep = true
                continue
            }
            val tc = targetCells[t]
            val tr = tc / cols
            val tcol = tc % cols
            val selfManh = abs(tr - selfRow) + abs(tcol - selfCol)
            var coveredByCloserAlly = false
            for (a in 0 until allyCount) {
                if (allyTrapped[a]) continue
                val aCell = allyCells[a]
                if (hazard.isCellUnsafeEver(aCell)) continue
                val dAlly = abs(tr - aCell / cols) + abs(tcol - aCell % cols)
                if (isAllyRescue) {
                    if (dAlly <= 1 && selfManh >= 4) {
                        coveredByCloserAlly = true
                        break
                    }
                } else {
                    if ((dAlly == 0 && selfManh >= 2) ||
                        (dAlly <= 1 && selfManh >= 3) ||
                        (dAlly <= 1 && dAlly == selfManh && allySlotIds[a] < selfSlotId)
                    ) {
                        coveredByCloserAlly = true
                        break
                    }
                }
            }
            filteredTrappedFlags[t] = !coveredByCloserAlly
            if (!coveredByCloserAlly) anyKeep = true
        }
        return anyKeep
    }

    private fun shouldYieldSingleFileOverlap(
        selfSlotId: Int,
        selfPosX: Int,
        selfPosY: Int,
        chosenDir: Int,
        cols: Int,
        nowMs: Long,
    ): Boolean {
        if (nowMs < spacingCooldownUntilMs) {
            spacingYieldActive = false
            return false
        }
        val dx = BotHazardModel.DIR_DC[chosenDir]
        val dy = BotHazardModel.DIR_DR[chosenDir]
        val maxAlong = if (spacingYieldActive) SPACING_EXIT_ALONG_PX else SPACING_ENTER_ALONG_PX
        val maxAcross = if (spacingYieldActive) SPACING_EXIT_ACROSS_PX else SPACING_ENTER_ACROSS_PX

        var matchedLeadAlly = false
        val oppChosen = BotHazardModel.oppositeDirIndex(chosenDir)
        for (a in 0 until allyCount) {
            if (allyTrapped[a] || allySlotIds[a] >= selfSlotId) continue
            val aMoveDir = allyMovingDirIdx[a]
            if (aMoveDir !in 0..3 || aMoveDir == oppChosen) continue
            val ax = allyPosX[a]
            val ay = allyPosY[a]
            if (ax == 0 && ay == 0) continue
            val relX = ax - selfPosX
            val relY = ay - selfPosY
            val along = relX * dx + relY * dy
            val across = abs(relX * dy - relY * dx)
            if (along !in -8..maxAlong || across > maxAcross) continue

            val aCell = allyCells[a]
            val nextR = aCell / cols + BotHazardModel.DIR_DR[aMoveDir]
            val nextC = aCell % cols + BotHazardModel.DIR_DC[aMoveDir]
            if (nextR !in 0 until hazard.rows || nextC !in 0 until cols) continue
            if (!hazard.isPassableAt(nextR * cols + nextC, 0, canPassBox = false, avoidObstacles = false)) continue
            matchedLeadAlly = true
            break
        }

        if (!matchedLeadAlly) {
            spacingYieldActive = false
            return false
        }
        if (!spacingYieldActive) {
            spacingYieldActive = true
            spacingYieldSinceMs = nowMs
        } else if (nowMs - spacingYieldSinceMs >= MAX_SPACING_YIELD_MS) {
            spacingYieldActive = false
            spacingCooldownUntilMs = nowMs + SPACING_COOLDOWN_MS
            return false
        }
        return true
    }

    private fun computeEnemyDistBfs(cols: Int, cellCount: Int) {
        distToEnemy.fill(INF_DIST, 0, cellCount)
        var head = 0
        var tail = 0
        var hasDeferred = false
        for (i in 0 until enemyCount) {
            if (enemyTargetOffset[i] > 0) {
                hasDeferred = true
                continue
            }
            val ec = enemyCells[i]
            if (distToEnemy[ec] != 0) {
                distToEnemy[ec] = 0
                bfsQueue[tail++] = ec
            }
        }
        var deferredInjected = !hasDeferred
        fun injectDeferred() {
            if (deferredInjected) return
            deferredInjected = true
            for (i in 0 until enemyCount) {
                val off = enemyTargetOffset[i]
                if (off <= 0) continue
                val ec = enemyCells[i]
                if (distToEnemy[ec] == INF_DIST) {
                    distToEnemy[ec] = off
                    bfsQueue[tail++] = ec
                }
            }
        }
        if (head == tail) injectDeferred()
        val rows = hazard.rows
        while (head < tail) {
            if (!deferredInjected && distToEnemy[bfsQueue[head]] >= SECONDARY_ENEMY_DIST_OFFSET) {
                injectDeferred()
            }
            val cur = bfsQueue[head++]
            val nd = distToEnemy[cur] + 1
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                val nt = hazard.terrain[nCell]
                if ((nt == BotHazardModel.TERRAIN_EMPTY || nt == BotHazardModel.TERRAIN_BREAKING_BOX) &&
                    distToEnemy[nCell] == INF_DIST
                ) {
                    distToEnemy[nCell] = nd
                    bfsQueue[tail++] = nCell
                }
            }
            if (head == tail && !deferredInjected) {
                injectDeferred()
            }
        }
    }

    private fun computeWalkCostDijkstra(
        g: BotHazardModel,
        cols: Int,
        cellCount: Int,
        allowBarbedWire: Boolean = false,
    ) {
        walkCost.fill(INF_WALK_COST, 0, cellCount)
        walkVisited.fill(false, 0, cellCount)
        for (i in 0 until enemyCount) {
            val ec = enemyCells[i]
            val off = enemyTargetOffset[i]
            if (off < walkCost[ec]) {
                walkCost[ec] = off
            }
        }
        val rows = g.rows
        for (iter in 0 until cellCount) {
            var u = -1
            var best = INF_WALK_COST
            for (c in 0 until cellCount) {
                if (!walkVisited[c] && walkCost[c] < best) {
                    best = walkCost[c]
                    u = c
                }
            }
            if (u < 0) break
            walkVisited[u] = true
            val stepCost = when {
                g.terrain[u] == BotHazardModel.TERRAIN_BARBED_WIRE -> 6
                g.terrain[u] == BotHazardModel.TERRAIN_BOX && g.boxDestroyMs[u] == BotHazardModel.INF_TIME -> 4
                else -> 1
            }
            val r = u / cols
            val c = u % cols
            val cand = best + stepCost
            for (d in 0 until 4) {
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val v = nr * cols + nc
                val tv = g.terrain[v]
                val blocked = if (allowBarbedWire) tv == BotHazardModel.TERRAIN_WALL else BotHazardModel.blocksMove(tv)
                if (!blocked && cand < walkCost[v]) {
                    walkCost[v] = cand
                }
            }
        }
    }

    private fun computeSafeDistBfs(g: BotHazardModel, cols: Int, cellCount: Int, canPassBox: Boolean, stepMs: Int) {
        safeDist.fill(INF_DIST, 0, cellCount)
        var head = 0
        var tail = 0
        for (c in 0 until cellCount) {
            if (g.terrain[c] == BotHazardModel.TERRAIN_EMPTY &&
                g.isCellSafeMsRange(c, 0, 220) &&
                g.countEscapeDirsAtMs(c, 0, stepMs, canPassBox, avoidObstacles = true) >= 3
            ) {
                safeDist[c] = 0
                bfsQueue[tail++] = c
            }
        }
        val rows = g.rows
        while (head < tail) {
            val cur = bfsQueue[head++]
            val nd = safeDist[cur] + 1
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (safeDist[nCell] != INF_DIST) continue
                if (BotHazardModel.blocksMove(g.terrain[nCell])) continue
                if ((g.terrain[nCell] == BotHazardModel.TERRAIN_BOX || g.terrain[nCell] == BotHazardModel.TERRAIN_BREAKING_BOX) && !canPassBox) continue
                if (g.bombAtCell[nCell] >= 0) continue
                safeDist[nCell] = nd
                bfsQueue[tail++] = nCell
            }
        }
    }

    /** 按当前剩余可炸箱占比估算地图发育供给度（0=无箱/已清完，1=高箱大发育图如 Patrit14 开局），兼顾多箱与少箱图节奏。 */
    private fun computeBoxSupply(g: BotHazardModel, cellCount: Int): Float {
        var playable = 0
        var boxes = 0
        for (c in 0 until cellCount) {
            val t = g.terrain[c]
            if (t != BotHazardModel.TERRAIN_WALL && t != BotHazardModel.TERRAIN_BARBED_WIRE) {
                playable++
                if (t == BotHazardModel.TERRAIN_BOX) boxes++
            }
        }
        if (playable <= 0) return 0f
        return (boxes.toFloat() / (playable * FULL_BOX_SUPPLY_RATIO)).coerceIn(0f, 1f)
    }

    private fun buildStaticScores(
        g: BotHazardModel,
        selfSlotId: Int,
        bombPower: Int,
        farmNeed: Float,
        boxSupply: Float,
        canPlaceBomb: Boolean,
    ) {
        val rows = g.rows
        val cols = g.cols
        val cellCount = g.cellCount
        val centerR = rows / 2
        val centerC = cols / 2
        val effectiveFarm = farmNeed * (0.45f + 0.55f * boxSupply)
        val hasActiveAllies = untrappedAllyCount > 0
        val roleIdx = selfTeamRank % 3
        val roleChaseMul = if (!hasActiveAllies) 1.0f else when (roleIdx) {
            0 -> 1.10f
            1 -> 0.92f
            else -> 1.00f
        }
        val roleItemMul = if (!hasActiveAllies) 1.0f else when (roleIdx) {
            0 -> 0.95f
            1 -> 1.12f
            else -> 1.05f
        }
        val roleBoxMul = if (!hasActiveAllies) 1.0f else when (roleIdx) {
            0 -> 0.90f
            1 -> 1.15f
            else -> 1.05f
        }
        val chaseScale = ((1.25f - 0.90f * effectiveFarm) * roleChaseMul).coerceIn(0.32f, 1.38f)
        val itemScale = (1.0f + 0.30f * farmNeed) * roleItemMul
        val safeMargin = if (bombPower < 2) 2 else 1

        for (cell in 0 until cellCount) {
            val r = cell / cols
            val c = cell % cols

            var minEnemyManh = 1000
            var trappedBonus = 0
            var lineBonus = 0
            var lTrapBonus = 0

            for (i in 0 until enemyCount) {
                val ec = enemyCells[i]
                val er = ec / cols
                val ecol = ec % cols
                val drAbs = abs(r - er)
                val dcAbs = abs(c - ecol)
                val manh = drAbs + dcAbs
                if (manh < minEnemyManh) minEnemyManh = manh
                if (enemyTrapped[i]) {
                    val b = 4600 - 240 * manh
                    if (b > trappedBonus) trappedBonus = b
                } else {
                    if (manh in 1..bombPower && (r == er || c == ecol)) {
                        if (isClearLine(g, r, c, er, ecol)) {
                            lineBonus = params.linePressureBonus
                        }
                    } else if (drAbs in 1..2 && dcAbs in 1..2 && canPlaceBomb) {
                        val b = 150 - 25 * (drAbs + dcAbs)
                        if (b > lTrapBonus) lTrapBonus = b
                    }
                }
            }

            var score = 0
            if (minEnemyManh <= 999) {
                val d = if (distToEnemy[cell] < INF_DIST) distToEnemy[cell] else walkCost[cell]
                if (d < INF_WALK_COST) {
                    val effChaseScale = if (preferWireBreakout) max(chaseScale, 1.45f) else chaseScale
                    score += ((params.enemyChaseBase - params.enemyChaseStepDecay * d) * effChaseScale).toInt()
                }
            }

            val centerDist = abs(r - centerR) + abs(c - centerC)
            score += ((14 - centerDist).coerceAtLeast(0) * 12)
            score += (itemField[cell] * itemScale).toInt()
            val effBoxScore = (boxField[cell] * roleBoxMul).toInt()
            score += if (preferWireBreakout) effBoxScore / 3 else effBoxScore
            score += (interceptField[cell] * chaseScale).toInt()

            if (trappedBonus > 0) {
                score += trappedBonus
            } else if (minEnemyManh < safeMargin) {
                score -= 220 * (safeMargin - minEnemyManh)
            }

            score += ((lineBonus + lTrapBonus) * chaseScale.coerceAtMost(1.0f)).toInt()

            if (g.hasObstacle[cell]) {
                score -= params.obstaclePenalty
            }

            if (hasActiveAllies) {
                score -= allyCrowdPenalty[cell]
                val tieHash = ((cell * 31 + selfSlotId * 17) xor (selfSlotId * 131)) and 15
                score += tieHash - 7
            }

            cellStaticScore[cell] = score
        }
    }

    private fun isClearLine(g: BotHazardModel, r0: Int, c0: Int, r1: Int, c1: Int): Boolean {
        val dr = (r1 - r0).coerceIn(-1, 1)
        val dc = (c1 - c0).coerceIn(-1, 1)
        var r = r0 + dr
        var c = c0 + dc
        while (r != r1 || c != c1) {
            val idx = r * g.cols + c
            val t = g.terrain[idx]
            if (t != BotHazardModel.TERRAIN_EMPTY && t != BotHazardModel.TERRAIN_BREAKING_BOX) return false
            r += dr
            c += dc
        }
        return true
    }

    private fun wouldBurnCriticalGroundItem(
        obs: BattleObservationView,
        sim: BotHazardModel,
        cols: Int,
        newBombIdx: Int,
        separatedByBarrier: Boolean,
    ): Boolean {
        if (!separatedByBarrier || (obs.selfActiveItemKind == ActiveItemKind.SPRING && obs.selfActiveItemCount > 0)) {
            return false
        }
        val n = obs.groundItemCount
        for (i in 0 until n) {
            if (obs.groundItemCategoryAt(i) != BattleItemCategory.SPRING) continue
            val r = obs.groundItemRowAt(i)
            val c = obs.groundItemColAt(i)
            if (!obs.inBounds(r, c)) continue
            if (isAffectedByNewBomb(hazard, sim, r * cols + c, newBombIdx)) {
                return true
            }
        }
        return false
    }

    /** 判断新泡（含连锁加速）是否会烧毁我方附近且当前安全、并非更靠近敌人的高价值地面道具。 */
    private fun wouldBurnHighValueGroundItem(
        obs: BattleObservationView,
        sim: BotHazardModel,
        cols: Int,
        selfRow: Int,
        selfCol: Int,
        newBombIdx: Int,
    ): Boolean {
        val maxCheckDist = obs.selfBombPower + 4
        val n = obs.groundItemCount
        for (i in 0 until n) {
            val r = obs.groundItemRowAt(i)
            val c = obs.groundItemColAt(i)
            if (!obs.inBounds(r, c)) continue
            val cell = r * cols + c
            if (rawItemValue[cell] < HIGH_VALUE_ITEM_PROTECT_SCORE) continue
            val selfManh = abs(r - selfRow) + abs(c - selfCol)
            if (selfManh > maxCheckDist) continue
            if (distToEnemy[cell] < selfManh) continue
            if (isAffectedByNewBomb(hazard, sim, cell, newBombIdx)) {
                return true
            }
        }
        return false
    }

    private fun isAffectedByNewBomb(
        base: BotHazardModel,
        sim: BotHazardModel,
        cell: Int,
        newBombIdx: Int,
    ): Boolean {
        if (sim.isCellHitByBomb(cell, newBombIdx)) return true
        return hasAcceleratedChainHit(base, sim, cell)
    }

    private fun hasAcceleratedChainHit(
        base: BotHazardModel,
        sim: BotHazardModel,
        cell: Int,
    ): Boolean {
        val mask = sim.cellBombMask[cell]
        if (mask == 0L) return false
        var rem = mask
        while (rem != 0L) {
            val idx = rem.countTrailingZeroBits()
            rem = rem and (rem - 1L)
            if (idx < base.bombCount && sim.bombExplodeMs[idx] < base.bombExplodeMs[idx]) {
                return true
            }
        }
        return false
    }

    /**
     * 模仿真人玩家视角：不对地面未骑乘载具做上帝视角预判，仅在实际骑乘且上马动画结束、未开盾时，
     * 感知当前坐骑速度为龟速（`<= 3`，覆盖慢乌龟 / 破飞艇 / 慢章鱼 / 轨道车等）且慢于下马后的步行速度时，触发主动炸坐骑下马。
     */
    private fun shouldDismountSlowVehicle(obs: BattleObservationView): Boolean {
        if (!params.enableSlowVehicleSelfBlast) return false
        if (!obs.selfIsRiding) return false
        if (obs.selfRideAnimLockRemainingMs > 0L) return false
        if (obs.slotShieldRemainingMs(obs.selfSlotId) > 0L) return false
        val speedLevel = obs.selfSpeedLevel
        val baseSpeedLevel = obs.selfBaseSpeedLevel
        return speedLevel <= SLOW_VEHICLE_MAX_SPEED_LEVEL && speedLevel < baseSpeedLevel
    }

    /**
     * 规划龟速载具的主动吃火下马动作，写入 `MacroPlan.Mode.SELF_BLAST (DISMOUNT_VEHICLE)`：
     * 1. 优先复用当前格或相邻 1 格已有的安全水柱（涵盖自己上一帧刚放的自炸泡，实现零耗泡借火或持续原地等爆）；
     * 2. 若周围无合适现成水柱且当前安全可放泡：在当前 walkable 空地模拟落泡并校验硬直解冻后安全，置位落泡并原地等爆；
     * 3. 若当前停在不可步行格（如破飞艇浮在箱子上），先安全移动到最近 walkable 空地再落泡自炸。
     */
    private fun planSlowVehicleDismount(
        obs: BattleObservationView,
        rows: Int,
        cols: Int,
        selfRow: Int,
        selfCol: Int,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        stepMs: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        selfOnHazard: Boolean,
        canPlaceBomb: Boolean,
        blockMask: Int,
    ): Boolean {
        val baseSpeedLevel = obs.selfBaseSpeedLevel.coerceIn(1, 12)

        // 分支 1a：当前格未来已有火焰（包括自己刚放的自炸泡），校验在此吃火下马且 1500ms 硬直解冻后完全安全
        if (hazard.isCellUnsafeEver(selfCell) &&
            isDismountStandSafe(
                obs = obs,
                evalHazard = hazard,
                cols = cols,
                standCell = selfCell,
                invulnEndMs = invulnEndMs,
                baseSpeedLevel = baseSpeedLevel,
                checkNewBombIdx = -1,
            )
        ) {
            macroPlan.pendingUseActiveItem = false
            macroPlan.pendingActiveItemDirIdx = -1
            macroPlan.setSelfBlast(
                reason = MacroPlan.SelfBlastReason.DISMOUNT_VEHICLE,
                firstDir = -1,
                firstWp = selfCell,
                standCell = selfCell,
                allowHitOnStandCell = true,
            )
            return true
        }

        // 分支 1b：借相邻 1 格即将引爆的现成水柱下马（零耗泡）
        if (!selfOnHazard) {
            var bestDir = -1
            var bestCell = -1
            var bestWaitMs = Int.MAX_VALUE
            for (d in 0 until 4) {
                val nr = selfRow + BotHazardModel.DIR_DR[d]
                val nc = selfCol + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (!obs.tileKindAt(nr, nc).walkable || hazard.bombAtCell[nCell] >= 0 || hazard.isPinTile[nCell]) continue
                if (!hazard.isCellUnsafeEver(nCell)) continue
                val tHit = hazard.firstCellUnsafeMs(nCell, invulnEndMs, DISMOUNT_MAX_WAIT_MS)
                // 需确保按当前龟速能在火焰引爆前完整走进目标格格心
                if (tHit == BotHazardModel.INF_TIME || tHit <= stepMs + 150) continue
                if (!isDismountStandSafe(
                        obs = obs,
                        evalHazard = hazard,
                        cols = cols,
                        standCell = nCell,
                        invulnEndMs = invulnEndMs,
                        baseSpeedLevel = baseSpeedLevel,
                        checkNewBombIdx = -1,
                    )
                ) continue
                if (tHit < bestWaitMs) {
                    bestWaitMs = tHit
                    bestDir = d
                    bestCell = nCell
                }
            }
            if (bestDir >= 0) {
                macroPlan.pendingUseActiveItem = false
                macroPlan.pendingActiveItemDirIdx = -1
                macroPlan.setSelfBlast(
                    reason = MacroPlan.SelfBlastReason.DISMOUNT_VEHICLE,
                    firstDir = bestDir,
                    firstWp = bestCell,
                    standCell = bestCell,
                    allowHitOnStandCell = false,
                )
                return true
            }
        }

        // 分支 2：自放自炸（必须当前安全、可放泡且脚下无泡）
        if (selfOnHazard || !canPlaceBomb) return false

        val selfWalkable = obs.tileKindAt(selfRow, selfCol).walkable && !hazard.isPinTile[selfCell]
        if (selfWalkable && hazard.bombAtCell[selfCell] < 0) {
            val fuseMs = obs.bombFuseMs.toInt().coerceAtLeast(350)
            val simOk = simHazard.build(
                obs = obs,
                extraCell1 = selfCell,
                extraPower1 = obs.selfBombPower,
                extraFuseMs1 = fuseMs,
                extraOwner1 = obs.selfSlotId,
            )
            if (simOk && isDismountStandSafe(
                    obs = obs,
                    evalHazard = simHazard,
                    cols = cols,
                    standCell = selfCell,
                    invulnEndMs = invulnEndMs,
                    baseSpeedLevel = baseSpeedLevel,
                    checkNewBombIdx = simHazard.bombCount - 1,
                )
            ) {
                macroPlan.pendingPlaceBomb = true
                macroPlan.pendingUseActiveItem = false
                macroPlan.pendingActiveItemDirIdx = -1
                macroPlan.setSelfBlast(
                    reason = MacroPlan.SelfBlastReason.DISMOUNT_VEHICLE,
                    firstDir = -1,
                    firstWp = selfCell,
                    standCell = selfCell,
                    allowHitOnStandCell = true,
                )
                return true
            }
            return false
        }

        // 分支 3：当前站在不可步行格（如破飞艇浮在箱子上），先安全飞到最近的可步行安全空地再自炸
        if (!selfWalkable) {
            val reachableCount = navigator.computeSafeStandReachability(
                hazard = hazard,
                startCell = selfCell,
                startPosX = selfPosX,
                startPosY = selfPosY,
                startRemSubPx = selfRemSubPx,
                speedLevel = speedLevel,
                maxDist = 4,
                canPassBox = canPassBox,
                avoidObstacles = true,
                invulnEndMs = invulnEndMs,
                startBlockedMask = blockMask,
            )
            if (reachableCount > 0) {
                var bestTarget = -1
                var bestArrive = Int.MAX_VALUE
                for (cell in 0 until hazard.cellCount) {
                    val arr = navigator.standArriveMs[cell]
                    if (arr >= bestArrive || arr >= BotHazardModel.INF_TIME) continue
                    val r = cell / cols
                    val c = cell % cols
                    if (!obs.tileKindAt(r, c).walkable || hazard.bombAtCell[cell] >= 0 || hazard.isPinTile[cell]) continue
                    if (hazard.isCellUnsafeEver(cell)) continue
                    bestArrive = arr
                    bestTarget = cell
                }
                if (bestTarget >= 0) {
                    val fDir = navigator.standFirstDir[bestTarget]
                    val fWp = navigator.standFirstWaypoint[bestTarget]
                    if (fDir in 0..3) {
                        macroPlan.pendingUseActiveItem = false
                        macroPlan.pendingActiveItemDirIdx = -1
                        macroPlan.setSelfBlast(
                            reason = MacroPlan.SelfBlastReason.DISMOUNT_VEHICLE,
                            firstDir = fDir,
                            firstWp = fWp,
                            standCell = bestTarget,
                            allowHitOnStandCell = false,
                        )
                        return true
                    }
                }
            }
        }
        return false
    }

    /**
     * 校验在 `standCell` 吃火下马（经历 `1,500ms` 无敌 + `1,500ms` 硬直锁定）是否满足全部安全护栏：
     * 1. 目标格可步行、非钉子，且在 `DISMOUNT_MAX_WAIT_MS` 内确能吃到火触发下马；
     * 2. 解冻时刻 `tUnlock = tDismount + 1500ms` 起至少 `450ms` 内目标格无连锁二次火焰；若后续仍有危险，步行速度可安全逃生；
     * 3. 无存活未受困敌人能在硬直解冻前贴脸抵达相邻格封口；
     * 4. 若为自放新泡（`checkNewBombIdx >= 0`），不坑死任何队友。
     */
    private fun isDismountStandSafe(
        obs: BattleObservationView,
        evalHazard: BotHazardModel,
        cols: Int,
        standCell: Int,
        invulnEndMs: Int,
        baseSpeedLevel: Int,
        checkNewBombIdx: Int,
    ): Boolean {
        if (standCell !in 0 until evalHazard.cellCount) return false
        val sr = standCell / cols
        val sc = standCell % cols
        if (!obs.tileKindAt(sr, sc).walkable || evalHazard.isPinTile[standCell]) return false

        val tDismount = evalHazard.firstCellUnsafeMs(standCell, invulnEndMs, DISMOUNT_MAX_WAIT_MS)
        if (tDismount == BotHazardModel.INF_TIME) return false

        val dismountLockMs = SimConfig.DEFAULT_DISMOUNT_LOCK_MS.toInt()
        val tUnlock = tDismount + dismountLockMs
        if (tUnlock >= BotHazardModel.MAX_HORIZON_MS) return true

        val postCheckEnd = min(tUnlock + DISMOUNT_POST_UNLOCK_MARGIN_MS, BotHazardModel.MAX_HORIZON_MS)
        if (evalHazard.isCellUnsafeMsRange(standCell, tUnlock, postCheckEnd)) return false

        val k = evalHazard.findSafeIntervalContaining(standCell, tUnlock)
        if (k < 0) return false
        val safeEnd = evalHazard.safeEndFlat[standCell * BotHazardModel.MAX_SAFE_INTERVALS_PER_CELL + k]
        if (safeEnd < BotHazardModel.INF_TIME) {
            val walkEscapeOk = navigator.searchTacticalOrEscape(
                hazard = evalHazard,
                startCell = standCell,
                startMs = tUnlock,
                startPosX = BotHazardModel.cellCenterX(sc),
                startPosY = BotHazardModel.cellCenterY(sr),
                startRemSubPx = 0L,
                speedLevel = baseSpeedLevel,
                minEvalMs = 0,
                maxSearchMs = BotHazardModel.MAX_HORIZON_MS,
                requireEscapeAtEnd = true,
                scoringMode = false,
                inDangerMode = true,
                invulnEndMs = tUnlock,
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
            if (!walkEscapeOk) return false
        }

        // 防敌方贴脸封口：仅当与存活未受困敌人存在空地连通时检查其到达相邻格的最短时间
        if (distToEnemy[standCell] < INF_DIST) {
            val enemyOpenDist = distToEnemy[standCell]
            for (i in 0 until enemyCount) {
                if (enemyTrapped[i]) continue
                val er = enemyCells[i] / cols
                val ec = enemyCells[i] % cols
                val manh = abs(er - sr) + abs(ec - sc)
                val effectiveCells = max(manh, enemyOpenDist)
                val approachCells = (effectiveCells - 1).coerceAtLeast(0)
                val enemyStepMs = BotHazardModel.stepTimeMs(enemySpeedLevel[i])
                val enemyEtaMs = approachCells * enemyStepMs
                if (enemyEtaMs <= tUnlock + DISMOUNT_ENEMY_MARGIN_MS) {
                    return false
                }
            }
        }

        // 若是自放新泡，确保不会坑死队友
        if (checkNewBombIdx >= 0) {
            val fullHorizonMs = (obs.bombFuseMs.toInt() + obs.flameWindowMs.toInt() + 100)
                .coerceAtMost(BotHazardModel.MAX_HORIZON_MS)
            for (i in 0 until allyCount) {
                val aCell = allyCells[i]
                val ax = allyPosX[i]
                val ay = allyPosY[i]
                val hitByNew = isAffectedByNewBomb(hazard, evalHazard, aCell, checkNewBombIdx) ||
                    ((ax > 0 || ay > 0) && !hazard.isHitboxUnsafeEver(ax, ay) && evalHazard.isHitboxUnsafeEver(ax, ay))
                if (!hitByNew) continue
                if (allyTrapped[i]) return false
                val allyOk = navigator.searchTacticalOrEscape(
                    hazard = evalHazard,
                    startCell = aCell,
                    startMs = 0,
                    startPosX = ax,
                    startPosY = ay,
                    startRemSubPx = 0L,
                    speedLevel = DEFAULT_ALLY_SPEED_LEVEL,
                    minEvalMs = fullHorizonMs,
                    maxSearchMs = BotHazardModel.MAX_HORIZON_MS,
                    requireEscapeAtEnd = true,
                    scoringMode = false,
                    inDangerMode = true,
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
                if (!allyOk) return false
            }
        }

        return true
    }

    companion object {
        const val BRAIN_ID = "tactical"
        private const val SLOW_VEHICLE_MAX_SPEED_LEVEL = 3
        private const val DISMOUNT_MAX_WAIT_MS = 4_000
        private const val DISMOUNT_POST_UNLOCK_MARGIN_MS = 450
        private const val DISMOUNT_ENEMY_MARGIN_MS = 300
        private const val LOCAL_THREAT_DIST = 6
        private const val MAX_BOMB_SITE_DIST = 6
        private const val TOP_BOMB_CANDIDATES = 4
        private const val FULL_BOX_SUPPLY_RATIO = 0.55f
        private const val HIGH_VALUE_ITEM_PROTECT_SCORE = 2_000
        private const val NEAR_ITEM_DEFER_BOMB_STEPS = 2
        private const val DEFAULT_ALLY_SPEED_LEVEL = 5
        private const val OSC_ANCHOR_RADIUS_PX = 16
        private const val OSC_CLEAR_DIST_PX = 18
        private const val OSC_FLIP_WINDOW_MS = 120L
        private const val OSC_BLOCK_MS = 320L
        private const val MAX_CORRIDOR_SANDWICH_STEPS = 4
        private const val MAX_ENEMY_SEAL_MANH = 2
        private const val CORRIDOR_SEAL_MARGIN_MS = 60
        private const val SECONDARY_ENEMY_DIST_OFFSET = 3
        private const val PINCER_OPPOSITE_BONUS = 150
        private const val PINCER_FLANK_BONUS = 100
        private const val SPACING_ENTER_ALONG_PX = 32
        private const val SPACING_EXIT_ALONG_PX = 46
        private const val SPACING_ENTER_ACROSS_PX = 20
        private const val SPACING_EXIT_ACROSS_PX = 24
        private const val MAX_SPACING_YIELD_MS = 390L
        private const val SPACING_COOLDOWN_MS = 540L
        private const val INF_DIST = 1_000
        private const val INF_WALK_COST = 1_000

        private val SUPPORTED_ACTIVE_KINDS = setOf(
            ActiveItemKind.DART,
            ActiveItemKind.NEEDLE,
            ActiveItemKind.SPRING,
            ActiveItemKind.SHIELD,
        )

        private val IDLE_INTENT = BotBattleIntent(BotMoveDirection.NONE, false)
        private val USE_ITEM_NO_MOVE_INTENT = BotBattleIntent(BotMoveDirection.NONE, false, useActiveItem = true)
        private val INTENTS_NO_BOMB = Array(5) { BotBattleIntent(BotMoveDirection.entries[it], false) }
        private val INTENTS_WITH_BOMB = Array(5) { BotBattleIntent(BotMoveDirection.entries[it], true) }
        private val INTENTS_USE_ITEM_NO_BOMB = Array(25) { idx ->
            BotBattleIntent(
                move = BotMoveDirection.entries[idx / 5],
                placeBomb = false,
                useActiveItem = true,
                activeItemDir = BotMoveDirection.entries[idx % 5],
            )
        }
        private val INTENTS_USE_ITEM_WITH_BOMB = Array(25) { idx ->
            BotBattleIntent(
                move = BotMoveDirection.entries[idx / 5],
                placeBomb = true,
                useActiveItem = true,
                activeItemDir = BotMoveDirection.entries[idx % 5],
            )
        }

        private fun cachedIntent(dir: BotMoveDirection, placeBomb: Boolean): BotBattleIntent =
            if (placeBomb) INTENTS_WITH_BOMB[dir.ordinal] else INTENTS_NO_BOMB[dir.ordinal]

        private fun cachedActiveIntent(
            dir: BotMoveDirection,
            placeBomb: Boolean,
            itemDir: BotMoveDirection,
        ): BotBattleIntent {
            val idx = dir.ordinal * 5 + itemDir.ordinal
            return if (placeBomb) INTENTS_USE_ITEM_WITH_BOMB[idx] else INTENTS_USE_ITEM_NO_BOMB[idx]
        }
    }
}
