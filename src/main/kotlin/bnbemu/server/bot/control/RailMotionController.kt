package bnbemu.server.bot.control

import bnbemu.server.bot.model.BotHazardModel
import bnbemu.server.bot.nav.BotSippNavigator
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimKinematicCursor
import kotlin.math.abs
import kotlin.math.max

/**
 * 30Hz 格心轨道运动控制器（每帧必跑，零堆分配）。
 *
 * 核心职责：
 * 1. **格心轨道不变量（Center-Rail Invariant）**：在常规移动切换轴向时，自动先沿原轴收敛到当前格心轨道
 *    （横移锁 `posY = 40r + 39`，纵移锁 `posX = 40c`）再转向目标轴，从源头杜绝角色在开阔走廊因越过逻辑格中线
 *    （`posY = 40r + 58`）过早横转而滑入 `posY ∈ [40r+50, 40r+58]` 垂直假安全带；
 * 2. **跨节流帧自动推进航点**：在两次重规划之间（60ms 节流窗内），一旦当前帧精确踩上 `firstWaypointCell` 格心，
 *    当帧无缝衔接到 `secondWaypointCell`，消除节流过冲；
 * 3. **精确推箱对正与亚格碰触框追踪**：推箱前强制归位 `(40c, 40r + 39)` 避免被 `tryAlignOrNudge` 拐角弹开；
 *    救人/补刀时精确收敛入 `[rectMinX..rectMaxX] × [rectMinY..rectMaxY]`（支持同格与隔格边缘 `32px` 探身碰触）。
 */
internal class RailMotionController {

    private val cursor = SimKinematicCursor()

    fun track(
        plan: MacroPlan,
        hazard: BotHazardModel,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
    ): Int {
        return when (plan.mode) {
            MacroPlan.Mode.IDLE -> -1
            MacroPlan.Mode.PUSH_BOX -> trackPushBox(
                plan, hazard, selfCell, selfPosX, selfPosY, selfRemSubPx, speedLevel, canPassBox, invulnEndMs,
            )
            MacroPlan.Mode.TOUCH_RECT -> trackTouchRect(
                plan, hazard, selfCell, selfPosX, selfPosY, selfRemSubPx, speedLevel, canPassBox, invulnEndMs,
            )
            MacroPlan.Mode.RAIL_WAYPOINTS -> trackRailWaypoints(
                plan, hazard, selfCell, selfPosX, selfPosY, selfRemSubPx, speedLevel, canPassBox, invulnEndMs,
            )
            MacroPlan.Mode.SELF_BLAST -> trackSelfBlast(
                plan, hazard, selfCell, selfPosX, selfPosY, selfRemSubPx, speedLevel, canPassBox, invulnEndMs,
            )
        }
    }

    private fun trackSelfBlast(
        plan: MacroPlan,
        hazard: BotHazardModel,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
    ): Int {
        val standCell = plan.blastStandCell
        if (standCell !in 0 until hazard.cellCount) return -1
        if (selfCell == standCell) {
            // 站在目标吃火格内：尽量向格心收敛，确保 32×15 脚底框稳稳落在水柱覆盖区内（>= 320 px²）
            val cols = hazard.cols
            val sr = standCell / cols
            val sc = standCell % cols
            val cx = BotHazardModel.cellCenterX(sc)
            val cy = BotHazardModel.cellCenterY(sr)
            val dx = cx - selfPosX
            val dy = cy - selfPosY
            if (abs(dx) <= 2 && abs(dy) <= 2) return -1
            val primaryDir = if (abs(dx) >= abs(dy)) {
                if (dx < 0) 0 else 2
            } else {
                if (dy < 0) 1 else 3
            }
            cursor.set(selfPosX, selfPosY, selfRemSubPx)
            hazard.stepKinematics(cursor, BotHazardModel.DIR_ENUMS[primaryDir], speedLevel, 30L, 0, canPassBox)
            if (cursor.moved &&
                SimConfig.pixelToGridRow(cursor.posY, hazard.rows) == sr &&
                SimConfig.pixelToGridCol(cursor.posX, cols) == sc &&
                abs(cursor.posX - cx) + abs(cursor.posY - cy) < abs(dx) + abs(dy)
            ) {
                return primaryDir
            }
            return -1
        }
        return trackRailWaypoints(
            plan, hazard, selfCell, selfPosX, selfPosY, selfRemSubPx, speedLevel, canPassBox, invulnEndMs,
        )
    }

