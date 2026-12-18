package bnbemu.server.bot.planner

import bnbemu.data.ActiveItemKind
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.model.BotHazardModel
import bnbemu.server.bot.nav.BotSippNavigator
import kotlin.math.abs
import kotlin.math.max

/**
 * 基于 1ms [BotHazardModel] 与 [BotSippNavigator] 的零堆分配主动道具战术规划器。
 *
 * 相比旧版的升级：
 * - **护盾（Shield）**：直接读取真实像素位姿 `firstHitboxUnsafeMs(selfPosX, selfPosY)` 而非粗糙单格 `dangerAt(r, c)`，
 *   即便站在假安全格因退路封死而脚底即将受击，也能精准开盾抗伤；
 * - **飞镖（Dart）**：同时校验自身与全部队友的 `32×15` 像素脚底框不因飞镖提前引爆而误伤；
 * - **弹簧鞋（Spring）**：绝境跳逃按精确毫秒滞空落地窗口校验，战略跨网直接复用经 `32×15` 桥接验证的 `BotSippNavigator` 安全站位表。
 */
internal class TacticalActiveItemPlanner {

    private var bufCells = 0
    private var baseReachable = BooleanArray(0)
    private var enemySideVisited = BooleanArray(0)
    private var enemyOpenVisited = BooleanArray(0)
    private var bfsQueue = IntArray(0)

    var outImmediateSpring: Boolean = false
        private set
    var outDir: Int = -1
        private set
    var outFirstWaypointCell: Int = -1
        private set
    var outStandCell: Int = -1
        private set
    var outScore: Int = Int.MIN_VALUE
        private set
    var outDartBombId: Int = -1
        private set
    var outDartDelayMs: Int = 0
        private set

    fun reset() {
        clearOutput()
    }

    private fun clearOutput() {
        outImmediateSpring = false
        outDir = -1
        outFirstWaypointCell = -1
        outStandCell = -1
        outScore = Int.MIN_VALUE
        outDartBombId = -1
        outDartDelayMs = 0
    }

    private fun ensureBuffers(cellCount: Int) {
        if (bufCells >= cellCount) return
        bufCells = cellCount
        baseReachable = BooleanArray(cellCount)
        enemySideVisited = BooleanArray(cellCount)
        enemyOpenVisited = BooleanArray(cellCount)
        bfsQueue = IntArray(cellCount)
    }

    fun shouldUseNeedle(obs: BattleObservationView): Boolean {
        if (!obs.selfCanUseNeedleNow) return false
        val selfSlot = obs.selfSlotId
        val selfTeam = obs.selfTeamId
        val sr = obs.selfGridRow
        val sc = obs.selfGridCol
        val remTrappedMs = obs.selfTrappedRemainingMs

        var minEnemyManh = Int.MAX_VALUE
        var minAllyManh = Int.MAX_VALUE
        for (s in 0 until MAX_SESSION_SLOTS) {
            if (s == selfSlot || !obs.slotHasSeat(s) || !obs.slotIsAlive(s) || obs.slotIsTrapped(s)) continue
            val manh = abs(obs.slotGridRow(s) - sr) + abs(obs.slotGridCol(s) - sc)
            if (obs.slotTeamId(s) == selfTeam) {
                if (manh < minAllyManh) minAllyManh = manh
            } else {
                if (manh < minEnemyManh) minEnemyManh = manh
            }
        }

        if (minEnemyManh <= 2 || (remTrappedMs in 1L..NEEDLE_PANIC_MS)) {
            return true
        }
        if (obs.selfIsPoseOnFlame) {
            return false
        }
        if (minAllyManh <= 1 && minEnemyManh > 3 && (remTrappedMs == 0L || remTrappedMs > NEEDLE_ALLY_WAIT_MS)) {
            return false
        }
        return true
    }

