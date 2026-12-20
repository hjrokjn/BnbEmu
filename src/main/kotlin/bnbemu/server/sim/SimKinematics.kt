package bnbemu.server.sim

import bnbemu.data.TileDirMask
import bnbemu.server.bot.BotMoveDirection

/**
 * 零堆分配单角色运动学游标（每仿真实例 / 每 Bot 大脑独享复用，无装箱返回值）。
 */
class SimKinematicCursor {
    var posX: Int = 0
    var posY: Int = 0
    var moveRemainderSubPx: Long = 0L
    var actualDir: BotMoveDirection = BotMoveDirection.NONE
    var moved: Boolean = false
    var attemptedStepPx: Int = 0

    fun set(posX: Int, posY: Int, moveRemainderSubPx: Long = 0L) {
        this.posX = posX
        this.posY = posY
        this.moveRemainderSubPx = moveRemainderSubPx
        this.actualDir = BotMoveDirection.NONE
        this.moved = false
        this.attemptedStepPx = 0
    }

    fun copyFrom(other: SimKinematicCursor) {
        this.posX = other.posX
        this.posY = other.posY
        this.moveRemainderSubPx = other.moveRemainderSubPx
        this.actualDir = other.actualDir
        this.moved = other.moved
        this.attemptedStepPx = other.attemptedStepPx
    }
}

/**
 * [BattleSimulation] 与新版 Bot 共用的权威像素运动学纯函数内核（零分配、零锁、`inline` 零闭包开销）。
 *
 * 严格对齐 `CA.exe CGameStage_Update`（30ms/tick）+ `sub_464545` + `sub_4636D2`：
 * - 亚像素余数累积：`(moveRemainderSubPx + speedLevel * dtMs) / 30`；
 * - 砖块/可毁块采用 `40×40` 包围盒碰撞与 `alreadyInCell`（未脱离可毁块前允许继续移动）；
 * - 水泡采用四边内缩 `15px` 的 `10×10` 中心碰撞盒（`SimConfig.BOMB_COLLISION_INSET_PX`）与 `alreadyInBombCell`；
 * - 贴墙/贴水泡缩短步长与单侧通畅时的垂直轴拐角辅助滑移（`tryAlignOrNudge`），严格对齐原版 `CA.exe` 死区，不对可移动箱子额外自动滑齐。
 */
object SimKinematics {

    inline fun step(
        cursor: SimKinematicCursor,
        dir: BotMoveDirection,
        effectiveSpeedLevel: Int,
        dtMs: Long,
        width: Int,
        height: Int,
        canPassBox: Boolean,
        isWalkable: (row: Int, col: Int) -> Boolean,
        isDestructible: (row: Int, col: Int) -> Boolean,
        hasActiveBomb: (row: Int, col: Int) -> Boolean,
        canAlignMovableBox: (boxRow: Int, boxCol: Int, dir: BotMoveDirection) -> Boolean = { _, _, _ -> false },
        tickDivisorMs: Long = SimConfig.CLIENT_TICK_MS,
        tileMoveMask: (row: Int, col: Int) -> Int = { _, _ -> TileDirMask.ALL },
    ) {
        cursor.actualDir = dir
        cursor.moved = false
        cursor.attemptedStepPx = 0

        if (dir == BotMoveDirection.NONE) {
            cursor.moveRemainderSubPx = 0L
            return
        }

        val clampedDt = dtMs.coerceIn(1L, 200L)
        val divisor = tickDivisorMs.coerceAtLeast(1L)
        val pxPerClientTick = effectiveSpeedLevel.coerceIn(1, 12).toLong()
        val totalSubPx = cursor.moveRemainderSubPx + pxPerClientTick * clampedDt
        cursor.moveRemainderSubPx = totalSubPx % divisor
        val stepPx = (totalSubPx / divisor).toInt()
        cursor.attemptedStepPx = stepPx

        val cell = SimConfig.CELL_PX
        val maxPosX = (width - 1) * cell
        val maxPosY = (height - 1) * cell + (cell - 1)

        var remaining = stepPx
        while (remaining > 0) {
            val chunk = if (remaining > SimConfig.MAX_SUBSTEP_PX) SimConfig.MAX_SUBSTEP_PX else remaining
            remaining -= chunk
            val curX = cursor.posX
            val curY = cursor.posY
            val candX = (curX + dir.dx * chunk).coerceIn(SimConfig.MIN_POS_X, maxPosX)
            val candY = (curY + dir.dy * chunk).coerceIn(SimConfig.MIN_POS_Y, maxPosY)

            if ((candX != curX || candY != curY) &&
                canOccupy(
                    curX, curY, candX, candY, width, height, canPassBox,
                    isWalkable, isDestructible, hasActiveBomb, tileMoveMask,
                )
            ) {
                cursor.posX = candX
                cursor.posY = candY
                cursor.actualDir = dir
                cursor.moved = true
            } else {
                val nudgedDir = tryAlignOrNudge(
                    cursor = cursor,
                    dir = dir,
                    stepPx = chunk,
                    width = width,
                    height = height,
                    maxPosX = maxPosX,
                    maxPosY = maxPosY,
                    canPassBox = canPassBox,
                    isWalkable = isWalkable,
                    isDestructible = isDestructible,
                    hasActiveBomb = hasActiveBomb,
                    tileMoveMask = tileMoveMask,
                )
                if (nudgedDir != null) {
                    cursor.actualDir = nudgedDir
                    cursor.moved = true
                } else {
                    break
                }
            }
        }

        if (stepPx > 0 && !cursor.moved) {
            cursor.moveRemainderSubPx = 0L
        }
    }

