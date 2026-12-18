package bnbemu.server.bot.model

import bnbemu.data.TileKind
import bnbemu.server.bot.BattleObservationView
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimKinematicCursor
import bnbemu.server.sim.SimKinematics
import kotlin.math.abs
import kotlin.math.min

/**
 * 零堆分配、线程隔离的 1ms 连续时间危险与安全时间窗模型（新版战术 Bot 核心时空底座）。
 *
 * 相比旧版 100ms×82 桶 `BotSpaceTimeGrid` 的核心升级：
 * 1. **两阶段同波次引爆一致性**：同一毫秒连锁爆发的多颗水泡不会在同波次内重复削减同一多耐久箱血量，严格对齐 [bnbemu.server.sim.SimBoard] `WAVE_BLOCKED`；
 * 2. **紧凑连续安全时间窗表（SafeIntervals）**：每格直接构建精确到 1ms 的不相交半开安全区间 `[safeStartMs, safeEndMs)`（通常每格仅 1~2 段），
 *    单格任意时间段 `[t0Ms, t1Ms]` 安全判定与最早起火时刻查询均为 O(1) 且零分桶量化误差；
 * 3. **临界时刻定理（Critical-Timestamp `32×15` 受火查询）**：对亚格位姿覆盖的 `1..4` 格按 64-bit `cellBombMask` 并集只检测阶跃起爆点
 *    （`t = t0Ms` 与 `bombExplodeMs[b] in (t0Ms, t1Ms]`），彻底消除跨桶误叠加与 100ms 步长漏判；
 * 4. **同源运动学桥接**：内置 `stepKinematics` 直接复用 [SimKinematics]，自动考虑未来时刻已爆水泡消失与已毁箱子通行。
 */
internal class BotHazardModel {

    var rows: Int = 0
        private set
    var cols: Int = 0
        private set
    var cellCount: Int = 0
        private set

    /** 本轮模拟中活跃水泡总数（含反事实注入泡）。 */
    var bombCount: Int = 0
        private set

    /** 全场最晚火焰结束时刻（相对当前帧 ms）。 */
    var latestEventMs: Int = 0
        private set

    /** 当前棋盘存活可移动箱子总数。 */
    var movableBoxCount: Int = 0
        private set

    var terrain = ByteArray(0)
        private set
    var isMovableBox = BooleanArray(0)
        private set
    var hasObstacle = BooleanArray(0)
        private set
    var isPinTile = BooleanArray(0)
        private set
    var cellFlameRemMs = IntArray(0)
        private set
    var boxDestroyMs = IntArray(0)
        private set
    /**
     * 箱子/正在碎裂箱子解除碰撞阻挡、角色可正式踏入的最早时刻（相对当前帧 ms，[INF_TIME] 表示不会解锁）：
     * - 正在播放 `Broken` 动画的格：等于 `obs.boxBreakRemainingMsAt(r, c)`；
     * - 未来在 `waveTime` 被炸毁的格：等于 `waveTime + boxBreakDurationMs`（时长为 0 时回退 `waveTime + 1`）；
     * - 火焰传播仍看 [boxDestroyMs]（爆炸当帧立即清除挡火标志，对齐 CA.exe `sub_5608CF`）。
     */
    var boxWalkableMs = IntArray(0)
        private set
    private var boxBreakDurationMs = IntArray(0)
    var simBoxHp = IntArray(0)
        private set
    private var boxLastHitWaveMs = IntArray(0)

    var bombAtCell = IntArray(0)
        private set
    var cellBombMask = LongArray(0)
        private set

    // 每格连续安全时间窗 [safeStartFlat[off+k], safeEndFlat[off+k])，半开区间，单位 ms
    var safeIntervalCount = ByteArray(0)
        private set
    var safeStartFlat = IntArray(0)
        private set
    var safeEndFlat = IntArray(0)
        private set

    val bombCell = IntArray(MAX_BOMBS)
    val bombPower = IntArray(MAX_BOMBS)
    val bombOwner = IntArray(MAX_BOMBS)
    val bombExplodeMs = IntArray(MAX_BOMBS)
    val bombFlameEndMs = IntArray(MAX_BOMBS)
    private val bombProcessed = BooleanArray(MAX_BOMBS)
    private val waveBatch = IntArray(MAX_BOMBS)

    // 单格构建安全时间窗的零分配工作缓冲
    private val tmpDangerStart = IntArray(MAX_BOMBS + 2)
    private val tmpDangerEnd = IntArray(MAX_BOMBS + 2)

    fun ensureSize(rows: Int, cols: Int) {
        val count = rows * cols
        this.rows = rows
        this.cols = cols
        this.cellCount = count
        if (terrain.size < count) {
            terrain = ByteArray(count)
            isMovableBox = BooleanArray(count)
            hasObstacle = BooleanArray(count)
            isPinTile = BooleanArray(count)
            cellFlameRemMs = IntArray(count)
            boxDestroyMs = IntArray(count)
            boxWalkableMs = IntArray(count)
            boxBreakDurationMs = IntArray(count)
            simBoxHp = IntArray(count)
            boxLastHitWaveMs = IntArray(count)
            bombAtCell = IntArray(count)
            cellBombMask = LongArray(count)
            safeIntervalCount = ByteArray(count)
            safeStartFlat = IntArray(count * MAX_SAFE_INTERVALS_PER_CELL)
            safeEndFlat = IntArray(count * MAX_SAFE_INTERVALS_PER_CELL)
        }
    }

