package bnbemu.client.assets

import bnbemu.server.sim.SimConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 原版 `ObjectTable/ObjectTable.bin` 中单个方块对象的动作定义（如 `Default`、`Broken`）。
 *
 * - `resource` 为相对于 `resource/fx/` 且不含 `.bin` 后缀的资源路径（例如 `Tile04/Box03break`、`Tile00/BoxGray`）；
 * - `frameIds` 与 `frameDelays` 等长，`frameDelays[i]` 单位为原版客户端 tick（1 tick = 30ms）。
 */
data class TileAction(
    val name: String,
    val resource: String,
    val frameIds: IntArray,
    val frameDelays: IntArray,
) {
    val totalTicks: Int = run {
        var sum = 0
        for (d in frameDelays) {
            sum += if (d > 0) d else 1
        }
        sum
    }

    fun durationMs(tickMs: Float = SimConfig.CLIENT_TICK_MS.toFloat()): Float = totalTicks * tickMs

    /**
     * 按已播放毫秒数 [elapsedMs] 返回当前应显示的 `.bin` 帧索引；
     * - `loop = true`：用于待机循环动画（如 `Default`）；
     * - `loop = false, holdLastFrame = false`：用于一次性动作（如 `Broken`），超出总时长后返回 `-1`；
     * - `loop = false, holdLastFrame = true`：用于受击震动等定格过渡动作（如 `Default01_Shaken`），播完后停留在末帧。
     */
    fun frameIdAtElapsedMs(
        elapsedMs: Float,
        tickMs: Float = SimConfig.CLIENT_TICK_MS.toFloat(),
        loop: Boolean = false,
        holdLastFrame: Boolean = false,
    ): Int {
        if (frameIds.isEmpty() || totalTicks <= 0) return -1
        if (frameIds.size == 1 && (loop || holdLastFrame)) return frameIds[0]

        val rawTick = (elapsedMs / tickMs).toInt()
        val tick = when {
            loop -> ((rawTick % totalTicks) + totalTicks) % totalTicks
            rawTick < 0 -> if (holdLastFrame) 0 else return -1
            rawTick >= totalTicks -> if (holdLastFrame) return frameIds.last() else return -1
            else -> rawTick
        }

        var acc = 0
        for (i in frameIds.indices) {
            val d = if (i < frameDelays.size && frameDelays[i] > 0) frameDelays[i] else 1
            acc += d
            if (tick < acc) return frameIds[i]
        }
        return frameIds.last()
    }
}

/**
 * 解析 `resource/fx/ObjectTable/ObjectTable.bin` 全量方块动作表（按 0-based `tileId` 直接索引），
 * 为模拟客户端提供每个方块种类权威的 `Default`（静止/待机）与 `Broken`（炸毁）动画序列。
 */