    private fun trackPushBox(
        plan: MacroPlan,
        hazard: BotHazardModel,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
    ): Int {
        val standCell = plan.pushStandCell
        if (standCell !in 0 until hazard.cellCount) return -1
        val cols = hazard.cols
        if (selfCell == standCell) {
            val sr = standCell / cols
            val sc = standCell % cols
            val cx = BotHazardModel.cellCenterX(sc)
            val cy = BotHazardModel.cellCenterY(sr)
            val pushHoriz = BotHazardModel.DIR_DC.getOrElse(plan.pushDirIdx) { 0 } != 0
            if (pushHoriz && selfPosY != cy) {
                val dirY = if (cy < selfPosY) 1 else 3
                cursor.set(selfPosX, selfPosY, selfRemSubPx)
                hazard.stepKinematics(cursor, BotHazardModel.DIR_ENUMS[dirY], speedLevel, 30L, 0, canPassBox)
                // 只要该步能拉近与格心 cy 的距离且安全，就继续归心（直至 0px 或最小离散残差）
                if (cursor.moved && abs(cursor.posY - cy) < abs(selfPosY - cy) &&
                    (invulnEndMs > 100 || !hazard.isHitboxUnsafeMsRange(cursor.posX, cursor.posY, max(0, invulnEndMs), 100))
                ) {
                    return dirY
                }
            } else if (!pushHoriz && selfPosX != cx) {
                val dirX = if (cx < selfPosX) 0 else 2
                cursor.set(selfPosX, selfPosY, selfRemSubPx)
                hazard.stepKinematics(cursor, BotHazardModel.DIR_ENUMS[dirX], speedLevel, 30L, 0, canPassBox)
                if (cursor.moved && abs(cursor.posX - cx) < abs(selfPosX - cx) &&
                    (invulnEndMs > 100 || !hazard.isHitboxUnsafeMsRange(cursor.posX, cursor.posY, max(0, invulnEndMs), 100))
                ) {
                    return dirX
                }
            }
            return plan.pushDirIdx
        }
        return trackRailWaypoints(
            plan, hazard, selfCell, selfPosX, selfPosY, selfRemSubPx, speedLevel, canPassBox, invulnEndMs,
        )
    }