    fun cellIndex(row: Int, col: Int): Int = row * cols + col
    fun rowOf(cell: Int): Int = cell / cols
    fun colOf(cell: Int): Int = cell % cols
    fun intervalBase(cell: Int): Int = cell * MAX_SAFE_INTERVALS_PER_CELL

    fun build(
        obs: BattleObservationView,
        extraCell1: Int = -1,
        extraPower1: Int = 1,
        extraFuseMs1: Int = 0,
        extraOwner1: Int = -1,
        extraCell2: Int = -1,
        extraPower2: Int = 1,
        extraFuseMs2: Int = 0,
        extraOwner2: Int = -1,
        pushFromCell: Int = -1,
        pushToCell: Int = -1,
        detonateBombId: Int = -1,
        detonateAtMs: Int = 0,
    ): Boolean {
        val rCount = obs.boardRows
        val cCount = obs.boardCols
        if (rCount <= 0 || cCount <= 0) return false
        ensureSize(rCount, cCount)

        var maxEvent = 0
        var mBoxCount = 0
        var idx = 0
        for (r in 0 until rCount) {
            for (c in 0 until cCount) {
                val kind = obs.tileKindAt(r, c)
                terrain[idx] = when {
                    kind == TileKind.WALL -> TERRAIN_WALL
                    kind == TileKind.BARBED_WIRE -> TERRAIN_BARBED_WIRE
                    kind == TileKind.BREAKING_BOX -> TERRAIN_BREAKING_BOX
                    kind.destructible -> TERRAIN_BOX
                    else -> TERRAIN_EMPTY
                }
                val movable = kind == TileKind.MOVABLE_BOX
                isMovableBox[idx] = movable
                if (movable) mBoxCount++
                simBoxHp[idx] = if (kind.destructible) obs.tileHpAt(r, c).coerceAtLeast(1) else 0
                boxBreakDurationMs[idx] = if (kind.destructible) obs.boxBreakDurationMsAt(r, c).coerceAtLeast(0) else 0
                boxLastHitWaveMs[idx] = -1
                hasObstacle[idx] = obs.hasObstacleAt(r, c)
                isPinTile[idx] = obs.isPinTileAt(r, c)
                val fRem = obs.flameRemainingMsAt(r, c).coerceIn(0, MAX_HORIZON_MS)
                cellFlameRemMs[idx] = fRem
                if (fRem > maxEvent) maxEvent = fRem
                if (kind == TileKind.BREAKING_BOX) {
                    val breakRem = obs.boxBreakRemainingMsAt(r, c).coerceIn(0, MAX_HORIZON_MS)
                    boxDestroyMs[idx] = 0
                    boxWalkableMs[idx] = breakRem
                } else {
                    boxDestroyMs[idx] = INF_TIME
                    boxWalkableMs[idx] = INF_TIME
                }
                bombAtCell[idx] = -1
                cellBombMask[idx] = 0L
                idx++
            }
        }
        movableBoxCount = mBoxCount

        // 0) 可选反事实推箱位移
        if (pushFromCell >= 0 || pushToCell >= 0) {
            if (pushFromCell !in 0 until cellCount || pushToCell !in 0 until cellCount || pushFromCell == pushToCell) {
                return false
            }
            if (!isMovableBox[pushFromCell] || terrain[pushToCell] != TERRAIN_EMPTY) {
                return false
            }
            val movedHp = simBoxHp[pushFromCell].coerceAtLeast(1)
            val movedBreakDur = boxBreakDurationMs[pushFromCell]
            terrain[pushFromCell] = TERRAIN_EMPTY
            isMovableBox[pushFromCell] = false
            simBoxHp[pushFromCell] = 0
            boxBreakDurationMs[pushFromCell] = 0
            terrain[pushToCell] = TERRAIN_BOX
            isMovableBox[pushToCell] = true
            simBoxHp[pushToCell] = movedHp
            boxBreakDurationMs[pushToCell] = movedBreakDur
        }

        // 1) 装载真实水泡
        var n = 0
        val realBombs = obs.bombCount
        for (i in 0 until realBombs) {
            if (n >= MAX_BOMBS) break
            val br = obs.bombRowAt(i)
            val bc = obs.bombColAt(i)
            if (br !in 0 until rCount || bc !in 0 until cCount) continue
            val cell = br * cCount + bc
            if (bombAtCell[cell] >= 0) continue

            val bombId = obs.bombIdAt(i)
            val rawRem = obs.bombRemainingMsAt(i)
            var effectiveRem = when {
                cellFlameRemMs[cell] > 0 -> 0L
                !obs.bombIsMovingAt(i) && isPinTile[cell] -> 0L
                obs.bombIsMovingAt(i) -> rawRem + if (isPinTile[cell]) 0L else obs.bombLandingFuseMsAt(i)
                obs.bombIsRemoteAt(i) -> min(rawRem, REMOTE_ASSUMED_MS)
                else -> rawRem
            }.coerceIn(0L, MAX_HORIZON_MS.toLong()).toInt()
            val pendingDarts = obs.pendingDartCount
            for (d in 0 until pendingDarts) {
                val targetId = obs.pendingDartBombIdAt(d)
                val matched = (targetId != 0xFFFF && targetId == bombId) ||
                    (obs.pendingDartRowAt(d) == br && obs.pendingDartColAt(d) == bc)
                if (matched) {
                    val dartRem = obs.pendingDartRemainingMsAt(d).coerceIn(0L, MAX_HORIZON_MS.toLong()).toInt()
                    if (dartRem < effectiveRem) effectiveRem = dartRem
                }
            }
            if (detonateBombId >= 0 && bombId == detonateBombId) {
                val forced = detonateAtMs.coerceIn(0, MAX_HORIZON_MS)
                if (forced < effectiveRem) effectiveRem = forced
            }

            bombCell[n] = cell
            bombPower[n] = obs.bombPowerAt(i).coerceIn(1, 15)
            bombOwner[n] = obs.bombOwnerAt(i)
            bombExplodeMs[n] = effectiveRem
            bombProcessed[n] = false
            bombAtCell[cell] = n
            n++
        }

        // 2) 装载反事实水泡 #1 / #2
        if (extraCell1 >= 0) {
            if (n >= MAX_BOMBS || extraCell1 >= cellCount) return false
            if (bombAtCell[extraCell1] >= 0 || terrain[extraCell1] != TERRAIN_EMPTY) return false
            bombCell[n] = extraCell1
            bombPower[n] = extraPower1.coerceIn(1, 15)
            bombOwner[n] = extraOwner1
            bombExplodeMs[n] = if (cellFlameRemMs[extraCell1] > 0 || isPinTile[extraCell1]) {
                0
            } else {
                extraFuseMs1.coerceIn(0, MAX_HORIZON_MS)
            }
            bombProcessed[n] = false
            bombAtCell[extraCell1] = n
            n++
        }
        if (extraCell2 >= 0) {
            if (n >= MAX_BOMBS || extraCell2 >= cellCount) return false
            if (bombAtCell[extraCell2] >= 0 || terrain[extraCell2] != TERRAIN_EMPTY) return false
            bombCell[n] = extraCell2
            bombPower[n] = extraPower2.coerceIn(1, 15)
            bombOwner[n] = extraOwner2
            bombExplodeMs[n] = if (cellFlameRemMs[extraCell2] > 0 || isPinTile[extraCell2]) {
                0
            } else {
                extraFuseMs2.coerceIn(0, MAX_HORIZON_MS)
            }
            bombProcessed[n] = false
            bombAtCell[extraCell2] = n
            n++
        }

        bombCount = n
        val flameMs = obs.flameWindowMs.toInt().coerceIn(100, 3_000)

        // 3) 按引爆波次（同一 waveTime 的水泡连同被连锁水泡归入同一 BFS 波次）展开，对齐 SimBoard 两阶段消块
        while (true) {
            var waveTime = INF_TIME
            for (i in 0 until n) {
                if (!bombProcessed[i] && bombExplodeMs[i] < waveTime) {
                    waveTime = bombExplodeMs[i]
                }
            }
            if (waveTime == INF_TIME) break

            var head = 0
            var tail = 0
            for (i in 0 until n) {
                if (!bombProcessed[i] && bombExplodeMs[i] == waveTime) {
                    bombProcessed[i] = true
                    waveBatch[tail++] = i
                }
            }

            while (head < tail) {
                val bIdx = waveBatch[head++]
                val center = bombCell[bIdx]
                val power = bombPower[bIdx]
                val bit = 1L shl bIdx
                cellBombMask[center] = cellBombMask[center] or bit

                val cr = center / cCount
                val cc = center % cCount
                for (d in 0 until 4) {
                    val dr = DIR_DR[d]
                    val dc = DIR_DC[d]
                    for (dist in 1..power) {
                        val nr = cr + dr * dist
                        val nc = cc + dc * dist
                        if (nr !in 0 until rCount || nc !in 0 until cCount) break
                        val ncIdx = nr * cCount + nc
                        val t = terrain[ncIdx]
                        if (t == TERRAIN_WALL) break

                        // 若该格是本波次之前尚未炸穿的箱子：阻断本波次水柱，且同波次仅扣减 1 点耐久
                        if (t == TERRAIN_BOX && (simBoxHp[ncIdx] > 0 || boxDestroyMs[ncIdx] == waveTime)) {
                            cellBombMask[ncIdx] = cellBombMask[ncIdx] or bit
                            if (boxLastHitWaveMs[ncIdx] != waveTime && simBoxHp[ncIdx] > 0) {
                                boxLastHitWaveMs[ncIdx] = waveTime
                                simBoxHp[ncIdx]--
                                if (simBoxHp[ncIdx] == 0 && waveTime < boxDestroyMs[ncIdx]) {
                                    boxDestroyMs[ncIdx] = waveTime
                                    val dur = boxBreakDurationMs[ncIdx]
                                    boxWalkableMs[ncIdx] = if (dur > 0) {
                                        (waveTime + dur).coerceAtMost(MAX_HORIZON_MS)
                                    } else {
                                        (waveTime + 1).coerceAtMost(MAX_HORIZON_MS)
                                    }
                                }
                            }
                            break
                        }

                        cellBombMask[ncIdx] = cellBombMask[ncIdx] or bit
                        val other = bombAtCell[ncIdx]
                        if (other >= 0 && !bombProcessed[other]) {
                            bombExplodeMs[other] = waveTime
                            bombProcessed[other] = true
                            waveBatch[tail++] = other
                        }
                    }
                }
            }
        }

        for (i in 0 until n) {
            val endMs = (bombExplodeMs[i] + flameMs).coerceAtMost(MAX_HORIZON_MS)
            bombFlameEndMs[i] = endMs
            if (endMs > maxEvent) maxEvent = endMs
        }
        latestEventMs = maxEvent

        // 4) 为每格构建不相交连续安全时间窗 [safeStartMs, safeEndMs)
        buildSafeIntervals()
        return true
    }