    fun shouldActivateShield(
        obs: BattleObservationView,
        hazard: BotHazardModel,
        selfDangerNow: Boolean,
        baseFound: Boolean,
        chosenDir: Int,
        selfPosX: Int,
        selfPosY: Int,
        speedLevel: Int,
    ): Boolean {
        if (!obs.selfCanUseShieldNow || !selfDangerNow) return false
        if (obs.selfInvulnRemainingMs >= SHIELD_EXISTING_INVULN_SKIP_MS) return false

        val firstHitMs = hazard.firstHitboxUnsafeMs(selfPosX, selfPosY, 0, BotHazardModel.MAX_HORIZON_MS)
        if (firstHitMs == BotHazardModel.INF_TIME) return false

        if (!baseFound && firstHitMs <= SHIELD_NO_ESCAPE_TRIGGER_MS) {
            return true
        }
        if (firstHitMs <= SHIELD_IMMINENT_TRIGGER_MS) {
            if (chosenDir !in 0..3) return true
            val rows = hazard.rows
            val cols = hazard.cols
            val r = obs.selfGridRow
            val c = obs.selfGridCol
            val nr = r + BotHazardModel.DIR_DR[chosenDir]
            val nc = c + BotHazardModel.DIR_DC[chosenDir]
            if (nr !in 0 until rows || nc !in 0 until cols) return true
            val exitPx = BotHazardModel.RAIL_EXIT_HURTBOX_PX[chosenDir]
            val clearMs = BotHazardModel.pxToDurationMs(exitPx + 8, speedLevel)
            val nextHitMs = hazard.firstCellUnsafeMs(nr * cols + nc, 0, BotHazardModel.MAX_HORIZON_MS)
            if (clearMs >= firstHitMs || nextHitMs <= SHIELD_IMMINENT_TRIGGER_MS) {
                return true
            }
        }
        return false
    }

    fun planEmergencySpringDir(
        obs: BattleObservationView,
        hazard: BotHazardModel,
        selfCell: Int,
        speedLevel: Int,
        invulnEndMs: Int,
    ): Int {
        if (obs.selfActiveItemKind != ActiveItemKind.SPRING || obs.selfActiveItemCount <= 0) return -1
        if (obs.selfIsRiding || obs.selfIsTrapped || obs.selfIsSpringJumping || obs.selfRideAnimLockRemainingMs > 0L) {
            return -1
        }
        val rows = hazard.rows
        val cols = hazard.cols
        val selfR = selfCell / cols
        val selfC = selfCell % cols
        val stepMs = BotHazardModel.stepTimeMs(speedLevel)

        var bestDir = -1
        var bestScore = Int.MIN_VALUE
        for (d in 0 until 4) {
            val dirEnum = BotHazardModel.DIR_ENUMS[d]
            val jc = obs.selfCanSpringJump(dirEnum)
            if (jc <= 0) continue
            val dstR = selfR + BotHazardModel.DIR_DR[d] * (jc + 1)
            val dstC = selfC + BotHazardModel.DIR_DC[d] * (jc + 1)
            if (dstR !in 0 until rows || dstC !in 0 until cols) continue
            val landCell = dstR * cols + dstC

            val jumpMs = estimateJumpDurationMs(obs.selfPosX, obs.selfPosY, dstR, dstC, d)
            val checkFrom = max(jumpMs, invulnEndMs)
            // 落地瞬间及随后至少 120ms 不能直接落在火里
            if (!hazard.isCellSafeMsRange(landCell, checkFrom, max(checkFrom, jumpMs + 120))) continue

            val endHorizon = max(hazard.latestEventMs, jumpMs + 200)
            val safeForever = hazard.isCellSafeMsRange(landCell, checkFrom, endHorizon)
            val escapeDirs = hazard.countEscapeDirsAtMs(landCell, jumpMs, stepMs, canPassBox = false, avoidObstacles = false)
            if (!safeForever && escapeDirs == 0) continue

            val score = (if (safeForever) 10_000 else 5_000) + escapeDirs * 180 - jc * 200
            if (score > bestScore) {
                bestScore = score
                bestDir = d
            }
        }
        return bestDir
    }

