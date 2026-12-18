package bnbemu.data

import org.tinylog.kotlin.Logger
import java.nio.charset.StandardCharsets

/**
 * 客户端对象名与动作时长索引表（`resource/fx/ObjectTable/ObjectTable.bin`）。
 *
 * 地图 `.bin` 中的 `blockTileId` / `groundTileId` 均是本表的 0-based 下标，
 * 用于：
 * 1. 将整数 ID 解析为对象名（如 `"Tile00_Box/BoxGray"`、`"Tile00_Passable/Herb00"`），
 *    进而查 [TileInfoCatalog] 获取真实方块语义；
 * 2. 提取方块对象的 `Broken` 破坏动作总帧数（每帧 30ms），供仿真内核精确模拟
 *    CA.exe `CGOTileFixedBox::Update` / `CGOTileMovableBox::Update` 的破箱碰撞解除时机。
 */
object ObjectTableCatalog {

    private const val PATH = "resource/fx/ObjectTable/ObjectTable.bin"
    const val CLIENT_TICK_MS = 30L

    internal data class ParsedObjectTable(
        val names: List<String>,
        val brokenTicksById: IntArray,
    )

    private val table: ParsedObjectTable by lazy { load() }

    val names: List<String> get() = table.names

    fun nameOf(objectId: Int): String? = table.names.getOrNull(objectId)

    /**
     * 返回指定 `objectId` 的 `Broken` 破坏动画总 tick 数（1 tick = 30ms）；
     * 无 `Broken` 动作或越界返回 `0`。
     */
    fun brokenTicksOf(objectId: Int): Int {
        val ticks = table.brokenTicksById
        return if (objectId in ticks.indices) ticks[objectId] else 0
    }

    /**
     * 返回指定 `objectId` 的 `Broken` 破坏动画总时长（ms）；无 `Broken` 动作或越界返回 `0L`。
     */
    fun brokenDurationMsOf(objectId: Int, tickMs: Long = CLIENT_TICK_MS): Long =
        brokenTicksOf(objectId).toLong() * tickMs.coerceAtLeast(1L)

    internal fun parse(data: ByteArray): List<String> = parseTable(data).names

    internal fun parseTable(data: ByteArray): ParsedObjectTable {
        val r = MapBinReader(data)
        val count = r.int()
        require(count >= 0) { "ObjectTable 条目数非法: $count" }
        val out = ArrayList<String>(count)
        val offsets = IntArray(count)
        repeat(count) { i ->
            val strLen = r.int()
            require(strLen >= 0 && r.remaining >= strLen + 4) {
                "ObjectTable 字符串截断: len=$strLen rem=${r.remaining}"
            }
            val bytes = r.bytes(strLen)
            offsets[i] = r.int() // resource offset (-1 for category folder)
            out += String(bytes, StandardCharsets.ISO_8859_1)
        }

        val brokenTicks = IntArray(count)
        for (i in 0 until count) {
            val off = offsets[i]
            if (off < 0 || off + 4 > data.size) continue
            var pos = off
            val actionCount = readIntLE(data, pos)
            pos += 4
            if (actionCount <= 0 || actionCount > 1024) continue

            for (a in 0 until actionCount) {
                if (pos + 4 > data.size) break
                val actionNameLen = readIntLE(data, pos)
                pos += 4
                if (actionNameLen < 0 || pos + actionNameLen + 4 > data.size) break
                val isBroken = actionNameLen == 6 &&
                    equalsAsciiIgnoreCase(data, pos, "Broken")
                pos += actionNameLen

                val resNameLen = readIntLE(data, pos)
                pos += 4
                if (resNameLen < 0 || pos + resNameLen + 4 > data.size) break
                pos += resNameLen

                val frameCount = readIntLE(data, pos)
                pos += 4
                if (frameCount < 0 || pos + frameCount.toLong() * 8L > data.size) break

                if (isBroken && resNameLen > 0 && frameCount > 0) {
                    var sumTicks = 0
                    for (f in 0 until frameCount) {
                        val delay = readIntLE(data, pos + f * 8 + 4)
                        sumTicks += if (delay > 0) delay else 1
                    }
                    brokenTicks[i] = sumTicks
                    break
                }
                pos += frameCount * 8
            }
        }
        return ParsedObjectTable(out, brokenTicks)
    }

    private fun readIntLE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun equalsAsciiIgnoreCase(data: ByteArray, offset: Int, target: String): Boolean {
        for (i in target.indices) {
            val b = data[offset + i].toInt() and 0xFF
            val c1 = if (b in 'A'.code..'Z'.code) b + 32 else b
            val tc = target[i].code
            val c2 = if (tc in 'A'.code..'Z'.code) tc + 32 else tc
            if (c1 != c2) return false
        }
        return true
    }

    private fun load(): ParsedObjectTable {
        val data = DataResource.bytes(PATH)
        return parseTable(data).also { parsed ->
            val brokenCount = parsed.brokenTicksById.count { it > 0 }
            Logger.info("[Map] 载入 ObjectTable ${parsed.names.size} 条对象名（含 $brokenCount 条 Broken 动作时长）")
        }
    }
}
