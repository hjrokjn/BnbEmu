package bnbemu.server.bot.control

import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.model.BotHazardModel
import bnbemu.server.sim.SimKinematicCursor
import kotlin.math.max

/**
 * 30Hz 零信任前向运动学安全护盾（每帧最终不可绕过出口，零堆分配，不受节流与防抖黑名单压制）。
 *
 * 严格防护四类致死失效：
 * 1. **下一步横擦入火 / 节流多帧滑入火区**：同时使用真实 33ms 步长与 45ms 抖动上界步长及连续多帧前向滚动校验；
 *    只要当前位姿安全而迈出 `proposedDir` 会踏入近期 `>= 320 px²` 危险带，立即拦截；
 * 2. **拐角辅助滑入火区**：由于直接调用同源 [BotHazardModel.stepKinematics]（含 `tryAlignOrNudge`），
 *    朝墙推摇杆导致的垂直轴拐角滑移入火同样会被精确检出并否决；
 * 3. **垂直/多侧假安全带主动回拉与急停兜底**：当脚底 `32×15` 框已悬停在即将引爆邻格上方（如 `posY ∈ [40r+50, 40r+58]`），
 *    在 `{NONE, LEFT, UP, RIGHT, DOWN}` 中通过 10 帧（300ms）前向推演选出最快彻底清除受火隐患的方向；
 *    若回拉方向受阻而当前位姿仍 `< 320 px²` 安全，则输出 `-1`（`NONE`）原地急停，绝不回落到会跨过 `320 px²` 的原方向；
 * 4. **绝境最后一刻自动开盾 & 钉子/火上自杀放泡否决**。
 */
internal class KinematicSafetyShield {

    private val cursor = SimKinematicCursor()
    private val jitterCursor = SimKinematicCursor()

    var outDirIdx: Int = -1
        private set
    var outPlaceBomb: Boolean = false
        private set
    var outForceShield: Boolean = false
        private set