    private fun trackTouchRect(
        plan: MacroPlan,
        hazard: BotHazardModel,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
    ): Int {
        val inRectX = selfPosX in plan.rectMinX..plan.rectMaxX
        val inRectY = selfPosY in plan.rectMinY..plan.rectMaxY
        if (inRectX && inRectY) return -1

        val cols = hazard.cols
        val selfR = selfCell / cols
        val selfC = selfCell % cols
        val appCell = plan.approachCell
        if (appCell in 0 until hazard.cellCount && appCell != selfCell) {
            val ar = appCell / cols
            val ac = appCell % cols
            val wp = plan.firstWaypointCell
            if (abs(ar - selfR) + abs(ac - selfC) > 1 || (wp >= 0 && wp != selfCell && wp != appCell)) {
                return trackRailWaypoints(
                    plan, hazard, selfCell, selfPosX, selfPosY, selfRemSubPx, speedLevel, canPassBox, invulnEndMs,
                )
            }
        }

        val dx = axisDelta(selfPosX, plan.rectMinX, plan.rectMaxX)
        val dy = axisDelta(selfPosY, plan.rectMinY, plan.rectMaxY)
        val dirX = if (dx < 0) 0 else if (dx > 0) 2 else -1
        val dirY = if (dy < 0) 1 else if (dy > 0) 3 else -1

        val firstDir: Int
        val secondDir: Int
        if (abs(dx) >= abs(dy)) {
            firstDir = dirX
            secondDir = dirY
        } else {
            firstDir = dirY
            secondDir = dirX
        }

        if (firstDir in 0..3 && canStepSafelyTowardRect(
                hazard, selfPosX, selfPosY, selfRemSubPx, firstDir, speedLevel, canPassBox, invulnEndMs, plan,
            )
        ) {
            return firstDir
        }
        if (secondDir in 0..3 && canStepSafelyTowardRect(
                hazard, selfPosX, selfPosY, selfRemSubPx, secondDir, speedLevel, canPassBox, invulnEndMs, plan,
            )
        ) {
            return secondDir
        }

        // 若主轴被转角阻挡，先向当前格格心微调脱离卡角
        val cx = BotHazardModel.cellCenterX(selfC)
        val cy = BotHazardModel.cellCenterY(selfR)
        if (dx != 0 && dy == 0 && selfPosY != cy) {
            val alignYDir = if (cy < selfPosY) 1 else 3
            if (canMakeSafeStep(hazard, selfPosX, selfPosY, selfRemSubPx, alignYDir, speedLevel, canPassBox, invulnEndMs)) {
                return alignYDir
            }
        } else if (dy != 0 && dx == 0 && selfPosX != cx) {
            val alignXDir = if (cx < selfPosX) 0 else 2
            if (canMakeSafeStep(hazard, selfPosX, selfPosY, selfRemSubPx, alignXDir, speedLevel, canPassBox, invulnEndMs)) {
                return alignXDir
            }
        }
        return -1
    }

    private fun trackRailWaypoints(
        plan: MacroPlan,
        hazard: BotHazardModel,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
    ): Int {
        val cols = hazard.cols
        val stepTol = BotSippNavigator.maxStepPxForSpeed(speedLevel)
        var wp = plan.firstWaypointCell
        if (wp in 0 until hazard.cellCount) {
            val wx = BotHazardModel.cellCenterX(wp % cols)
            val wy = BotHazardModel.cellCenterY(wp / cols)
            if (BotSippNavigator.isOnColRail(selfPosX, wx, stepTol) &&
                BotSippNavigator.isOnRowRail(selfPosY, wy, stepTol)
            ) {
                // 已进入第一航点零探出安全轨道带：当帧自动衔接至第二航点，杜绝离散步长跨过格心引发折返震荡
                plan.firstWaypointCell = plan.secondWaypointCell
                plan.secondWaypointCell = -1
                plan.preferredFirstDir = -1
                wp = plan.firstWaypointCell
            }
        }

        if (wp !in 0 until hazard.cellCount) {
            return if (plan.preferredFirstDir in 0..3) plan.preferredFirstDir else -1
        }

        val targetR = wp / cols
        val targetC = wp % cols
        val tx = BotHazardModel.cellCenterX(targetC)
        val ty = BotHazardModel.cellCenterY(targetR)
        val onCol = BotSippNavigator.isOnColRail(selfPosX, tx, stepTol)
        val onRow = BotSippNavigator.isOnRowRail(selfPosY, ty, stepTol)
        if (onCol && onRow) return -1

        val dx = if (onCol) 0 else tx - selfPosX
        val dy = if (onRow) 0 else ty - selfPosY

        // 若 SIPP 运动学桥接在紧急逃生下显式选定了“先冲出当前列/行再归心”的切角首步，且该步仍朝向目标推进，则尊重之
        val pref = plan.preferredFirstDir
        if (plan.isUrgentOrDanger && pref in 0..3) {
            val reducesDist = (pref == 0 && tx < selfPosX) || (pref == 2 && tx > selfPosX) ||
                (pref == 1 && ty < selfPosY) || (pref == 3 && ty > selfPosY)
            if (reducesDist &&
                canMakeSafeStep(hazard, selfPosX, selfPosY, selfRemSubPx, pref, speedLevel, canPassBox, invulnEndMs)
            ) {
                return pref
            }
        }

        // 常规导航严格执行格心轨道不变量：
        // 若目标航点是横向移动，先将 Y 拉入零探出安全轨道带 [40r+39-stepTol, 40r+40] 再横移；
        // 若目标航点是纵向移动，先将 X 拉入列轨道带 [40c-halfTol, 40c+halfTol] 再纵移！
        val selfR = selfCell / cols
        val selfC = selfCell % cols
        val movingHorizontally = targetC != selfC && targetR == selfR
        val movingVertically = targetR != selfR && targetC == selfC
        val preferVerticalFirst = when {
            movingHorizontally -> true
            movingVertically -> false
            else -> abs(dy) <= abs(dx)
        }

        return steerAlongRailBands(
            hazard = hazard,
            selfPosX = selfPosX,
            selfPosY = selfPosY,
            selfRemSubPx = selfRemSubPx,
            dx = dx,
            dy = dy,
            speedLevel = speedLevel,
            canPassBox = canPassBox,
            invulnEndMs = invulnEndMs,
            preferVerticalFirst = preferVerticalFirst,
        )
    }