    private fun buildSafeIntervals() {
        for (cell in 0 until cellCount) {
            val base = cell * MAX_SAFE_INTERVALS_PER_CELL
            val mask = cellBombMask[cell]
            val fRem = cellFlameRemMs[cell]
            if (mask == 0L && fRem <= 0) {
                safeStartFlat[base] = 0
                safeEndFlat[base] = INF_TIME
                safeIntervalCount[cell] = 1
                continue
            }

            // 收集所有半开危险窗 [dStart, dEnd)（对应闭区间燃烧 [start, end] -> [start, end + 1)）
            var dCount = 0
            if (fRem > 0) {
                tmpDangerStart[0] = 0
                tmpDangerEnd[0] = fRem + 1
                dCount = 1
            }
            var remMask = mask
            while (remMask != 0L) {
                val bIdx = remMask.countTrailingZeroBits()
                remMask = remMask and (remMask - 1L)
                val ds = bombExplodeMs[bIdx]
                val de = bombFlameEndMs[bIdx] + 1
                // 插入排序（dCount 极小，绝大多数 <= 3）
                var pos = dCount
                while (pos > 0 && ds < tmpDangerStart[pos - 1]) {
                    tmpDangerStart[pos] = tmpDangerStart[pos - 1]
                    tmpDangerEnd[pos] = tmpDangerEnd[pos - 1]
                    pos--
                }
                tmpDangerStart[pos] = ds
                tmpDangerEnd[pos] = de
                dCount++
            }

            // 合并重叠/紧邻危险窗，同时在 [0, INF_TIME) 上写出补集安全窗
            var sCount = 0
            var curDs = tmpDangerStart[0]
            var curDe = tmpDangerEnd[0]
            if (curDs > 0) {
                safeStartFlat[base] = 0
                safeEndFlat[base] = curDs
                sCount = 1
            }
            for (i in 1 until dCount) {
                val ns = tmpDangerStart[i]
                val ne = tmpDangerEnd[i]
                if (ns <= curDe) {
                    if (ne > curDe) curDe = ne
                } else {
                    if (sCount < MAX_SAFE_INTERVALS_PER_CELL - 1) {
                        safeStartFlat[base + sCount] = curDe
                        safeEndFlat[base + sCount] = ns
                        sCount++
                    }
                    curDs = ns
                    curDe = ne
                }
            }
            if (curDe < INF_TIME) {
                safeStartFlat[base + sCount] = curDe
                safeEndFlat[base + sCount] = INF_TIME
                sCount++
            }
            safeIntervalCount[cell] = sCount.toByte()
        }
    }