    fun filter(
        obs: BattleObservationView,
        hazard: BotHazardModel,
        selfRow: Int,
        selfCol: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        proposedDirIdx: Int,
        proposedPlaceBomb: Boolean,
        alreadyUsingActiveItem: Boolean,
        allowIntentionalHitAtCell: Int = -1,
    ) {
        outForceShield = false
        outPlaceBomb = proposedPlaceBomb

        val selfCell = selfRow * hazard.cols + selfCol

        // 1) 放泡硬护栏：严禁在固定钉子格或当前活跃火焰格无保护落泡自杀
        if (outPlaceBomb) {
            if (selfCell !in 0 until hazard.cellCount ||
                (hazard.isPinTile[selfCell] && invulnEndMs < 650) ||
                (hazard.cellFlameRemMs[selfCell] > 0 && invulnEndMs <= hazard.cellFlameRemMs[selfCell])
            ) {
                outPlaceBomb = false
            }
        }

        // 1.5) 主动吃火模式（MacroPlan.Mode.SELF_BLAST）受控放行：
        //      规划层已校验硬直后/团队安全，当角色位于允许吃火的目标格内时，放行原地等爆或格内微调归心，且禁止自动开盾抵消下马
        if (allowIntentionalHitAtCell >= 0 && selfCell == allowIntentionalHitAtCell) {
            if (proposedDirIdx !in 0..3) {
                outDirIdx = -1
                return
            }
            val dirEnum = BotHazardModel.DIR_ENUMS[proposedDirIdx]
            cursor.set(selfPosX, selfPosY, selfRemSubPx)
            hazard.stepKinematics(cursor, dirEnum, speedLevel, NOMINAL_TICK_MS, 0, canPassBox)
            val nextR = bnbemu.server.sim.SimConfig.pixelToGridRow(cursor.posY, hazard.rows)
            val nextC = bnbemu.server.sim.SimConfig.pixelToGridCol(cursor.posX, hazard.cols)
            if (nextR * hazard.cols + nextC == allowIntentionalHitAtCell) {
                outDirIdx = proposedDirIdx
                return
            }
            outDirIdx = -1
            return
        }

        val checkNow = max(0, invulnEndMs)
        val curOnFlameNow = invulnEndMs <= 0 && hazard.isHitboxUnsafeAtMs(selfPosX, selfPosY, 0)
        val curFirstUnsafeMs = hazard.firstHitboxUnsafeMs(selfPosX, selfPosY, checkNow, BotHazardModel.MAX_HORIZON_MS)

        // 2) 快速放行：当前位姿未进入近端回拉阈值（> PULLBACK_TRIGGER_MS），且无移动指令
        if (proposedDirIdx !in 0..3 && curFirstUnsafeMs > PULLBACK_TRIGGER_MS) {
            outDirIdx = -1
            return
        }

        // 3) 若有移动指令，先校验提出方向在单帧（33ms 标准帧 + 45ms 抖动帧）及短前瞻（3 帧 = 99ms）下是否安全
        var proposedSafe = false
        if (proposedDirIdx in 0..3) {
            proposedSafe = isDirectionSafeOnRollout(
                hazard = hazard,
                startPosX = selfPosX,
                startPosY = selfPosY,
                startRemSubPx = selfRemSubPx,
                dirIdx = proposedDirIdx,
                speedLevel = speedLevel,
                canPassBox = canPassBox,
                invulnEndMs = invulnEndMs,
                curOnFlameNow = curOnFlameNow,
                curFirstUnsafeMs = curFirstUnsafeMs,
            )
        }

        if (proposedSafe) {
            outDirIdx = proposedDirIdx
            return
        }

        // 4) 原方向不安全（或当前待机但脚底探入假安全带 curFirstUnsafeMs < INF_TIME）：
        //    对 5 个候选动作 (-1=NONE, 0=LEFT, 1=UP, 2=RIGHT, 3=DOWN) 执行 10 帧（330ms）同源运动学滚动择优
        val curArea = hazard.hitboxFlameAreaAtMs(selfPosX, selfPosY, 0)
        var bestAct = -1
        var bestScore = Long.MIN_VALUE
        var bestFirstUnsafe = -1

        for (act in -1..3) {
            val eval = evaluateActionRolloutScore(
                hazard = hazard,
                startPosX = selfPosX,
                startPosY = selfPosY,
                startRemSubPx = selfRemSubPx,
                act = act,
                speedLevel = speedLevel,
                canPassBox = canPassBox,
                invulnEndMs = invulnEndMs,
                curOnFlameNow = curOnFlameNow,
                curFirstUnsafeMs = curFirstUnsafeMs,
                curArea = curArea,
                preferredDirIdx = proposedDirIdx,
            )
            if (eval.score > bestScore) {
                bestScore = eval.score
                bestAct = act
                bestFirstUnsafe = eval.survivedUntilMs
            }
        }

        outDirIdx = bestAct

        // 5) 绝境护盾兜底：若最优动作在未来 110ms 内仍必然受火且手握可用护盾，立即开盾保命
        if (!alreadyUsingActiveItem && obs.selfCanUseShieldNow && bestFirstUnsafe in 0..110) {
            outForceShield = true
        }
    }