    inline fun canOccupy(
        curX: Int,
        curY: Int,
        nextX: Int,
        nextY: Int,
        width: Int,
        height: Int,
        canPassBox: Boolean,
        isWalkable: (row: Int, col: Int) -> Boolean,
        isDestructible: (row: Int, col: Int) -> Boolean,
        hasActiveBomb: (row: Int, col: Int) -> Boolean,
        tileMoveMask: (row: Int, col: Int) -> Int = { _, _ -> TileDirMask.ALL },
    ): Boolean {
        val cell = SimConfig.CELL_PX
        val maxRight = width * cell - 1
        val maxBottom = height * cell - 1
        val nextTop = nextY - (cell - 1)
        val nextRight = nextX + cell - 1
        if (nextX < 0 || nextTop < 0 || nextRight > maxRight || nextY > maxBottom) {
            return false
        }

        // 1) 第一段碰撞（对齐 CA.exe sub_4636D2 + sub_56133D/sub_560803）：
        //    砖块、可毁块与水泡均受 40×40 完整包围盒阻挡；完全脱离水泡格或从外部靠近时水泡等同于普通方块
        val curMinCol = curX / cell
        val curMaxCol = (curX + cell - 1) / cell
        val curMinRow = (curY - (cell - 1)) / cell
        val curMaxRow = curY / cell

        val nextMinCol = nextX / cell
        val nextMaxCol = nextRight / cell
        val nextMinRow = nextTop / cell
        val nextMaxRow = nextY / cell

        for (r in nextMinRow..nextMaxRow) {
            for (c in nextMinCol..nextMaxCol) {
                val alreadyInCell = r in curMinRow..curMaxRow && c in curMinCol..curMaxCol
                val passable = isWalkable(r, c) || (canPassBox && isDestructible(r, c))
                if (!passable && !(alreadyInCell && isDestructible(r, c))) {
                    return false
                }
                if (!alreadyInCell && hasActiveBomb(r, c)) {
                    return false
                }
                // 对齐 CA.exe sub_4784B1：方向受限可穿行方块（帐篷/防空洞/加油站等）禁止跨越封闭侧壁
                val mask = tileMoveMask(r, c)
                if (mask != TileDirMask.ALL && mask != TileDirMask.NONE) {
                    val cellLeft = c * cell
                    val cellTop = r * cell
                    if ((mask and TileDirMask.BIT_LEFT) == 0 && nextX < cellLeft) return false
                    if ((mask and TileDirMask.BIT_RIGHT) == 0 && nextRight > cellLeft + cell - 1) return false
                    if ((mask and TileDirMask.BIT_UP) == 0 && nextTop < cellTop) return false
                    if ((mask and TileDirMask.BIT_DOWN) == 0 && nextY > cellTop + cell - 1) return false
                }
            }
        }

        // 2) 第二段水泡碰撞（对齐 CA.exe sub_4636D2 + sub_53447C）：
        //    即使 40×40 盒仍与水泡格有少量重叠，只要内缩 15px 的 10×10 中心盒已离开水泡格，即禁止折返穿回水泡
        val inset = SimConfig.BOMB_COLLISION_INSET_PX
        val curBombMinCol = (curX + inset) / cell
        val curBombMaxCol = (curX + cell - 1 - inset) / cell
        val curBombMinRow = (curY - (cell - 1) + inset) / cell
        val curBombMaxRow = (curY - inset) / cell

        val nextBombMinCol = (nextX + inset) / cell
        val nextBombMaxCol = (nextRight - inset) / cell
        val nextBombMinRow = (nextTop + inset) / cell
        val nextBombMaxRow = (nextY - inset) / cell

        for (r in nextBombMinRow..nextBombMaxRow) {
            for (c in nextBombMinCol..nextBombMaxCol) {
                val alreadyInBombCell = r in curBombMinRow..curBombMaxRow && c in curBombMinCol..curBombMaxCol
                if (!alreadyInBombCell && hasActiveBomb(r, c)) {
                    return false
                }
            }
        }
        return true
    }