class TileAnimTable(
    private val defaultActions: Array<TileAction?>,
    private val brokenActions: Array<TileAction?>,
    private val shakenHorzActions: Array<TileAction?> = arrayOfNulls(defaultActions.size),
    private val shakenVertActions: Array<TileAction?> = arrayOfNulls(defaultActions.size),
    private val damageIdleStages: Array<Array<TileAction>?> = arrayOfNulls(defaultActions.size),
    private val damageShakenStages: Array<Array<TileAction?>?> = arrayOfNulls(defaultActions.size),
) {
    val entryCount: Int get() = defaultActions.size

    fun defaultAction(tileId: Int): TileAction? = defaultActions.getOrNull(tileId)

    /**
     * 对齐 CA.exe `CGOTileFixedBox::Update` (`sub_476E27`) 与 `CGOTileMovableBox::Update` (`sub_4770DE`)：
     * 含多阶段破损动作（`Default`, `Default02`, ..., `Default0N`）的强力箱按剩余 [hp] 选取对应破损状态贴图：
     * `stageIndex = (stageCount - hp).coerceIn(0, stageCount - 1)`，与原版 `max(1, actionCount - 2*hp + 1)` 等价；
     * 普通 1 血方块直接返回 [defaultAction]。
     */
    fun defaultActionForHp(tileId: Int, hp: Int): TileAction? {
        val stages = damageIdleStages.getOrNull(tileId)
        if (stages != null && stages.isNotEmpty()) {
            val stageIdx = (stages.size - hp).coerceIn(0, stages.size - 1)
            return stages[stageIdx]
        }
        return defaultActions.getOrNull(tileId)
    }

    /**
     * 多血量强力箱从 [hpBeforeHit] 受损一击但尚未摧毁时的震动过渡动作（对齐 `Default01_Shaken..Default04_Shaken`）。
     */
    fun damageShakenAction(tileId: Int, hpBeforeHit: Int): TileAction? {
        val stages = damageIdleStages.getOrNull(tileId) ?: return null
        val shaken = damageShakenStages.getOrNull(tileId) ?: return null
        if (stages.isEmpty()) return null
        val stageIdx = (stages.size - hpBeforeHit).coerceIn(0, stages.size - 1)
        return shaken.getOrNull(stageIdx)
    }

    fun brokenAction(tileId: Int): TileAction? = brokenActions.getOrNull(tileId)

    /**
     * 对齐 CA.exe `sub_478680(tile, (dir % 2 == 0) + 1, ...)`：
     * - 垂直进出（`horizontalMove = false`，上下穿过）：优先播放动作 1（`ShakenHorz`，草丛/帐篷左右摇摆）；
     * - 水平进出（`horizontalMove = true`，左右穿过）：优先播放动作 2（`ShakenVert`，草丛上下摇摆）；
     * 若目标方向缺失或仅 1 帧静图，则回退到另一方向抖动动作。
     */
    fun shakenAction(tileId: Int, horizontalMove: Boolean): TileAction? {
        val primary = if (horizontalMove) shakenVertActions.getOrNull(tileId) else shakenHorzActions.getOrNull(tileId)
        if (primary != null && primary.frameIds.size > 1) return primary
        val fallback = if (horizontalMove) shakenHorzActions.getOrNull(tileId) else shakenVertActions.getOrNull(tileId)
        if (fallback != null && fallback.frameIds.size > 1) return fallback
        return primary ?: fallback
    }

    companion object {
        private val DAMAGE_IDLE_REGEX = Regex("""^Default(\d+)$""", RegexOption.IGNORE_CASE)
        private val DAMAGE_SHAKEN_REGEX = Regex("""^Default(\d+)_Shaken$""", RegexOption.IGNORE_CASE)

        fun load(fxRoot: File): TileAnimTable? {
            val tableFile = File(fxRoot, "ObjectTable/ObjectTable.bin")
            if (!tableFile.isFile) return null
            return runCatching { parse(tableFile.readBytes()) }.getOrNull()
        }

        fun parse(bytes: ByteArray): TileAnimTable? {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (buf.remaining() < 4) return null
            val entryCount = buf.int
            if (entryCount <= 0 || entryCount > 100_000) return null

            val offsets = IntArray(entryCount)
            for (i in 0 until entryCount) {
                if (buf.remaining() < 4) return null
                val nameLen = buf.int
                if (nameLen < 0 || nameLen > buf.remaining() - 4) return null
                buf.position(buf.position() + nameLen)
                offsets[i] = buf.int
            }

            val defaults = arrayOfNulls<TileAction>(entryCount)
            val brokens = arrayOfNulls<TileAction>(entryCount)
            val shakenHorzs = arrayOfNulls<TileAction>(entryCount)
            val shakenVerts = arrayOfNulls<TileAction>(entryCount)
            val damageIdles = arrayOfNulls<Array<TileAction>>(entryCount)
            val damageShakens = arrayOfNulls<Array<TileAction?>>(entryCount)

            for (i in 0 until entryCount) {
                val off = offsets[i]
                if (off < 0 || off + 4 > bytes.size) continue
                buf.position(off)
                val actionCount = buf.int
                if (actionCount <= 0 || actionCount > 1024) continue

                var stageIdles: MutableMap<Int, TileAction>? = null
                var stageShakens: MutableMap<Int, TileAction>? = null

                for (a in 0 until actionCount) {
                    val actionName = readLengthPrefixedString(buf) ?: break
                    val resourceName = readLengthPrefixedString(buf) ?: break
                    if (buf.remaining() < 4) break
                    val frameCount = buf.int
                    if (frameCount < 0 || frameCount * 8 > buf.remaining()) break

                    val isDefault = defaults[i] == null && actionName.equals("Default", ignoreCase = true)
                    val isBroken = brokens[i] == null && actionName.equals("Broken", ignoreCase = true)
                    val isShakenHorz = shakenHorzs[i] == null && actionName.equals("ShakenHorz", ignoreCase = true)
                    val isShakenVert = shakenVerts[i] == null && actionName.equals("ShakenVert", ignoreCase = true)
                    val damageIdleStage = if (!isDefault) {
                        DAMAGE_IDLE_REGEX.matchEntire(actionName)?.groupValues?.get(1)?.toIntOrNull()
                    } else {
                        null
                    }
                    val damageShakenStage = DAMAGE_SHAKEN_REGEX.matchEntire(actionName)
                        ?.groupValues?.get(1)?.toIntOrNull()

                    if (isDefault || isBroken || isShakenHorz || isShakenVert ||
                        damageIdleStage != null || damageShakenStage != null
                    ) {
                        val frameIds = IntArray(frameCount)
                        val frameDelays = IntArray(frameCount)
                        for (f in 0 until frameCount) {
                            frameIds[f] = buf.int
                            frameDelays[f] = buf.int
                        }
                        if (resourceName.isNotEmpty() && frameCount > 0) {
                            val act = TileAction(
                                name = actionName,
                                resource = resourceName,
                                frameIds = frameIds,
                                frameDelays = frameDelays,
                            )
                            if (isDefault) defaults[i] = act
                            if (isBroken) brokens[i] = act
                            if (isShakenHorz) shakenHorzs[i] = act
                            if (isShakenVert) shakenVerts[i] = act
                            if (damageIdleStage != null && damageIdleStage >= 1) {
                                val map = stageIdles ?: HashMap<Int, TileAction>().also { stageIdles = it }
                                map.putIfAbsent(damageIdleStage, act)
                            }
                            if (damageShakenStage != null && damageShakenStage >= 1) {
                                val map = stageShakens ?: HashMap<Int, TileAction>().also { stageShakens = it }
                                map.putIfAbsent(damageShakenStage, act)
                            }
                        }
                    } else {
                        buf.position(buf.position() + frameCount * 8)
                    }
                }

                val extraIdles = stageIdles
                val baseDefault = defaults[i]
                if (extraIdles != null && extraIdles.isNotEmpty() && baseDefault != null) {
                    val ordered = ArrayList<TileAction>(extraIdles.size + 1)
                    ordered.add(extraIdles[1] ?: baseDefault)
                    val sortedKeys = extraIdles.keys.filter { it >= 2 }.sorted()
                    for (k in sortedKeys) {
                        extraIdles[k]?.let { ordered.add(it) }
                    }
                    if (ordered.size > 1) {
                        damageIdles[i] = ordered.toTypedArray()
                        val shakens = stageShakens
                        if (shakens != null && shakens.isNotEmpty()) {
                            damageShakens[i] = Array(ordered.size) { idx -> shakens[idx + 1] }
                        }
                    }
                }
            }

            return TileAnimTable(defaults, brokens, shakenHorzs, shakenVerts, damageIdles, damageShakens)
        }

        private fun readLengthPrefixedString(buf: ByteBuffer): String? {
            if (buf.remaining() < 4) return null
            val len = buf.int
            if (len < 0 || len > buf.remaining()) return null
            val arr = ByteArray(len)
            buf.get(arr)
            return String(arr, Charsets.ISO_8859_1)
        }
    }
}