    private fun isDirectionSafeOnRollout(
        hazard: BotHazardModel,
        startPosX: Int,
        startPosY: Int,
        startRemSubPx: Long,
        dirIdx: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        curOnFlameNow: Boolean,
        curFirstUnsafeMs: Int,
    ): Boolean {
        val dirEnum = BotHazardModel.DIR_ENUMS[dirIdx]

        // 校验 45ms 抖动上界单帧不一步踏入活跃/即爆火焰（覆盖在线 Netty tick 抖动 + 余数进位）
        jitterCursor.set(startPosX, startPosY, startRemSubPx)
        hazard.stepKinematics(jitterCursor, dirEnum, speedLevel, JITTER_TICK_MS, 0, canPassBox)
        if (!curOnFlameNow) {
            val jCheckFrom = max(0, invulnEndMs)
            if (jCheckFrom <= IMMINENT_VETO_MS &&
                hazard.isHitboxUnsafeMsRange(jitterCursor.posX, jitterCursor.posY, jCheckFrom, IMMINENT_VETO_MS)
            ) {
                return false
            }
        }

        // 校验标准 33ms 连续前瞻
        cursor.set(startPosX, startPosY, startRemSubPx)
        var tMs = 0
        var lookaheadTicks = if (curFirstUnsafeMs < PULLBACK_TRIGGER_MS) 8 else 3
        var enteredNearHazardMs = BotHazardModel.INF_TIME
        var tick = 1
        while (tick <= lookaheadTicks) {
            hazard.stepKinematics(cursor, dirEnum, speedLevel, NOMINAL_TICK_MS, tMs, canPassBox)
            val nextMs = tMs + NOMINAL_TICK_MS.toInt()
            val checkFrom = max(tMs, invulnEndMs)
            if (!curOnFlameNow && checkFrom <= nextMs + 90) {
                if (hazard.isHitboxUnsafeMsRange(cursor.posX, cursor.posY, checkFrom, nextMs + 90)) {
                    return false
                }
            }
            // 门控一致性：若当前仍在 >= PULLBACK_TRIGGER_MS 安全/长引信区，但迈出第一步就会落入下一帧会触发回拉的
            // 近端必爆带（剩余 < PULLBACK_TRIGGER_MS），提前按同等 8 帧直线标准检验，避免“本帧放行→下帧拽回”高频抽搐
            if (tick == 1 && !curOnFlameNow && curFirstUnsafeMs >= PULLBACK_TRIGGER_MS) {
                val nextTriggerLimit = nextMs + PULLBACK_TRIGGER_MS - 1
                val step1Unsafe = hazard.firstHitboxUnsafeMs(
                    cursor.posX, cursor.posY, max(nextMs, invulnEndMs), nextTriggerLimit,
                )
                if (step1Unsafe != BotHazardModel.INF_TIME && step1Unsafe < curFirstUnsafeMs) {
                    enteredNearHazardMs = step1Unsafe
                    lookaheadTicks = 9
                }
            }
            tMs = nextMs
            tick++
        }

        // 若当前脚底已悬在近端即将引爆的假安全带上（curFirstUnsafeMs < PULLBACK_TRIGGER_MS），
        // 或第一步就会踏入近端必爆带，要求沿 proposedDir 走完前瞻后必须已经脱离危险或延长存活窗口，否则触发回拉/门外拦截！
        val requiredAfterUnsafeMs = when {
            curFirstUnsafeMs < PULLBACK_TRIGGER_MS -> curFirstUnsafeMs
            enteredNearHazardMs != BotHazardModel.INF_TIME -> enteredNearHazardMs
            else -> -1
        }
        if (requiredAfterUnsafeMs >= 0) {
            val afterUnsafe = hazard.firstHitboxUnsafeMs(
                cursor.posX, cursor.posY, max(tMs, invulnEndMs), BotHazardModel.MAX_HORIZON_MS,
            )
            if (afterUnsafe <= requiredAfterUnsafeMs) {
                return false
            }
        }

        return true
    }

    private class RolloutEval(var score: Long = Long.MIN_VALUE, var survivedUntilMs: Int = 0)
    private val evalScratch = RolloutEval()

