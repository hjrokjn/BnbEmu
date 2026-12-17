package bnbemu.client.assets

import java.io.File

data class DecodedFrame(
    val pivotX: Int,
    val pivotY: Int,
    /** 原版 `Shadow/Shadow.bin` 阴影帧索引（`-1` 表示无阴影，对应 CA.exe `CDataI16` 虚表 `+52`）。 */
    val shadowIndex: Int,
    val surfaceIndex: Int,
    val srcX: Int,
    val srcY: Int,
    val srcW: Int,
    val srcH: Int,
    val canvasW: Int,
    val canvasH: Int,
)

data class DecodedSurface(
    val width: Int,
    val height: Int,
    /** RGBA8888 字节数组（`width * height * 4` 字节，透明像素 alpha=0）。 */
    val rgba8888: ByteArray,
)

data class DecodedSpriteSheet(
    val frames: List<DecodedFrame>,
    val surfaces: List<DecodedSurface?>,
)

/**
 * 原版泡泡堂 `CDataI16`（version=2）`.bin` 精灵二进制解码器（对齐 `CA.exe` `sub_76CEA0` + `sub_76C210`）。
 *
 * 文件结构：
 * - Header (16B): `frameCount, version(=2), surfaceCount, reserved`
 * - SurfaceSizeTable (`surfaceCount * 8B`): 每张图集 `(height: i32, width: i32)`
 * - FrameTable (`frameCount * 48B`): 每帧 12 × i32（锚点、阴影帧索引、图集索引、裁剪矩形、画布尺寸）
 * - SurfaceData (`surfaceCount` 段): `dataLen: i32` + RLE 压缩像素流（24-bit BGR 或 16-bit RGB565）
 */
object BnbSpriteDecoder {

    fun decode(file: File): DecodedSpriteSheet = decode(file.readBytes(), file.path)

    fun decode(data: ByteArray, label: String = "<memory>"): DecodedSpriteSheet {
        require(data.size >= 16) { "Sprite '$label' truncated: len=${data.size}" }
        val frameCount = readIntLE(data, 0)
        val version = readIntLE(data, 4)
        val surfaceCount = readIntLE(data, 8)
        require(version == 2) { "Unsupported CDataI16 version=$version in '$label'" }
        require(frameCount >= 0 && surfaceCount >= 0) {
            "Invalid counts frameCount=$frameCount surfaceCount=$surfaceCount in '$label'"
        }

        var off = 16
        val surfaceDims = Array(surfaceCount) {
            val h = readIntLE(data, off)
            val w = readIntLE(data, off + 4)
            off += 8
            w to h
        }

        val frames = ArrayList<DecodedFrame>(frameCount)
        repeat(frameCount) {
            val pivotX = readIntLE(data, off)
            val pivotY = readIntLE(data, off + 4)
            val shadowIndex = readIntLE(data, off + 8)
            val surfIdx = readIntLE(data, off + 12)
            val left = readIntLE(data, off + 16)
            val top = readIntLE(data, off + 20)
            val right = readIntLE(data, off + 24)
            val bottom = readIntLE(data, off + 28)
            val canvasW = readIntLE(data, off + 32)
            val canvasH = readIntLE(data, off + 36)
            off += 48
            frames += DecodedFrame(
                pivotX = pivotX,
                pivotY = pivotY,
                shadowIndex = shadowIndex,
                surfaceIndex = surfIdx,
                srcX = left,
                srcY = top,
                srcW = (right - left).coerceAtLeast(0),
                srcH = (bottom - top).coerceAtLeast(0),
                canvasW = canvasW,
                canvasH = canvasH,
            )
        }

        val surfaces = ArrayList<DecodedSurface?>(surfaceCount)
        for (i in 0 until surfaceCount) {
            val (w, h) = surfaceDims[i]
            val dataLen = readIntLE(data, off)
            off += 4
            if (dataLen <= 0 || w <= 0 || h <= 0) {
                if (dataLen > 0) off += dataLen
                surfaces += null
                continue
            }
            val rgba = decodeRleSurface(data, off, dataLen, w, h, label, i)
            off += dataLen
            surfaces += DecodedSurface(width = w, height = h, rgba8888 = rgba)
        }

        return DecodedSpriteSheet(frames = frames, surfaces = surfaces)
    }

    private fun decodeRleSurface(
        data: ByteArray,
        start: Int,
        len: Int,
        width: Int,
        height: Int,
        label: String,
        surfaceIndex: Int,
    ): ByteArray {
        val out = ByteArray(width * height * 4)
        var p = start
        val end = start + len
        if (p >= end) return out

        val is24Bit = (data[p].toInt() and 0xC0) == 0xC0
        if (is24Bit) p++

        for (y in 0 until height) {
            var x = 0
            val rowBase = y * width * 4
            while (x < width && p < end) {
                val cmd = data[p++].toInt() and 0xFF
                when {
                    (cmd and 0x80) != 0 -> {
                        // 透明游程（out 默认已清零，直接跳过）
                        x += cmd and 0x3F
                    }
                    (cmd and 0x40) != 0 -> {
                        val count = cmd and 0x3F
                        val r: Byte
                        val g: Byte
                        val b: Byte
                        if (is24Bit) {
                            b = data[p]
                            g = data[p + 1]
                            r = data[p + 2]
                            p += 3
                        } else {
                            val px = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
                            p += 2
                            val rr = (px ushr 8) and 0xF8
                            val gg = (px ushr 3) and 0xFC
                            val bb = (px shl 3) and 0xF8
                            r = (rr + (rr ushr 5)).toByte()
                            g = (gg + (gg ushr 6)).toByte()
                            b = (bb + (bb ushr 5)).toByte()
                        }
                        var dst = rowBase + x * 4
                        val maxCount = count.coerceAtMost(width - x)
                        repeat(maxCount) {
                            out[dst] = r
                            out[dst + 1] = g
                            out[dst + 2] = b
                            out[dst + 3] = 0xFF.toByte()
                            dst += 4
                        }
                        x += count
                    }
                    else -> {
                        val count = cmd
                        var dst = rowBase + x * 4
                        for (k in 0 until count) {
                            val r: Byte
                            val g: Byte
                            val b: Byte
                            if (is24Bit) {
                                b = data[p]
                                g = data[p + 1]
                                r = data[p + 2]
                                p += 3
                            } else {
                                val px = (data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8)
                                p += 2
                                val rr = (px ushr 8) and 0xF8
                                val gg = (px ushr 3) and 0xFC
                                val bb = (px shl 3) and 0xF8
                                r = (rr + (rr ushr 5)).toByte()
                                g = (gg + (gg ushr 6)).toByte()
                                b = (bb + (bb ushr 5)).toByte()
                            }
                            if (x + k < width) {
                                out[dst] = r
                                out[dst + 1] = g
                                out[dst + 2] = b
                                out[dst + 3] = 0xFF.toByte()
                                dst += 4
                            }
                        }
                        x += count
                    }
                }
            }
            require(x == width) {
                "RLE row overflow/underflow in '$label' surface #$surfaceIndex row $y: x=$x != width=$width"
            }
        }
        return out
    }