    fun planStrategicSpringCrossing(
        obs: BattleObservationView,
        hazard: BotHazardModel,
        navigator: BotSippNavigator,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        selfRemSubPx: Long,
        speedLevel: Int,
        stepMs: Int,
        invulnEndMs: Int,
        blockMask: Int,
        enemyCells: IntArray,
        enemyTrapped: BooleanArray,
        enemyCount: Int,
        allyCells: IntArray,
        allyTrapped: BooleanArray,
        allyCount: Int,
        avoidCells: BooleanArray? = null,
    ): Boolean {
        clearOutput()
        if (obs.selfActiveItemKind != ActiveItemKind.SPRING || obs.selfActiveItemCount <= 0) return false
        if (obs.selfIsRiding || obs.selfIsTrapped || obs.selfIsSpringJumping || obs.selfRideAnimLockRemainingMs > 0L) {
            return false
        }
        val rows = hazard.rows
        val cols = hazard.cols
        val cellCount = hazard.cellCount
        if (selfCell !in 0 until cellCount) return false
        ensureBuffers(cellCount)

        enemySideVisited.fill(false, 0, cellCount)
        enemyOpenVisited.fill(false, 0, cellCount)
        var head = 0
        var tail = 0
        for (e in 0 until enemyCount) {
            val ec = enemyCells[e]
            if (ec in 0 until cellCount && !enemySideVisited[ec]) {
                enemySideVisited[ec] = true
                bfsQueue[tail++] = ec
            }
        }
        while (head < tail) {
            val cur = bfsQueue[head++]
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (enemySideVisited[nCell]) continue
                if (BotHazardModel.blocksMove(hazard.terrain[nCell])) continue
                enemySideVisited[nCell] = true
                bfsQueue[tail++] = nCell
            }
        }