    private fun evaluateActionRolloutScore(
        hazard: BotHazardModel,
        startPosX: Int,
        startPosY: Int,
        startRemSubPx: Long,
        act: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        curOnFlameNow: Boolean,
        curFirstUnsafeMs: Int,
        curArea: Int,
        preferredDirIdx: Int,
    ): RolloutEval {
        if (act < 0) {
            val s = when {
                curFirstUnsafeMs == BotHazardModel.INF_TIME -> 1_000_000L - curArea * 10L
                curFirstUnsafeMs > PULLBACK_TRIGGER_MS -> curFirstUnsafeMs.toLong() * 100L + 50L
                else -> curFirstUnsafeMs.toLong() * 100L - curArea * 10L
            }
            evalScratch.score = s
            evalScratch.survivedUntilMs = curFirstUnsafeMs
            return evalScratch
        }

        val dirEnum = BotHazardModel.DIR_ENUMS[act]

        // 先测 45ms 抖动单步：若当前未着火而 45ms 单步会比原地更早踏入活跃/即爆火焰，严厉扣分淘汰
        jitterCursor.set(startPosX, startPosY, startRemSubPx)
        hazard.stepKinematics(jitterCursor, dirEnum, speedLevel, JITTER_TICK_MS, 0, canPassBox)
        if (!curOnFlameNow && invulnEndMs <= 60) {
            val jHitMs = hazard.firstHitboxUnsafeMs(jitterCursor.posX, jitterCursor.posY, max(0, invulnEndMs), 60)
            if (jHitMs != BotHazardModel.INF_TIME && jHitMs < curFirstUnsafeMs) {
                evalScratch.score = -10_000_000L
                evalScratch.survivedUntilMs = jHitMs
                return evalScratch
            }
        }

        cursor.set(startPosX, startPosY, startRemSubPx)
        hazard.stepKinematics(cursor, dirEnum, speedLevel, NOMINAL_TICK_MS, 0, canPassBox)
        if (!cursor.moved) {
            evalScratch.score = -9_000_000L
            evalScratch.survivedUntilMs = 0
            return evalScratch
        }
        val firstStepArea = hazard.hitboxFlameAreaAtMs(cursor.posX, cursor.posY, NOMINAL_TICK_MS.toInt())

        cursor.set(startPosX, startPosY, startRemSubPx)
        var tMs = 0
        var clearedAtTick = -1
        var hitAtMs = BotHazardModel.INF_TIME
        for (tick in 1..ROLLOUT_TICKS) {
            hazard.stepKinematics(cursor, dirEnum, speedLevel, NOMINAL_TICK_MS, tMs, canPassBox)
            val nextMs = tMs + NOMINAL_TICK_MS.toInt()
            val checkFrom = max(tMs, invulnEndMs)
            if (!curOnFlameNow && checkFrom <= nextMs) {
                val hitMs = hazard.firstHitboxUnsafeMs(cursor.posX, cursor.posY, checkFrom, nextMs)
                if (hitMs != BotHazardModel.INF_TIME) {
                    if (hitMs < curFirstUnsafeMs) {
                        // 比原地更早撞火/进泡：严厉惩罚淘汰
                        evalScratch.score = hitMs.toLong() * 100L - 500_000L
                        evalScratch.survivedUntilMs = hitMs
                        return evalScratch
                    }
                    // 当前位姿本身已在 ROLLOUT_TICKS (330ms) 内必爆，且该方向在 [0, curFirstUnsafeMs) 未提前踩火；
                    // 按精确命中时刻参与择优，避免单方向直线推演无法表达 L 形转弯时将其误判为 -500_000 并钉死原地。
                    hitAtMs = hitMs
                    break
                }
            }
            tMs = nextMs
            val remUnsafe = hazard.firstHitboxUnsafeMs(cursor.posX, cursor.posY, max(tMs, invulnEndMs), BotHazardModel.MAX_HORIZON_MS)
            if (remUnsafe == BotHazardModel.INF_TIME &&
                hazard.hitboxFlameAreaAtMs(cursor.posX, cursor.posY, tMs) == 0 &&
                tick >= 3
            ) {
                clearedAtTick = tick
                break
            }
        }

        val finalFirstHit = if (hitAtMs != BotHazardModel.INF_TIME) {
            hitAtMs
        } else {
            hazard.firstHitboxUnsafeMs(cursor.posX, cursor.posY, max(tMs, invulnEndMs), BotHazardModel.MAX_HORIZON_MS)
        }
        val r = bnbemu.server.sim.SimConfig.pixelToGridRow(cursor.posY, hazard.rows)
        val c = bnbemu.server.sim.SimConfig.pixelToGridCol(cursor.posX, hazard.cols)
        val distToCenter = kotlin.math.abs(BotHazardModel.cellCenterX(c) - cursor.posX) +
            kotlin.math.abs(BotHazardModel.cellCenterY(r) - cursor.posY)
        // 近端必爆撤离期（<= 900ms）内，若 preferredDirIdx 不缩短存活时长且不加重活跃火焰擦边面积，
        // 偏好加分（300）需高于最大格内偏移惩罚（40 * 5 = 200），避免拐角微调导致多格 L 形逃生输给原地 NONE。
        val prefBonus = if (act == preferredDirIdx) {
            if (curFirstUnsafeMs <= PULLBACK_TRIGGER_MS &&
                finalFirstHit >= curFirstUnsafeMs &&
                (firstStepArea == 0 || firstStepArea <= curArea)
            ) {
                300L
            } else {
                15L
            }
        } else {
            0L
        }

        val totalScore = if (finalFirstHit == BotHazardModel.INF_TIME) {
            val speedClearBonus = if (clearedAtTick > 0) (ROLLOUT_TICKS + 2 - clearedAtTick) * 5_000L else 0L
            2_000_000L + speedClearBonus - distToCenter * 12L + prefBonus
        } else {
            finalFirstHit.toLong() * 100L - firstStepArea * 10L - distToCenter * 5L + prefBonus
        }

        evalScratch.score = totalScore
        evalScratch.survivedUntilMs = finalFirstHit
        return evalScratch
    }

    companion object {
        private const val NOMINAL_TICK_MS = 33L
        private const val JITTER_TICK_MS = 45L
        private const val IMMINENT_VETO_MS = 210
        internal const val PULLBACK_TRIGGER_MS = BotHazardModel.URGENT_HAZARD_MS
        private const val ROLLOUT_TICKS = 10
    }
}