    // ========================================================================
    // 单格 1ms 精确安全/危险查询（全 O(1)）
    // ========================================================================

    /** 单格在闭区间 `[t0Ms, t1Ms]` 内是否全程无火。 */
    fun isCellSafeMsRange(cell: Int, t0Ms: Int, t1Ms: Int): Boolean {
        if (cell !in 0 until cellCount) return false
        if (t1Ms < t0Ms) return true
        val tStart = t0Ms.coerceAtLeast(0)
        val tEnd = t1Ms.coerceAtLeast(tStart)
        val base = cell * MAX_SAFE_INTERVALS_PER_CELL
        val cnt = safeIntervalCount[cell].toInt()
        for (k in 0 until cnt) {
            if (tStart >= safeStartFlat[base + k] && tEnd < safeEndFlat[base + k]) {
                return true
            }
        }
        return false
    }

    fun isCellUnsafeMsRange(cell: Int, t0Ms: Int, t1Ms: Int): Boolean =
        !isCellSafeMsRange(cell, t0Ms, t1Ms)

    fun isCellUnsafeAtMs(cell: Int, tMs: Int): Boolean =
        !isCellSafeMsRange(cell, tMs, tMs)

    fun isCellUnsafeEver(cell: Int): Boolean {
        if (cell !in 0 until cellCount) return true
        if (latestEventMs <= 0) return false
        return !(safeIntervalCount[cell].toInt() == 1 && safeStartFlat[cell * MAX_SAFE_INTERVALS_PER_CELL] == 0)
    }

    /**
     * 返回单格在闭区间 `[t0Ms, t1Ms]` 内最早起火的整数毫秒时刻；全程安全返回 [INF_TIME]。
     */
    fun firstCellUnsafeMs(cell: Int, t0Ms: Int, t1Ms: Int = MAX_HORIZON_MS): Int {
        if (cell !in 0 until cellCount) return t0Ms.coerceAtLeast(0)
        if (t1Ms < t0Ms) return INF_TIME
        val tStart = t0Ms.coerceAtLeast(0)
        val base = cell * MAX_SAFE_INTERVALS_PER_CELL
        val cnt = safeIntervalCount[cell].toInt()
        for (k in 0 until cnt) {
            val s = safeStartFlat[base + k]
            val e = safeEndFlat[base + k]
            if (tStart < s) {
                // tStart 落在该安全窗之前的危险窗内
                return tStart
            }
            if (tStart < e) {
                // tStart 落在该安全窗内，最早起火时刻即为安全窗右端点 e
                return if (e <= t1Ms) e else INF_TIME
            }
        }
        return tStart
    }

