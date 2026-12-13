package bnbemu.server.sim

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

    fun set(posX: Int, posY: Int, moveRemainderSubPx: Long = 0L) {
        this.posX = posX
        this.posY = posY
        this.moveRemainderSubPx = moveRemainderSubPx
        this.actualDir = BotMoveDirection.NONE
        this.moved = false
    }

    fun copyFrom(other: SimKinematicCursor) {
        this.posX = other.posX
        this.posY = other.posY
        this.moveRemainderSubPx = other.moveRemainderSubPx
        this.actualDir = other.actualDir
        this.moved = other.moved
    }
}

/**
 * [BattleSimulation] 与新版 Bot 共用的权威像素运动学纯函数内核（零分配、零锁、`inline` 零闭包开销）。
 *
 * 严格对齐 `CA.exe CGameStage_Update`（30ms/tick）+ `sub_464545`：
 * - 亚像素余数累积：`(moveRemainderSubPx + speedLevel * dtMs) / 30`；
 * - `40×40` 包围盒碰撞与 `alreadyInCell`（未脱离水泡/可毁块前允许继续移动）；
 * - 贴墙缩短步长与单侧通畅时的垂直轴拐角辅助滑移（`tryAlignOrNudge`）；
 * - 顶住可移动箱子前的垂直轴自动滑齐（`tryAlignTowardMovableBox`）。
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
    ) {
        cursor.actualDir = dir
        cursor.moved = false

        if (dir == BotMoveDirection.NONE) {
            cursor.moveRemainderSubPx = 0L
            return
        }

        val clampedDt = dtMs.coerceIn(1L, 200L)
        val pxPerClientTick = effectiveSpeedLevel.coerceIn(1, 12).toLong()
        val totalSubPx = cursor.moveRemainderSubPx + pxPerClientTick * clampedDt
        cursor.moveRemainderSubPx = totalSubPx % SimConfig.CLIENT_TICK_MS
        val stepPx = (totalSubPx / SimConfig.CLIENT_TICK_MS).toInt()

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
                canOccupy(curX, curY, candX, candY, width, height, canPassBox, isWalkable, isDestructible, hasActiveBomb)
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
                ) ?: if (!canPassBox) {
                    tryAlignTowardMovableBox(
                        cursor = cursor,
                        dir = dir,
                        stepPx = chunk,
                        width = width,
                        height = height,
                        maxPosX = maxPosX,
                        maxPosY = maxPosY,
                        isWalkable = isWalkable,
                        isDestructible = isDestructible,
                        hasActiveBomb = hasActiveBomb,
                        canAlignMovableBox = canAlignMovableBox,
                    )
                } else {
                    null
                }
                if (nudgedDir != null) {
                    cursor.actualDir = nudgedDir
                    cursor.moved = true
                } else {
                    break
                }
            }
        }

        if (!cursor.moved) {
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
    ): Boolean {
        val cell = SimConfig.CELL_PX
        val maxRight = width * cell - 1
        val maxBottom = height * cell - 1
        val nextTop = nextY - (cell - 1)
        val nextRight = nextX + cell - 1
        if (nextX < 0 || nextTop < 0 || nextRight > maxRight || nextY > maxBottom) {
            return false
        }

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
                if (!alreadyInCell && hasActiveBomb(r, c)) return false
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
    ): BotMoveDirection? {
        val curX = cursor.posX
        val curY = cursor.posY
        val cell = SimConfig.CELL_PX

        // 1) 缩短步长紧贴墙边/水泡边
        for (d in stepPx - 1 downTo 1) {
            val nx = (curX + dir.dx * d).coerceIn(SimConfig.MIN_POS_X, maxPosX)
            val ny = (curY + dir.dy * d).coerceIn(SimConfig.MIN_POS_Y, maxPosY)
            if ((nx != curX || ny != curY) &&
                canOccupy(curX, curY, nx, ny, width, height, canPassBox, isWalkable, isDestructible, hasActiveBomb)
            ) {
                cursor.posX = nx
                cursor.posY = ny
                return dir
            }
        }

        // 2) 拐角辅助：跨两格时，若其中一格前方通畅则向该格中心滑齐
        if (dir.dx != 0) {
            val topY = curY - (cell - 1)
            val rem = topY % cell
            if (rem != 0) {
                val r0 = topY / cell
                val r1 = curY / cell
                val targetCol = (curX / cell) + dir.dx
                if (targetCol in 0 until width) {
                    val r0Open = r0 in 0 until height &&
                        (isWalkable(r0, targetCol) || (canPassBox && isDestructible(r0, targetCol))) &&
                        !hasActiveBomb(r0, targetCol)
                    val r1Open = r1 in 0 until height &&
                        (isWalkable(r1, targetCol) || (canPassBox && isDestructible(r1, targetCol))) &&
                        !hasActiveBomb(r1, targetCol)
                    val targetY = when {
                        r0Open && !r1Open -> r0 * cell + (cell - 1)
                        r1Open && !r0Open -> r1 * cell + (cell - 1)
                        else -> -1
                    }
                    if (targetY >= 0) {
                        val delta = (targetY - curY).coerceIn(-stepPx, stepPx)
                        val ny = (curY + delta).coerceIn(SimConfig.MIN_POS_Y, maxPosY)
                        if (ny != curY &&
                            canOccupy(curX, curY, curX, ny, width, height, canPassBox, isWalkable, isDestructible, hasActiveBomb)
                        ) {
                            cursor.posY = ny
                            return if (ny < curY) BotMoveDirection.UP else BotMoveDirection.DOWN
                        }
                    }
                }
            }
        } else if (dir.dy != 0) {
            val rem = curX % cell
            if (rem != 0) {
                val c0 = curX / cell
                val c1 = (curX + cell - 1) / cell
                val targetRow = ((curY - (cell - 1)) / cell) + dir.dy
                if (targetRow in 0 until height) {
                    val c0Open = c0 in 0 until width &&
                        (isWalkable(targetRow, c0) || (canPassBox && isDestructible(targetRow, c0))) &&
                        !hasActiveBomb(targetRow, c0)
                    val c1Open = c1 in 0 until width &&
                        (isWalkable(targetRow, c1) || (canPassBox && isDestructible(targetRow, c1))) &&
                        !hasActiveBomb(targetRow, c1)
                    val targetX = when {
                        c0Open && !c1Open -> c0 * cell
                        c1Open && !c0Open -> c1 * cell
                        else -> -1
                    }
                    if (targetX >= 0) {
                        val delta = (targetX - curX).coerceIn(-stepPx, stepPx)
                        val nx = (curX + delta).coerceIn(SimConfig.MIN_POS_X, maxPosX)
                        if (nx != curX &&
                            canOccupy(curX, curY, nx, curY, width, height, canPassBox, isWalkable, isDestructible, hasActiveBomb)
                        ) {
                            cursor.posX = nx
                            return if (nx < curX) BotMoveDirection.LEFT else BotMoveDirection.RIGHT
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