        head = 0
        tail = 0
        for (e in 0 until enemyCount) {
            val ec = enemyCells[e]
            if (ec in 0 until cellCount && !enemyOpenVisited[ec]) {
                enemyOpenVisited[ec] = true
                bfsQueue[tail++] = ec
            }
        }
        while (head < tail) {
            val cur = bfsQueue[head++]
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (enemyOpenVisited[nCell]) continue
                if (hazard.terrain[nCell] != BotHazardModel.TERRAIN_EMPTY) continue
                enemyOpenVisited[nCell] = true
                bfsQueue[tail++] = nCell
            }
        }

        // 当前物理空地连通域（用于判断受困目标是否不可达）
        baseReachable.fill(false, 0, cellCount)
        baseReachable[selfCell] = true
        head = 0
        tail = 0
        bfsQueue[tail++] = selfCell
        while (head < tail) {
            val cur = bfsQueue[head++]
            val r = cur / cols
            val c = cur % cols
            for (d in 0 until 4) {
                val nr = r + BotHazardModel.DIR_DR[d]
                val nc = c + BotHazardModel.DIR_DC[d]
                if (nr !in 0 until rows || nc !in 0 until cols) continue
                val nCell = nr * cols + nc
                if (baseReachable[nCell]) continue
                if (!hazard.isPassableAt(nCell, 0, canPassBox = false, avoidObstacles = false)) continue
                baseReachable[nCell] = true
                bfsQueue[tail++] = nCell
            }
        }

        val separatedByBarrier = enemyCount > 0 && !enemySideVisited[selfCell]
        val openPathBlocked = enemyCount > 0 && !enemyOpenVisited[selfCell]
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

        if (!separatedByBarrier && !openPathBlocked && !hasUnreachableTrappedAlly && !hasUnreachableTrappedEnemy) {
            return false
        }

        // 用 BotSippNavigator 计算经 32×15 运动学桥接验证的全程安全起跳站位
        val standCnt = navigator.computeSafeStandReachability(
            hazard = hazard,
            startCell = selfCell,
            startPosX = selfPosX,
            startPosY = selfPosY,
            startRemSubPx = selfRemSubPx,
            speedLevel = speedLevel,
            maxDist = cellCount,
            canPassBox = false,
            avoidObstacles = false,
            invulnEndMs = invulnEndMs,
            startBlockedMask = blockMask,
            avoidOverwrite = avoidCells,
        )
        if (standCnt == 0) return false

        val charges = obs.selfActiveItemCount
        var bestScore = Int.MIN_VALUE
        var bestStandCell = -1
        var bestJumpDir = -1

        for (qIdx in 0 until standCnt) {
            val standCell = navigator.standQueue[qIdx]
            val dist = navigator.standDist[standCell]
            if (dist < 0 || hazard.isCellUnsafeEver(standCell)) continue
            val standR = standCell / cols
            val standC = standCell % cols

            for (d in 0 until 4) {
                val dirEnum = BotHazardModel.DIR_ENUMS[d]
                val jc = obs.computeSpringJumpCount(standR, standC, dirEnum, charges)
                if (jc <= 0) continue

                val dr = BotHazardModel.DIR_DR[d]
                val dc = BotHazardModel.DIR_DC[d]
                val landR = standR + dr * (jc + 1)
                val landC = standC + dc * (jc + 1)
                if (landR !in 0 until rows || landC !in 0 until cols) continue
                val landCell = landR * cols + landC

                if (hazard.isCellUnsafeEver(landCell) || hazard.cellFlameRemMs[landCell] > 0) continue
                val landEscapes = hazard.countEscapeDirsAtMs(landCell, 0, stepMs, canPassBox = false, avoidObstacles = false)

                var crossedBarbedWire = false
                for (step in 1..jc) {
                    val midCell = (standR + dr * step) * cols + (standC + dc * step)
                    if (hazard.terrain[midCell] == BotHazardModel.TERRAIN_BARBED_WIRE) {
                        crossedBarbedWire = true
                        break
                    }
                }

                var rescuesTrappedAlly = false
                for (a in 0 until allyCount) {
                    if (allyTrapped[a] && !baseReachable[allyCells[a]]) {
                        val ar = allyCells[a] / cols
                        val ac = allyCells[a] % cols
                        if (abs(ar - landR) + abs(ac - landC) <= 2) {
                            rescuesTrappedAlly = true
                            break
                        }
                    }
                }
                var reachesTrappedEnemy = false
                for (e in 0 until enemyCount) {
                    if (enemyTrapped[e] && !baseReachable[enemyCells[e]]) {
                        val er = enemyCells[e] / cols
                        val ec = enemyCells[e] % cols
                        if (abs(er - landR) + abs(ec - landC) <= 2) {
                            reachesTrappedEnemy = true
                            break
                        }
                    }
                }

                val entersEnemySide = separatedByBarrier && enemySideVisited[landCell]
                val entersEnemyOpen = !separatedByBarrier && openPathBlocked && enemyOpenVisited[landCell]
                val entersNewComponent = !baseReachable[landCell]
                // 当两队被铁丝网/墙体彻底隔离时，弹簧鞋必须留作跨入敌方物理半场（或救不可达队友/补刀），禁止在己方半场内乱跳消耗！
                val validWireBreak = !separatedByBarrier && crossedBarbedWire && entersNewComponent

                if (!entersEnemySide && !entersEnemyOpen && !rescuesTrappedAlly && !reachesTrappedEnemy &&
                    !validWireBreak
                ) {
                    continue
                }
                if (landEscapes == 0 && !rescuesTrappedAlly && !reachesTrappedEnemy && !entersEnemySide) {
                    continue
                }

                var minEnemyManh = 30
                for (e in 0 until enemyCount) {
                    val er = enemyCells[e] / cols
                    val ec = enemyCells[e] % cols
                    val m = abs(er - landR) + abs(ec - landC)
                    if (m < minEnemyManh) minEnemyManh = m
                }

                var score = 0
                if (entersEnemySide) score += 6_000
                if (entersEnemyOpen) score += 2_200
                if (rescuesTrappedAlly) score += 5_500
                if (reachesTrappedEnemy) score += 4_200
                if (crossedBarbedWire && entersNewComponent) score += 3_600
                score += landEscapes * 120
                score -= dist * 130
                score -= jc * 180
                score -= minEnemyManh * 35

                if (score > bestScore) {
                    bestScore = score
                    bestStandCell = standCell
                    bestJumpDir = d
                }
            }
        }

        if (bestStandCell < 0 || bestJumpDir !in 0..3) return false

        outStandCell = bestStandCell
        outScore = bestScore
        if (bestStandCell == selfCell) {
            val navDir = navigator.standFirstDir[selfCell]
            // 若自身虽在起跳格但正处于危险假安全带需先归心，先走归心步再起跳；否则当帧直接起跳
            if (navDir in 0..3 && hazard.isHitboxUnsafeEver(selfPosX, selfPosY, invulnEndMs)) {
                outImmediateSpring = false
                outDir = navDir
                outFirstWaypointCell = selfCell
            } else {
                outImmediateSpring = true
                outDir = bestJumpDir
                outFirstWaypointCell = selfCell
            }
            return true
        }
        val firstDir = navigator.standFirstDir[bestStandCell]
        if (firstDir !in 0..3) return false
        outImmediateSpring = false
        outDir = firstDir
        outFirstWaypointCell = navigator.standFirstWaypoint[bestStandCell]
        return true
    }

    fun planDartShotDir(
        obs: BattleObservationView,
        hazard: BotHazardModel,
        simHazard: BotHazardModel,
        selfCell: Int,
        selfPosX: Int,
        selfPosY: Int,
        stepMs: Int,
        invulnEndMs: Int,
        enemyCells: IntArray,
        enemyPosX: IntArray,
        enemyPosY: IntArray,
        enemyTrapped: BooleanArray,
        enemyCount: Int,
        allyCells: IntArray,
        allyPosX: IntArray,
        allyPosY: IntArray,
        allyTrapped: BooleanArray,
        allyCount: Int,
    ): Int {
        outDartBombId = -1
        outDartDelayMs = 0
        if (!obs.selfCanUseDartNow || obs.bombCount <= 0 || enemyCount <= 0) return -1
        val rows = hazard.rows
        val cols = hazard.cols
        val selfR = selfCell / cols
        val selfC = selfCell % cols
        val flameMs = obs.flameWindowMs.toInt().coerceIn(100, 1_500)

        var bestDir = -1
        var bestScore = Int.MIN_VALUE

        for (d in 0 until 4) {
            val dr = BotHazardModel.DIR_DR[d]
            val dc = BotHazardModel.DIR_DC[d]
            var r = selfR
            var c = selfC
            var steps = 0
            var hitBombIdx = -1

            while (true) {
                r += dr
                c += dc
                steps++
                if (r !in 0 until rows || c !in 0 until cols) break
                val cell = r * cols + c
                val bIdx = hazard.bombAtCell[cell]
                if (bIdx >= 0) {
                    hitBombIdx = bIdx
                    break
                }
                val t = hazard.terrain[cell]
                if (t == BotHazardModel.TERRAIN_WALL || t == BotHazardModel.TERRAIN_BOX) break
            }
            if (hitBombIdx < 0) continue

            val targetCell = hazard.bombCell[hitBombIdx]
            val targetRow = targetCell / cols
            val targetCol = targetCell % cols
            var targetBombId = -1
            var origRemMs = Int.MAX_VALUE
            for (bi in 0 until obs.bombCount) {
                if (obs.bombRowAt(bi) == targetRow && obs.bombColAt(bi) == targetCol) {
                    targetBombId = obs.bombIdAt(bi)
                    origRemMs = obs.bombRemainingMsAt(bi).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val effectiveHazardRem = hazard.bombExplodeMs[hitBombIdx]
                    if (effectiveHazardRem < origRemMs) origRemMs = effectiveHazardRem
                    break
                }
            }
            if (targetBombId < 0) continue

            val rangePx = steps * 40
            val delayMs = (1200 * rangePx / 1000).coerceAtLeast(0)
            if (origRemMs <= delayMs + DART_MIN_ADVANCE_MS) continue

            if (!simHazard.build(obs, detonateBombId = targetBombId, detonateAtMs = delayMs)) continue

            // 1) 自身安全护栏（精确到 32×15 脚底框 + 当前格）
            val checkEndMs = delayMs + flameMs
            if (invulnEndMs <= checkEndMs) {
                val cStart = max(0, invulnEndMs)
                if (simHazard.isCellUnsafeMsRange(selfCell, cStart, checkEndMs) ||
                    simHazard.isHitboxUnsafeMsRange(selfPosX, selfPosY, cStart, checkEndMs)
                ) {
                    continue
                }
            }

            // 2) 队友安全护栏（含队友 32×15 脚底框）
            var hurtsAlly = false
            for (a in 0 until allyCount) {
                val aCell = allyCells[a]
                val ax = allyPosX[a]
                val ay = allyPosY[a]
                val simHitsAlly = simHazard.isCellUnsafeMsRange(aCell, delayMs, checkEndMs) ||
                    ((ax > 0 || ay > 0) && simHazard.isHitboxUnsafeMsRange(ax, ay, delayMs, checkEndMs))
                if (simHitsAlly) {
                    val baseAlreadyHit = hazard.isCellUnsafeMsRange(aCell, delayMs, checkEndMs) ||
                        ((ax > 0 || ay > 0) && hazard.isHitboxUnsafeMsRange(ax, ay, delayMs, checkEndMs))
                    if (allyTrapped[a] || !baseAlreadyHit) {
                        hurtsAlly = true
                        break
                    }
                }
            }
            if (hurtsAlly) continue

            // 3) 评估对未受困敌人的瞬爆命中（含敌人脚底探入水柱；排除敌人原本在基础危险场内已受威胁的伪命中）
            var hitEnemies = 0
            var bonus = 0
            for (e in 0 until enemyCount) {
                if (enemyTrapped[e]) continue
                val eCell = enemyCells[e]
                val ex = enemyPosX[e]
                val ey = enemyPosY[e]
                val hitsEnemy = simHazard.isCellUnsafeMsRange(eCell, delayMs, delayMs + 150) ||
                    ((ex > 0 || ey > 0) && simHazard.isHitboxUnsafeMsRange(ex, ey, delayMs, delayMs + 150))
                if (hitsEnemy) {
                    val baseAlreadyHit = hazard.isCellUnsafeMsRange(eCell, delayMs, delayMs + 150) ||
                        ((ex > 0 || ey > 0) && hazard.isHitboxUnsafeMsRange(ex, ey, delayMs, delayMs + 150))
                    if (baseAlreadyHit) continue
                    hitEnemies++
                    val eEscapes = simHazard.countEscapeDirsAtMs(eCell, delayMs, stepMs, false, false)
                    if (eEscapes <= 2) bonus += 500
                    if (delayMs <= 350) bonus += 400
                }
            }
            if (hitEnemies == 0) continue

            val score = hitEnemies * 2_000 + bonus - delayMs
            if (score > bestScore) {
                bestScore = score
                bestDir = d
                outDartBombId = targetBombId
                outDartDelayMs = delayMs
            }
        }
        return bestDir
    }

    private fun estimateJumpDurationMs(fromX: Int, fromY: Int, dstRow: Int, dstCol: Int, dirIdx: Int): Int {
        val dstX = dstCol * 40
        val dstY = dstRow * 40 + 39
        val distPx = max(abs(dstX - fromX), abs(dstY - fromY))
        val baseTicks = ((distPx + 6) / 7).coerceAtLeast(1)
        val totalTicks = if (dirIdx == 1) baseTicks + 2 else baseTicks
        return totalTicks * 30
    }

    companion object {
        private const val NEEDLE_PANIC_MS = 1_500L
        private const val NEEDLE_ALLY_WAIT_MS = 2_500L
        private const val SHIELD_NO_ESCAPE_TRIGGER_MS = 700
        private const val SHIELD_IMMINENT_TRIGGER_MS = 350
        private const val SHIELD_EXISTING_INVULN_SKIP_MS = 450L
        private const val DART_MIN_ADVANCE_MS = 300
    }
}
