package bnbemu.client.assets

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 原版 `ObjectTable/ObjectTable.bin` 中 `Flame/Flame` 的单条水柱动作序列：
 * - `0..14`：`FireC01..FireC10`（中心水花，帧索引全部来自 `0..3`）
 * - `15..29`：`FireL01..FireL10`（向左水柱，帧索引满足 `id % 4 == 0`）
 * - `30..44`：`FireU01..FireU10`（向上水柱，帧索引满足 `id % 4 == 1`）
 * - `45..59`：`FireR01..FireR10`（向右水柱，帧索引满足 `id % 4 == 2`）
 * - `60..74`：`FireD01..FireD10`（向下水柱，帧索引满足 `id % 4 == 3`）
 * - `75`：`FireTimebomb`（定时炸弹特效）
 */
data class FlameAction(
    val actionId: Int,
    val name: String,
    val resource: String,
    val frames: IntArray,
)

class FlameAnimTable(
    val actions: List<FlameAction>,
) {
    fun action(actionId: Int): FlameAction? = actions.getOrNull(actionId)

    fun frameCount(actionId: Int): Int = actions.getOrNull(actionId)?.frames?.size ?: 0

    fun frameIdAt(actionId: Int, frameIndex: Int): Int {
        val frames = actions.getOrNull(actionId)?.frames ?: return -1
        if (frameIndex < 0 || frameIndex >= frames.size) return -1
        return frames[frameIndex]
    }

    companion object {
        private const val TARGET_OBJECT_NAME = "Flame/Flame"

        fun load(fxRoot: File): FlameAnimTable? {
            val tableFile = File(fxRoot, "ObjectTable/ObjectTable.bin")
            if (!tableFile.isFile) return null
            return runCatching { parse(tableFile.readBytes()) }.getOrNull()
        }

        fun parse(bytes: ByteArray): FlameAnimTable? {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (buf.remaining() < 4) return null
            val entryCount = buf.int
            if (entryCount <= 0 || entryCount > 100_000) return null

            var targetOffset = -1
            for (i in 0 until entryCount) {
                if (buf.remaining() < 4) return null
                val nameLen = buf.int
                if (nameLen < 0 || nameLen > buf.remaining() - 4) return null
                val nameBytes = ByteArray(nameLen)
                buf.get(nameBytes)
                val dataOffset = buf.int
                if (targetOffset < 0 && nameLen == TARGET_OBJECT_NAME.length) {
                    val name = String(nameBytes, Charsets.ISO_8859_1)
                    if (name == TARGET_OBJECT_NAME) {
                        targetOffset = dataOffset
                    }
                }
            }
            if (targetOffset < 0 || targetOffset + 4 > bytes.size) return null

            buf.position(targetOffset)
            val actionCount = buf.int
            if (actionCount <= 0 || actionCount > 1024) return null

            val actions = ArrayList<FlameAction>(actionCount)
            for (a in 0 until actionCount) {
                val actionName = readLengthPrefixedString(buf) ?: return null
                val resourceName = readLengthPrefixedString(buf) ?: return null
                if (buf.remaining() < 4) return null
                val frameCount = buf.int
                if (frameCount < 0 || frameCount * 8 > buf.remaining()) return null
                val frames = IntArray(frameCount)
                for (f in 0 until frameCount) {
                    frames[f] = buf.int
                    buf.int // delay（原版 Flame/Flame 均为 1 tick = 30ms）
                }
                actions += FlameAction(
                    actionId = a,
                    name = actionName,
                    resource = resourceName,
                    frames = frames,
                )
            }
            return FlameAnimTable(actions)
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
