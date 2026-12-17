package bnbemu.client.assets

import bnbemu.server.bot.BotMoveDirection
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 解析 `resource/fx/ObjectTable/ObjectTable.bin` 中的全部 `Ship/` 坐骑动作表，
 * 提供各方向移动（`00..03 Move`）与静止（`04..07 Stop`）动作帧序列。
 *
 * 动作下标对齐原版 `CA.exe sub_45E010`：
 * - `0 = Move Left`, `1 = Move Up`, `2 = Move Right`, `3 = Move Down`
 * - `4 = Stop Left`, `5 = Stop Up`, `6 = Stop Right`, `7 = Stop Down`
 */
class ShipAnimTable(
    private val actionsByShipKey: Map<String, List<TileAction?>>,
) {
    val shipCount: Int get() = actionsByShipKey.size

    fun action(shipName: String, dir: BotMoveDirection, isMoving: Boolean): TileAction? {
        val actions = actionsByShipKey[shipName.lowercase()] ?: return null
        val dirIdx = when (dir) {
            BotMoveDirection.LEFT -> 0
            BotMoveDirection.UP -> 1
            BotMoveDirection.RIGHT -> 2
            BotMoveDirection.DOWN, BotMoveDirection.NONE -> 3
        }
        val actionId = if (isMoving) dirIdx else dirIdx + 4
        return actions.getOrNull(actionId) ?: actions.getOrNull(dirIdx)
    }

    companion object {
        fun load(fxRoot: File): ShipAnimTable? {
            val tableFile = File(fxRoot, "ObjectTable/ObjectTable.bin")
            if (!tableFile.isFile) return null
            return runCatching { parse(tableFile.readBytes()) }.getOrNull()
        }

        fun parse(bytes: ByteArray): ShipAnimTable? {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (buf.remaining() < 4) return null
            val entryCount = buf.int
            if (entryCount <= 0 || entryCount > 100_000) return null

            val shipEntries = ArrayList<Pair<String, Int>>()
            for (i in 0 until entryCount) {
                val name = readLengthPrefixedString(buf) ?: return null
                if (buf.remaining() < 4) return null
                val off = buf.int
                if (name.startsWith("Ship/", ignoreCase = true)) {
                    shipEntries += name to off
                }
            }

            val map = HashMap<String, List<TileAction?>>(shipEntries.size * 2)
            for ((name, off) in shipEntries) {
                if (off < 0 || off + 4 > bytes.size) continue
                buf.position(off)
                val actionCount = buf.int
                if (actionCount <= 0 || actionCount > 1024) continue

                val actions = ArrayList<TileAction?>(actionCount)
                for (a in 0 until actionCount) {
                    val actionName = readLengthPrefixedString(buf) ?: break
                    val resourceName = readLengthPrefixedString(buf) ?: break
                    if (buf.remaining() < 4) break
                    val frameCount = buf.int
                    if (frameCount < 0 || frameCount * 8 > buf.remaining()) break

                    val frameIds = IntArray(frameCount)
                    val frameDelays = IntArray(frameCount)
                    for (f in 0 until frameCount) {
                        frameIds[f] = buf.int
                        frameDelays[f] = buf.int
                    }
                    actions += if (resourceName.isNotEmpty() && frameCount > 0) {
                        TileAction(
                            name = actionName,
                            resource = resourceName,
                            frameIds = frameIds,
                            frameDelays = frameDelays,
                        )
                    } else {
                        null
                    }
                }
                if (actions.isNotEmpty()) {
                    map[name.lowercase()] = actions
                }
            }

            return ShipAnimTable(map)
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