    private fun steerAlongRailBands(
        hazard: BotHazardModel,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        dx: Int,
        dy: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        preferVerticalFirst: Boolean,
    ): Int {
        if (dx == 0 && dy == 0) return -1

        val dirX = if (dx < 0) 0 else if (dx > 0) 2 else -1
        val dirY = if (dy < 0) 1 else if (dy > 0) 3 else -1

        val first = if (preferVerticalFirst) (if (dirY >= 0) dirY else dirX) else (if (dirX >= 0) dirX else dirY)
        val second = if (preferVerticalFirst) (if (dirY >= 0) dirX else -1) else (if (dirX >= 0) dirY else -1)

        if (first in 0..3 &&
            canMakeSafeStep(hazard, selfPosX, selfPosY, selfRemSubPx, first, speedLevel, canPassBox, invulnEndMs)
        ) {
            return first
        }
        if (second in 0..3 &&
            canMakeSafeStep(hazard, selfPosX, selfPosY, selfRemSubPx, second, speedLevel, canPassBox, invulnEndMs)
        ) {
            return second
        }
        return first
    }

    private fun canStepSafelyTowardRect(
        hazard: BotHazardModel,
        posX: Int,
        posY: Int,
        remSubPx: Long,
        dirIdx: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
        plan: MacroPlan,
    ): Boolean {
        val beforeDist = abs(axisDelta(posX, plan.rectMinX, plan.rectMaxX)) +
            abs(axisDelta(posY, plan.rectMinY, plan.rectMaxY))
        cursor.set(posX, posY, remSubPx)
        hazard.stepKinematics(cursor, BotHazardModel.DIR_ENUMS[dirIdx], speedLevel, 33L, 0, canPassBox)
        if (!cursor.moved) return false
        val afterDist = abs(axisDelta(cursor.posX, plan.rectMinX, plan.rectMaxX)) +
            abs(axisDelta(cursor.posY, plan.rectMinY, plan.rectMaxY))
        if (afterDist >= beforeDist) return false
        val checkStart = max(0, invulnEndMs)
        return checkStart > 120 || !hazard.isHitboxUnsafeMsRange(cursor.posX, cursor.posY, checkStart, 120)
    }

    private fun canMakeSafeStep(
        hazard: BotHazardModel,
        posX: Int,
        posY: Int,
        remSubPx: Long,
        dirIdx: Int,
        speedLevel: Int,
        canPassBox: Boolean,
        invulnEndMs: Int,
    ): Boolean {
        cursor.set(posX, posY, remSubPx)
        hazard.stepKinematics(cursor, BotHazardModel.DIR_ENUMS[dirIdx], speedLevel, 33L, 0, canPassBox)
        if (!cursor.moved) return false
        val checkStart = max(0, invulnEndMs)
        return checkStart > 100 || !hazard.isHitboxUnsafeMsRange(cursor.posX, cursor.posY, checkStart, 100)
    }

    companion object {
        private fun axisDelta(pos: Int, minBound: Int, maxBound: Int): Int = when {
            pos < minBound -> minBound - pos
            pos > maxBound -> maxBound - pos
            else -> 0
        }
    }
}