    /** 查找包含 `tMs` 的安全窗下标 `0 until count`；若 `tMs` 正处于火焰中返回 `-1`。 */
    fun findSafeIntervalContaining(cell: Int, tMs: Int): Int {
        if (cell !in 0 until cellCount || tMs < 0) return -1
        val base = cell * MAX_SAFE_INTERVALS_PER_CELL
        val cnt = safeIntervalCount[cell].toInt()
        for (k in 0 until cnt) {
            if (tMs >= safeStartFlat[base + k] && tMs < safeEndFlat[base + k]) {
                return k
            }
        }
        return -1
    }

    // ========================================================================
    // 亚格像素 `32×15` 临界时刻 1ms 精确受火查询
    // ========================================================================

    /** 计算位姿 `(posX, posY)` 在精确时刻 `tMs` 的 `32×15` 脚底受火重叠面积（px²，半开交集）。 */
    fun hitboxFlameAreaAtMs(posX: Int, posY: Int, tMs: Int): Int {
        if (rows <= 0 || cols <= 0) return SimConfig.FLAME_HITBOX_AREA
        val t = tMs.coerceAtLeast(0)
        val cellPx = SimConfig.CELL_PX
        if (posX % cellPx == 0 && (posY - (cellPx - 1)) % cellPx == 0) {
            val c = SimConfig.pixelToGridCol(posX, cols)
            val r = SimConfig.pixelToGridRow(posY, rows)
            return if (isCellUnsafeAtMs(r * cols + c, t)) SimConfig.FLAME_HITBOX_AREA else 0
        }
        return SimConfig.flameOverlapArea(posX, posY, rows, cols) { r, c ->
            isCellUnsafeAtMs(r * cols + c, t)
        }
    }

    fun isHitboxUnsafeAtMs(
        posX: Int,
        posY: Int,
        tMs: Int,
        minArea: Int = SimConfig.FLAME_HIT_MIN_AREA,
    ): Boolean = hitboxFlameAreaAtMs(posX, posY, tMs) >= minArea

    /**
     * **临界时刻定理**：返回位姿 `(posX, posY)` 在闭区间 `[t0Ms, t1Ms]` 内首次出现 `32×15` 受火面积 `>= minArea` 的精确毫秒；
     * 若整个 `[t0Ms, t1Ms]` 内任意时刻受火面积均 `< minArea`，返回 [INF_TIME]。
     */
    fun firstHitboxUnsafeMs(
        posX: Int,
        posY: Int,
        t0Ms: Int,
        t1Ms: Int = MAX_HORIZON_MS,
        minArea: Int = SimConfig.FLAME_HIT_MIN_AREA,
    ): Int {
        if (rows <= 0 || cols <= 0) return t0Ms.coerceAtLeast(0)
        if (t1Ms < t0Ms) return INF_TIME
        val tStart = t0Ms.coerceAtLeast(0)
        val tEnd = t1Ms.coerceAtLeast(tStart)
        val cellPx = SimConfig.CELL_PX

        // 格心对齐 O(1) 快路径
        if (posX % cellPx == 0 && (posY - (cellPx - 1)) % cellPx == 0) {
            val c = SimConfig.pixelToGridCol(posX, cols)
            val r = SimConfig.pixelToGridRow(posY, rows)
            return if (minArea <= SimConfig.FLAME_HITBOX_AREA) {
                firstCellUnsafeMs(r * cols + c, tStart, tEnd)
            } else {
                INF_TIME
            }
        }

        val left = posX + SimConfig.FLAME_HITBOX_OFFSET_X
        val top = posY + SimConfig.FLAME_HITBOX_OFFSET_Y
        val right = left + SimConfig.FLAME_HITBOX_WIDTH
        val bottom = top + SimConfig.FLAME_HITBOX_HEIGHT
        val minCol = Math.floorDiv(left, cellPx).coerceAtLeast(0)
        val maxCol = Math.floorDiv(right - 1, cellPx).coerceAtMost(cols - 1)
        val minRow = Math.floorDiv(top, cellPx).coerceAtLeast(0)
        val maxRow = Math.floorDiv(bottom - 1, cellPx).coerceAtMost(rows - 1)
        if (minCol > maxCol || minRow > maxRow) return INF_TIME

        // 展开最多 4 格重叠区域（纯栈上局部变量，零分配）
        var activeCells = 0
        var cIdx0 = -1
        var cArea0 = 0
        var cIdx1 = -1
        var cArea1 = 0
        var cIdx2 = -1
        var cArea2 = 0
        var cIdx3 = -1
        var cArea3 = 0
        var maxPossibleArea = 0
        var unionMask = 0L

        for (c in minCol..maxCol) {
            val cellLeft = c * cellPx
            val overlapW = minOf(right, cellLeft + cellPx) - maxOf(left, cellLeft)
            if (overlapW <= 0) continue
            for (r in minRow..maxRow) {
                val cellTop = r * cellPx
                val overlapH = minOf(bottom, cellTop + cellPx) - maxOf(top, cellTop)
                if (overlapH <= 0) continue
                val cellIdx = r * cols + c
                if (isCellSafeMsRange(cellIdx, tStart, tEnd)) continue
                val area = overlapW * overlapH
                maxPossibleArea += area
                unionMask = unionMask or cellBombMask[cellIdx]
                when (activeCells) {
                    0 -> { cIdx0 = cellIdx; cArea0 = area }
                    1 -> { cIdx1 = cellIdx; cArea1 = area }
                    2 -> { cIdx2 = cellIdx; cArea2 = area }
                    else -> { cIdx3 = cellIdx; cArea3 = area }
                }
                activeCells++
            }
        }

        // 所有非安全重叠格即便同时着火也不足阈值（例如假安全带外单侧仅探入 <=21px 宽或 <=9px 高）
        if (maxPossibleArea < minArea) return INF_TIME

        // 仅单格危险且该格重叠面积 >= minArea（最常见的垂直假安全带场景）
        if (activeCells == 1) {
            return firstCellUnsafeMs(cIdx0, tStart, tEnd)
        }

        fun areaAt(t: Int): Int {
            var sum = 0
            if (isCellUnsafeAtMs(cIdx0, t)) sum += cArea0
            if (activeCells > 1 && isCellUnsafeAtMs(cIdx1, t)) sum += cArea1
            if (activeCells > 2 && isCellUnsafeAtMs(cIdx2, t)) sum += cArea2
            if (activeCells > 3 && isCellUnsafeAtMs(cIdx3, t)) sum += cArea3
            return sum
        }

        // 临界点 1：区间起点 tStart
        if (areaAt(tStart) >= minArea) return tStart

        // 临界点 2：区间 (tStart, tEnd] 内所有关联水泡的精确起爆毫秒
        var bestT = tEnd + 1
        var remMask = unionMask
        while (remMask != 0L) {
            val bIdx = remMask.countTrailingZeroBits()
            remMask = remMask and (remMask - 1L)
            val expT = bombExplodeMs[bIdx]
            if (expT in (tStart + 1) until bestT) {
                if (areaAt(expT) >= minArea) {
                    bestT = expT
                }
            }
        }
        return if (bestT <= tEnd) bestT else INF_TIME
    }