    /**
     * 对角色 `LayerAdjust`（默认以红色为基准色相）进行保高光/保描边换色。
     * 基准红色 `(1, 0, 0)` 下保持原像素不变，黑边 `(0, 0, 0)` 与白色高光均自然保留。
     */
    fun recolorRedLayer(rgba8888: ByteArray, targetR: Float, targetG: Float, targetB: Float): ByteArray {
        val out = rgba8888.copyOf()
        var i = 0
        while (i < out.size) {
            val a = out[i + 3].toInt() and 0xFF
            if (a != 0) {
                val r = out[i].toInt() and 0xFF
                val g = out[i + 1].toInt() and 0xFF
                val b = out[i + 2].toInt() and 0xFF
                val white = minOf(g, b)
                val chroma = (r - white).coerceAtLeast(0)
                if (chroma > 0) {
                    out[i] = (white + (chroma * targetR).toInt()).coerceIn(0, 255).toByte()
                    out[i + 1] = (white + (chroma * targetG).toInt()).coerceIn(0, 255).toByte()
                    out[i + 2] = (white + (chroma * targetB).toInt()).coerceIn(0, 255).toByte()
                }
            }
            i += 4
        }
        return out
    }

    /**
     * 将原版 `Shadow/Shadow.bin` 的灰度暗化贴图转换为半透明黑色 RGBA8888：
     * - 透明像素保持 `alpha = 0`；
     * - 非透明灰度像素 `v ∈ [0..127]`（`0` 为最深阴影中心，`121` 为最外缘羽化）
     *   按原版暗化权重 `(128 - v) / 256` 映射为纯黑 + 柔和半透明 `alpha`（中心约 50%，外缘渐隐至约 2%）。
     */
    fun convertShadowMaskToAlpha(rgba8888: ByteArray): ByteArray {
        val out = ByteArray(rgba8888.size)
        var i = 0
        while (i < rgba8888.size) {
            val a = rgba8888[i + 3].toInt() and 0xFF
            if (a != 0) {
                val v = rgba8888[i].toInt() and 0xFF
                val alpha = (((128 - v).coerceIn(0, 128) * 255) / 256).coerceIn(0, 255)
                out[i] = 0
                out[i + 1] = 0
                out[i + 2] = 0
                out[i + 3] = alpha.toByte()
            }
            i += 4
        }
        return out
    }

    /**
     * 为单个帧生成 1px 外部轮廓纯白遮罩（尺寸 `(srcW + 2) × (srcH + 2)` RGBA8888），
     * 供渲染层通过 `batch.setColor(...)` 着色绘制场上道具的脉冲描边。
     * 仅对四邻域中存在不透明像素的透明像素置纯白，保证像素风边缘锐利且不与同图集相邻帧串色。
     */
    fun buildFrameOutlineRgba(surf: DecodedSurface, frame: DecodedFrame): ByteArray {
        val w = frame.srcW
        val h = frame.srcH
        val outW = w + 2
        val outH = h + 2
        val out = ByteArray(outW * outH * 4)
        if (w <= 0 || h <= 0) return out

        val src = surf.rgba8888
        val surfW = surf.width
        val surfH = surf.height

        fun isOpaque(lx: Int, ly: Int): Boolean {
            if (lx < 0 || lx >= w || ly < 0 || ly >= h) return false
            val sx = frame.srcX + lx
            val sy = frame.srcY + ly
            if (sx < 0 || sx >= surfW || sy < 0 || sy >= surfH) return false
            return (src[(sy * surfW + sx) * 4 + 3].toInt() and 0xFF) != 0
        }

        for (oy in 0 until outH) {
            val ly = oy - 1
            val rowBase = oy * outW * 4
            for (ox in 0 until outW) {
                val lx = ox - 1
                if (isOpaque(lx, ly)) continue
                if (isOpaque(lx - 1, ly) || isOpaque(lx + 1, ly) || isOpaque(lx, ly - 1) || isOpaque(lx, ly + 1)) {
                    val dst = rowBase + ox * 4
                    out[dst] = 0xFF.toByte()
                    out[dst + 1] = 0xFF.toByte()
                    out[dst + 2] = 0xFF.toByte()
                    out[dst + 3] = 0xFF.toByte()
                }
            }
        }
        return out
    }

    private fun readIntLE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)
}