    @PublishedApi
    internal inline fun tryAlignOrNudge(
        cursor: SimKinematicCursor,
        dir: BotMoveDirection,
        stepPx: Int,
        width: Int,
        height: Int,
        maxPosX: Int,
        maxPosY: Int,
        canPassBox: Boolean,
        isWalkable: (row: Int, col: Int) -> Boolean,
        isDestructible: (row: Int, col: Int) -> Boolean,
        hasActiveBomb: (row: Int, col: Int) -> Boolean,
        tileMoveMask: (row: Int, col: Int) -> Int = { _, _ -> TileDirMask.ALL },
    ): BotMoveDirection? {
        val curX = cursor.posX
        val curY = cursor.posY
        val cell = SimConfig.CELL_PX

        // 1) 缩短步长紧贴墙边/水泡边
        for (d in stepPx - 1 downTo 1) {
            val nx = (curX + dir.dx * d).coerceIn(SimConfig.MIN_POS_X, maxPosX)
            val ny = (curY + dir.dy * d).coerceIn(SimConfig.MIN_POS_Y, maxPosY)
            if ((nx != curX || ny != curY) &&
                canOccupy(
                    curX, curY, nx, ny, width, height, canPassBox,
                    isWalkable, isDestructible, hasActiveBomb, tileMoveMask,
                )
            ) {
                cursor.posX = nx
                cursor.posY = ny
                return dir
            }
        }

        // 2) 拐角辅助（对齐 CA.exe sub_46876E + sub_45B5BC + sub_467599 / sub_467741）：
        //    仅当角色沿移动轴已贴齐 40px 格线（sub_45B5BC：横移 curX % 40 == 0，纵移 (curY - 39) % 40 == 0）
        //    且正交轴跨两格、前方一格通畅另一格受阻、并满足原版死区阈值时，才向通畅格中心滑齐：
        //    - 横向（sub_467599，Y 参考点 topY + 30）：
        //      上方通畅（向上滑）：topY + 30 < r1 * 40 + 14（remY <= 23，死区 24..39 共 16px）
        //      下方通畅（向下滑）：topY + 30 >= r0 * 40 + 26（remY >= 1，死区 0px）
        //    - 纵向（sub_467741，X 参考点 curX + 20）：
        //      左侧通畅（向左滑）：curX + 20 < c1 * 40 + 14（remX <= 33，死区 34..39 共 6px）
        //      右侧通畅（向右滑）：curX + 20 >= c0 * 40 + 26（remX >= 6，死区 1..5 共 5px）
        //    未完全走出刚放置的水泡（被 15px 内缩盒挡在模 40 余 15/25 处）折返朝水泡中心走时不会触发滑行，
        //    只有完全走出水泡贴齐格线后才会当作普通方块在边角触发滑行。
        if (dir.dx != 0) {
            if (curX % cell == 0) {
                val topY = curY - (cell - 1)
                val rem = topY % cell
                if (rem != 0) {
                    val r0 = topY / cell
                    val r1 = curY / cell
                    val curCol = curX / cell
                    val targetCol = curCol + dir.dx
                    if (targetCol in 0 until width) {
                        val dirIdx = dir.dirIndex
                        val r0Open = r0 in 0 until height &&
                            (isWalkable(r0, targetCol) || (canPassBox && isDestructible(r0, targetCol))) &&
                            !hasActiveBomb(r0, targetCol) &&
                            TileDirMask.allowsExit(tileMoveMask(r0, curCol), dirIdx) &&
                            TileDirMask.allowsEnter(tileMoveMask(r0, targetCol), dirIdx)
                        val r1Open = r1 in 0 until height &&
                            (isWalkable(r1, targetCol) || (canPassBox && isDestructible(r1, targetCol))) &&
                            !hasActiveBomb(r1, targetCol) &&
                            TileDirMask.allowsExit(tileMoveMask(r1, curCol), dirIdx) &&
                            TileDirMask.allowsEnter(tileMoveMask(r1, targetCol), dirIdx)
                        val targetY = when {
                            r0Open && !r1Open -> if (topY + 30 < r1 * cell + 14) r0 * cell + (cell - 1) else -1
                            r1Open && !r0Open -> if (topY + 30 >= r0 * cell + 26) r1 * cell + (cell - 1) else -1
                            // 对齐 CA.exe CGOBomber_TryCornerSlideHorizontal (0x467599)：
                            // 两行入口均通畅但被方向砖水平侧壁卡住跨格时，同样按原版阈值向对应行滑齐
                            r0Open && r1Open -> when {
                                topY + 30 < r1 * cell + 14 -> r0 * cell + (cell - 1)
                                topY + 30 >= r0 * cell + 26 -> r1 * cell + (cell - 1)
                                else -> -1
                            }
                            else -> -1
                        }
                        if (targetY >= 0) {
                            val delta = (targetY - curY).coerceIn(-stepPx, stepPx)
                            val ny = (curY + delta).coerceIn(SimConfig.MIN_POS_Y, maxPosY)
                            if (ny != curY &&
                                canOccupy(
                                    curX, curY, curX, ny, width, height, canPassBox,
                                    isWalkable, isDestructible, hasActiveBomb, tileMoveMask,
                                )
                            ) {
                                cursor.posY = ny
                                return if (ny < curY) BotMoveDirection.UP else BotMoveDirection.DOWN
                            }
                        }
                    }
                }
            }
        } else if (dir.dy != 0) {
            val topY = curY - (cell - 1)
            if (topY % cell == 0) {
                val rem = curX % cell
                if (rem != 0) {
                    val c0 = curX / cell
                    val c1 = (curX + cell - 1) / cell
                    val curRow = topY / cell
                    val targetRow = curRow + dir.dy
                    if (targetRow in 0 until height) {
                        val dirIdx = dir.dirIndex
                        val c0Open = c0 in 0 until width &&
                            (isWalkable(targetRow, c0) || (canPassBox && isDestructible(targetRow, c0))) &&
                            !hasActiveBomb(targetRow, c0) &&
                            TileDirMask.allowsExit(tileMoveMask(curRow, c0), dirIdx) &&
                            TileDirMask.allowsEnter(tileMoveMask(targetRow, c0), dirIdx)
                        val c1Open = c1 in 0 until width &&
                            (isWalkable(targetRow, c1) || (canPassBox && isDestructible(targetRow, c1))) &&
                            !hasActiveBomb(targetRow, c1) &&
                            TileDirMask.allowsExit(tileMoveMask(curRow, c1), dirIdx) &&
                            TileDirMask.allowsEnter(tileMoveMask(targetRow, c1), dirIdx)
                        val targetX = when {
                            c0Open && !c1Open -> if (curX + 20 < c1 * cell + 14) c0 * cell else -1
                            c1Open && !c0Open -> if (curX + 20 >= c0 * cell + 26) c1 * cell else -1
                            // 对齐 CA.exe CGOBomber_TryCornerSlideVertical (0x467741)：
                            // 两列入口均通畅但被方向砖（如帐篷）垂直侧壁卡住跨列时，按原版阈值向对应列滑齐
                            c0Open && c1Open -> when {
                                curX + 20 < c1 * cell + 14 -> c0 * cell
                                curX + 20 >= c0 * cell + 26 -> c1 * cell
                                else -> -1
                            }
                            else -> -1
                        }
                        if (targetX >= 0) {
                            val delta = (targetX - curX).coerceIn(-stepPx, stepPx)
                            val nx = (curX + delta).coerceIn(SimConfig.MIN_POS_X, maxPosX)
                            if (nx != curX &&
                                canOccupy(
                                    curX, curY, nx, curY, width, height, canPassBox,
                                    isWalkable, isDestructible, hasActiveBomb, tileMoveMask,
                                )
                            ) {
                                cursor.posX = nx
                                return if (nx < curX) BotMoveDirection.LEFT else BotMoveDirection.RIGHT
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    @PublishedApi
    internal inline fun tryAlignTowardMovableBox(
        cursor: SimKinematicCursor,
        dir: BotMoveDirection,
        stepPx: Int,
        width: Int,
        height: Int,
        maxPosX: Int,
        maxPosY: Int,
        isWalkable: (row: Int, col: Int) -> Boolean,
        isDestructible: (row: Int, col: Int) -> Boolean,
        hasActiveBomb: (row: Int, col: Int) -> Boolean,
        canAlignMovableBox: (boxRow: Int, boxCol: Int, dir: BotMoveDirection) -> Boolean,
    ): BotMoveDirection? {
        val cell = SimConfig.CELL_PX
        val curX = cursor.posX
        val curY = cursor.posY
        val curRow = SimConfig.pixelToGridRow(curY, height)
        val curCol = SimConfig.pixelToGridCol(curX, width)
        val boxRow = curRow + dir.dy
        val boxCol = curCol + dir.dx
        if (boxRow !in 0 until height || boxCol !in 0 until width) return null
        if (!canAlignMovableBox(boxRow, boxCol, dir)) return null

        if (dir.dx != 0) {
            val targetY = boxRow * cell + (cell - 1)
            if (curY != targetY) {
                val delta = (targetY - curY).coerceIn(-stepPx, stepPx)
                val ny = (curY + delta).coerceIn(SimConfig.MIN_POS_Y, maxPosY)
                if (ny != curY &&
                    canOccupy(curX, curY, curX, ny, width, height, canPassBox = false, isWalkable, isDestructible, hasActiveBomb)
                ) {
                    cursor.posY = ny
                    return if (ny < curY) BotMoveDirection.UP else BotMoveDirection.DOWN
                }
            }
        } else if (dir.dy != 0) {
            val targetX = boxCol * cell
            if (curX != targetX) {
                val delta = (targetX - curX).coerceIn(-stepPx, stepPx)
                val nx = (curX + delta).coerceIn(SimConfig.MIN_POS_X, maxPosX)
                if (nx != curX &&
                    canOccupy(curX, curY, nx, curY, width, height, canPassBox = false, isWalkable, isDestructible, hasActiveBomb)
                ) {
                    cursor.posX = nx
                    return if (nx < curX) BotMoveDirection.LEFT else BotMoveDirection.RIGHT
                }
            }
        }
        return null
    }
}