    fun isHitboxUnsafeMsRange(
        posX: Int,
        posY: Int,
        t0Ms: Int,
        t1Ms: Int,
        minArea: Int = SimConfig.FLAME_HIT_MIN_AREA,
    ): Boolean = firstHitboxUnsafeMs(posX, posY, t0Ms, t1Ms, minArea) != INF_TIME

    fun isHitboxUnsafeEver(
        posX: Int,
        posY: Int,
        fromMs: Int = 0,
        minArea: Int = SimConfig.FLAME_HIT_MIN_AREA,
    ): Boolean {
        if (latestEventMs < fromMs || latestEventMs <= 0) return false
        return firstHitboxUnsafeMs(posX, posY, fromMs, latestEventMs, minArea) != INF_TIME
    }

    // ========================================================================
    // 动态地形通行与同源运动学步进
    // ========================================================================

    fun isWalkableAt(row: Int, col: Int, timeMs: Int): Boolean {
        if (row !in 0 until rows || col !in 0 until cols) return false
        val idx = row * cols + col
        return when (terrain[idx]) {
            TERRAIN_EMPTY -> true
            TERRAIN_BOX, TERRAIN_BREAKING_BOX -> timeMs >= boxWalkableMs[idx]
            else -> false
        }
    }

    fun isDestructibleAt(row: Int, col: Int, timeMs: Int): Boolean {
        if (row !in 0 until rows || col !in 0 until cols) return false
        val idx = row * cols + col
        val t = terrain[idx]
        return (t == TERRAIN_BOX || t == TERRAIN_BREAKING_BOX) && timeMs < boxWalkableMs[idx]
    }

    fun hasActiveBombAt(row: Int, col: Int, timeMs: Int): Boolean {
        if (row !in 0 until rows || col !in 0 until cols) return false
        val bIdx = bombAtCell[row * cols + col]
        return bIdx >= 0 && bombExplodeMs[bIdx] > timeMs
    }

    fun isPassableAt(cell: Int, timeMs: Int, canPassBox: Boolean, avoidObstacles: Boolean): Boolean {
        if (cell !in 0 until cellCount) return false
        val t = terrain[cell]
        if (blocksMove(t)) return false
        if ((t == TERRAIN_BOX || t == TERRAIN_BREAKING_BOX) && !canPassBox && timeMs < boxWalkableMs[cell]) return false
        val bIdx = bombAtCell[cell]
        if (bIdx >= 0 && bombExplodeMs[bIdx] > timeMs) return false
        if (avoidObstacles && hasObstacle[cell]) return false
        return true
    }

    /** 使用与 [bnbemu.server.sim.BattleSimulation] 完全同源的 [SimKinematics] 在未来时刻 `timeMs` 推进一帧。 */
    fun stepKinematics(
        cursor: SimKinematicCursor,
        dir: BotMoveDirection,
        speedLevel: Int,
        dtMs: Long,
        timeMs: Int,
        canPassBox: Boolean,
    ) {
        SimKinematics.step(
            cursor = cursor,
            dir = dir,
            effectiveSpeedLevel = speedLevel,
            dtMs = dtMs,
            width = cols,
            height = rows,
            canPassBox = canPassBox,
            isWalkable = { r, c -> isWalkableAt(r, c, timeMs) },
            isDestructible = { r, c -> isDestructibleAt(r, c, timeMs) },
            hasActiveBomb = { r, c -> hasActiveBombAt(r, c, timeMs) },
        )
    }

