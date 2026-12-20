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
     * - `loop = false`：用于一次性动作（如 `Broken`），超出总时长后返回 `-1`。
     */
    fun frameIdAtElapsedMs(
        elapsedMs: Float,
        tickMs: Float = SimConfig.CLIENT_TICK_MS.toFloat(),
        loop: Boolean = false,
    ): Int {
        if (frameIds.isEmpty() || totalTicks <= 0) return -1
        if (frameIds.size == 1 && loop) return frameIds[0]

        val rawTick = (elapsedMs / tickMs).toInt()
        val tick = if (loop) {
            ((rawTick % totalTicks) + totalTicks) % totalTicks
        } else {
            if (rawTick < 0 || rawTick >= totalTicks) return -1
            rawTick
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
) {
    val entryCount: Int get() = defaultActions.size

    fun defaultAction(tileId: Int): TileAction? = defaultActions.getOrNull(tileId)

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

            for (i in 0 until entryCount) {
                val off = offsets[i]
                if (off < 0 || off + 4 > bytes.size) continue
                buf.position(off)
                val actionCount = buf.int
                if (actionCount <= 0 || actionCount > 1024) continue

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

                    if (isDefault || isBroken || isShakenHorz || isShakenVert) {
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
                        }
                    } else {
                        buf.position(buf.position() + frameCount * 8)
                    }
                }
            }

            return TileAnimTable(defaults, brokens, shakenHorzs, shakenVerts)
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