    /** 计算某格在 `timeMs` 时刻四向可安全跨入的邻格数（0..4）。 */
    fun countEscapeDirsAtMs(
        cell: Int,
        timeMs: Int,
        stepMs: Int,
        canPassBox: Boolean,
        avoidObstacles: Boolean,
        blockedMask: Int = 0,
    ): Int {
        if (cell !in 0 until cellCount) return 0
        val r = cell / cols
        val c = cell % cols
        var count = 0
        for (d in 0 until 4) {
            if ((blockedMask and (1 shl d)) != 0) continue
            val nr = r + DIR_DR[d]
            val nc = c + DIR_DC[d]
            if (nr !in 0 until rows || nc !in 0 until cols) continue
            val nCell = nr * cols + nc
            if (!isPassableAt(nCell, timeMs, canPassBox, avoidObstacles)) continue
            val enterMs = timeMs + railEnterHurtboxMs(d, stepMs)
            val arriveMs = timeMs + stepMs
            if (isCellSafeMsRange(nCell, enterMs, arriveMs)) {
                count++
            }
        }
        return count
    }

    fun isCellHitByBomb(cell: Int, bombIdx: Int): Boolean {
        if (cell !in 0 until cellCount || bombIdx !in 0 until MAX_BOMBS) return false
        return (cellBombMask[cell] and (1L shl bombIdx)) != 0L
    }

    /** O(power) 局域逃生快检（用于多箱发育场预筛）。 */
    fun hasLocalEscapeForBomb(
        cell: Int,
        power: Int,
        maxEscapeSteps: Int,
        canPassBox: Boolean,
        avoidObstacles: Boolean = false,
    ): Boolean {
        if (cell !in 0 until cellCount) return false
        val tc = terrain[cell]
        if ((tc != TERRAIN_EMPTY && tc != TERRAIN_BREAKING_BOX) || bombAtCell[cell] >= 0) return false
        val checkMs = if (tc == TERRAIN_BREAKING_BOX) boxWalkableMs[cell] else 0
        if (checkMs >= INF_TIME) return false
        val maxSteps = maxEscapeSteps.coerceAtLeast(1)
        val effPower = power.coerceIn(1, 15)
        val scanLimit = min(effPower + 1, maxSteps)
        val r = cell / cols
        val c = cell % cols
        for (d in 0 until 4) {
            val dr = DIR_DR[d]
            val dc = DIR_DC[d]
            for (step in 1..scanLimit) {
                val nr = r + dr * step
                val nc = c + dc * step
                if (nr !in 0 until rows || nc !in 0 until cols) break
                val nCell = nr * cols + nc
                if (!isPassableAt(nCell, checkMs, canPassBox, avoidObstacles)) break
                if (isCellUnsafeMsRange(nCell, checkMs, checkMs + 220)) break
                if (step > effPower) return true
                if (step + 1 <= maxSteps) {
                    val pr1 = nr + dc
                    val pc1 = nc + dr
                    if (pr1 in 0 until rows && pc1 in 0 until cols) {
                        val pCell1 = pr1 * cols + pc1
                        if (isPassableAt(pCell1, checkMs, canPassBox, avoidObstacles) &&
                            isCellSafeMsRange(pCell1, checkMs, checkMs + 220)
                        ) {
                            return true
                        }
                    }
                    val pr2 = nr - dc
                    val pc2 = nc - dr
                    if (pr2 in 0 until rows && pc2 in 0 until cols) {
                        val pCell2 = pr2 * cols + pc2
                        if (isPassableAt(pCell2, checkMs, canPassBox, avoidObstacles) &&
                            isCellSafeMsRange(pCell2, checkMs, checkMs + 220)
                        ) {
                            return true
                        }
                    }
                }
            }
        }
        return false
    }

    fun countNewBoxesHitAt(cell: Int, power: Int): Int {
        if (cell !in 0 until cellCount) return 0
        val tc = terrain[cell]
        if (tc != TERRAIN_EMPTY && tc != TERRAIN_BREAKING_BOX) return 0
        val r = cell / cols
        val c = cell % cols
        var hits = 0
        for (d in 0 until 4) {
            val dr = DIR_DR[d]
            val dc = DIR_DC[d]
            for (step in 1..power) {
                val nr = r + dr * step
                val nc = c + dc * step
                if (nr !in 0 until rows || nc !in 0 until cols) break
                val nCell = nr * cols + nc
                val t = terrain[nCell]
                if (t == TERRAIN_WALL) break
                if (t == TERRAIN_BOX) {
                    if (boxDestroyMs[nCell] == INF_TIME) hits++
                    break
                }
            }
        }
        return hits
    }

    companion object {
        const val MAX_HORIZON_MS = 8_000
        const val MAX_BOMBS = 64
        const val MAX_SAFE_INTERVALS_PER_CELL = 8
        const val INF_TIME = 0x3FFFFFFF
        const val REMOTE_ASSUMED_MS = 500L

        const val TERRAIN_EMPTY: Byte = 0
        const val TERRAIN_WALL: Byte = 1
        const val TERRAIN_BOX: Byte = 2
        const val TERRAIN_BARBED_WIRE: Byte = 3
        const val TERRAIN_BREAKING_BOX: Byte = 4

        /**
         * 格心轨道边 `u -> v`（40px）上的精确非对称 `32×15` 受火脱离/踏入像素常数：
         * - `LEFT(0) / RIGHT(2)`：移动 `15px` 后源格重叠降至 `21×15 = 315 < 320`；移动 `26px` 后目标格重叠达 `22×15 = 330 >= 320`。
         * - `UP(1)`：移动 `30px`（`posY` 从 `40r+39` 到 `40r+9`）后源格重叠降至 `32×9 = 288 < 320`；
         *   移动 `34px`（`posY = 40r+5`）后目标格 `(r-1)` 重叠达 `32×10 = 320`。
         * - `DOWN(3)`：移动 `7px`（`posY` 从 `40r+39` 到 `40r+46`）后源格重叠降至 `32×9 = 288 < 320`；
         *   移动 `11px`（`posY = 40r+50`）后目标格 `(r+1)` 重叠达 `32×10 = 320`。
         */
        val RAIL_EXIT_HURTBOX_PX = intArrayOf(15, 30, 15, 7)
        val RAIL_ENTER_HURTBOX_PX = intArrayOf(26, 34, 26, 11)

        /** 方向顺序：0=LEFT, 1=UP, 2=RIGHT, 3=DOWN。 */
        val DIR_DR = intArrayOf(0, -1, 0, 1)
        val DIR_DC = intArrayOf(-1, 0, 1, 0)
        val DIR_ENUMS = arrayOf(
            BotMoveDirection.LEFT,
            BotMoveDirection.UP,
            BotMoveDirection.RIGHT,
            BotMoveDirection.DOWN,
        )

        /**
         * 紧急避险引信阈值（ms）：与安全护盾回拉阈值、巡航 SIPP 跨水柱余量、近场 MPC 评分共用同一基准，
         * 避免非危险期允许踏入长引信水柱、跨线瞬间又被危险态/护盾拉回安全斜角格。
         */
        internal const val URGENT_HAZARD_MS = 900

        /** 亚格 L 形桥接邻格相对格心展开放松的滞回余量（ms），避免 30/33ms 帧取整在临界引信处撤回刚迈出的第一步。 */
        internal const val CRUISE_BRIDGE_HYSTERESIS_MS = 60

        /** 常规巡航期进入待爆水柱格心时必须剩余的最小安全引信（ms），覆盖紧急阈值与至少一整格跨出耗时。 */
        internal fun cruiseBombRayMarginMs(stepMs: Int): Int =
            URGENT_HAZARD_MS + stepMs.coerceIn(120, 400)

        fun blocksMove(t: Byte): Boolean = t == TERRAIN_WALL || t == TERRAIN_BARBED_WIRE

        fun oppositeDirIndex(dirIdx: Int): Int = (dirIdx + 2) and 3

        fun dirToIndex(dir: BotMoveDirection): Int = when (dir) {
            BotMoveDirection.LEFT -> 0
            BotMoveDirection.UP -> 1
            BotMoveDirection.RIGHT -> 2
            BotMoveDirection.DOWN -> 3
            BotMoveDirection.NONE -> -1
        }

        fun cellCenterX(col: Int): Int = col * SimConfig.CELL_PX
        fun cellCenterY(row: Int): Int = row * SimConfig.CELL_PX + (SimConfig.CELL_PX - 1)

        fun isCellCenterAligned(posX: Int, posY: Int): Boolean =
            posX % SimConfig.CELL_PX == 0 && (posY - (SimConfig.CELL_PX - 1)) % SimConfig.CELL_PX == 0

        /** 走完一整格（40px）的精确毫秒（对齐客户端每 30ms 移动 `speedLevel` px）。 */
        fun stepTimeMs(speedLevel: Int): Int {
            val spd = speedLevel.coerceIn(1, 12)
            return ((SimConfig.CELL_PX * 30 + spd - 1) / spd).coerceIn(90, 1200)
        }

        fun pxToDurationMs(distPx: Int, speedLevel: Int, roundUp: Boolean = true): Int {
            if (distPx <= 0) return 0
            val spd = speedLevel.coerceIn(1, 12)
            return if (roundUp) {
                (distPx * 30 + spd - 1) / spd
            } else {
                (distPx * 30) / spd
            }
        }

        fun railExitHurtboxMs(dirIdx: Int, stepMs: Int): Int =
            ((RAIL_EXIT_HURTBOX_PX[dirIdx] * stepMs + SimConfig.CELL_PX - 1) / SimConfig.CELL_PX).coerceIn(1, stepMs)

        fun railEnterHurtboxMs(dirIdx: Int, stepMs: Int): Int =
            ((RAIL_ENTER_HURTBOX_PX[dirIdx] * stepMs) / SimConfig.CELL_PX).coerceIn(0, stepMs)

        fun manhattanTimeMs(posX: Int, posY: Int, targetRow: Int, targetCol: Int, speedLevel: Int): Int {
            val distPx = abs(cellCenterX(targetCol) - posX) + abs(cellCenterY(targetRow) - posY)
            return pxToDurationMs(distPx, speedLevel, roundUp = true).coerceAtLeast(30)
        }
    }
}
