package bnbemu.client.assets

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.utils.Disposable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor

/**
 * 原版 `CA.exe` 点阵像素字体 `.fft`（`CFontMan::LoadFont` / `sub_7690B0`）的纯 Kotlin 解码器。
 *
 * 文件格式（Little-Endian）：
 * - 32 字节文件头（8 个 uint32）：
 *   `[0]` magic (`0xFFFF0000`)、`[1]` reserved、`[2]` glyphCount（通常 65535，按 UTF-16 code unit 索引）、
 *   `[3]` width（12）、`[4]` height（12）、`[5]` lineHeight（Gulim=10, Uni=12）、
 *   `[6]` bytesPerRow（2）、`[7]` normalBitmapBytes（`ceil(width * height / 8)` = 18）。
 * - 主体字模表（slot 0）：`glyphCount * (1 + normalBitmapBytes)` 字节，每项首字节为 `advanceWidth`，后接 MSB-first 1-bit 位图。
 * - 描边字模表（slot 1）：尺寸 `(width + 2) x (height + 2)`，`outlineBitmapBytes = ceil(ow * oh / 8)`（25），
 *   共 `glyphCount * (1 + outlineBitmapBytes)` 字节，绘制时相对主体左上角偏移 `(-1, -1)`。
 */
class FftFontData(
    val glyphCount: Int,
    val glyphWidth: Int,
    val glyphHeight: Int,
    val lineHeight: Int,
    val normalBitmapBytes: Int,
    val outlineWidth: Int,
    val outlineHeight: Int,
    val outlineBitmapBytes: Int,
    private val raw: ByteArray,
    private val normalTableOffset: Int,
    private val outlineTableOffset: Int,
) {
    private val normalStride: Int = normalBitmapBytes + 1
    private val outlineStride: Int = outlineBitmapBytes + 1

    /** 对齐 `CA.exe sub_768C80`：空格/控制字符返回 `glyphWidth / 2`，其余查主体表首字节。 */
    fun advanceWidth(ch: Char): Int {
        val code = ch.code
        if (code == 0 || code == 10 || code == 13 || code == 32) {
            return glyphWidth / 2
        }
        if (code >= glyphCount) return glyphWidth / 2
        val adv = raw[normalTableOffset + code * normalStride].toInt() and 0xFF
        return if (adv > 0) adv else glyphWidth / 2
    }

    fun measureWidth(text: String): Int {
        var total = 0
        for (i in text.indices) {
            total += advanceWidth(text[i])
        }
        return total
    }

    fun hasNormalPixel(ch: Char, x: Int, y: Int): Boolean {
        val code = ch.code
        if (code >= glyphCount || x < 0 || x >= glyphWidth || y < 0 || y >= glyphHeight) return false
        val bitIdx = y * glyphWidth + x
        val b = raw[normalTableOffset + code * normalStride + 1 + (bitIdx ushr 3)].toInt() and 0xFF
        return ((b ushr (7 - (bitIdx and 7))) and 1) != 0
    }

    fun hasOutlinePixel(ch: Char, x: Int, y: Int): Boolean {
        val code = ch.code
        if (code >= glyphCount || x < 0 || x >= outlineWidth || y < 0 || y >= outlineHeight) return false
        val bitIdx = y * outlineWidth + x
        val b = raw[outlineTableOffset + code * outlineStride + 1 + (bitIdx ushr 3)].toInt() and 0xFF
        return ((b ushr (7 - (bitIdx and 7))) and 1) != 0
    }

    companion object {
        private const val HEADER_SIZE = 32

        fun load(file: File): FftFontData? {
            if (!file.isFile) return null
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
            return parse(bytes)
        }

        fun parse(bytes: ByteArray): FftFontData? {
            if (bytes.size < HEADER_SIZE) return null
            val buf = ByteBuffer.wrap(bytes, 0, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.int // magic (0xFFFF0000)
            buf.int // reserved
            val glyphCount = buf.int
            val width = buf.int
            val height = buf.int
            val lineHeight = buf.int
            buf.int // bytesPerRow
            val normalBitmapBytes = buf.int

            if (glyphCount <= 0 || width <= 0 || height <= 0 || normalBitmapBytes <= 0) return null
            val expectedNormalBits = (width * height + 7) / 8
            if (normalBitmapBytes < expectedNormalBits) return null

            val outlineW = width + 2
            val outlineH = height + 2
            val outlineBitmapBytes = (outlineW * outlineH + 7) / 8

            val normalTableSize = glyphCount.toLong() * (normalBitmapBytes + 1)
            val outlineTableSize = glyphCount.toLong() * (outlineBitmapBytes + 1)
            val totalRequired = HEADER_SIZE.toLong() + normalTableSize + outlineTableSize
            if (bytes.size.toLong() < totalRequired) return null

            val normalOffset = HEADER_SIZE
            val outlineOffset = HEADER_SIZE + normalTableSize.toInt()
            return FftFontData(
                glyphCount = glyphCount,
                glyphWidth = width,
                glyphHeight = height,
                lineHeight = lineHeight,
                normalBitmapBytes = normalBitmapBytes,
                outlineWidth = outlineW,
                outlineHeight = outlineH,
                outlineBitmapBytes = outlineBitmapBytes,
                raw = bytes,
                normalTableOffset = normalOffset,
                outlineTableOffset = outlineOffset,
            )
        }

        /**
         * 定位原版角色名字使用的 `CxUniGulim.fft`（`CA.exe CFontMan fontFamily=1`），
         * 缺失时回退到 `CxUni.fft`。
         */
        fun resolveDefaultNameFontFile(): File? {
            val roots = listOf(File("resource/other"), File("../resource/other"))
            val names = listOf("CxUniGulim.fft", "CxUni.fft")
            for (root in roots) {
                for (name in names) {
                    val f = File(root, name)
                    if (f.isFile) return f
                }
            }
            return null
        }
    }
}

/**
 * 基于 [FftFontData] 的 LibGDX 像素字体渲染器（适配 Y-Down 正交相机）。
 *
 * - 将常用可打印 ASCII（`32..126`）的主体与描边字模预打包到单张 `Nearest` 过滤纹理图集，
 *   实现零插值、零模糊的原版点阵显示且单次 `SpriteBatch` 批处理提交；
 * - 遇到非 ASCII 字符（如中文/韩文）时按需懒加载单字符纹理并缓存，在 [dispose] 时统一释放。
 */
class NexonPixelFontRenderer(
    val fontData: FftFontData,
) : Disposable {

    private class GlyphEntry(
        val normal: TextureRegion,
        val outline: TextureRegion,
        val advance: Int,
        val ownsTextures: Boolean,
    )

    private val asciiAtlasTexture: Texture
    private val glyphCache = HashMap<Char, GlyphEntry>(128)

    init {
        val cellSize = maxOf(fontData.outlineWidth, fontData.outlineHeight).coerceAtLeast(16)
        val asciiCount = ASCII_END - ASCII_START + 1 // 95
        // 每个 ASCII 字符占 2 个格（主体 + 描边）共 190 格；16x16 网格（256 格）足够放下
        val cols = 16
        val rows = ((asciiCount * 2) + cols - 1) / cols
        val atlasW = nextPow2(cols * cellSize)
        val atlasH = nextPow2(rows * cellSize)

        val pm = Pixmap(atlasW, atlasH, Pixmap.Format.RGBA8888)
        pm.setBlending(Pixmap.Blending.None)
        pm.setColor(0f, 0f, 0f, 0f)
        pm.fill()

        val normSlots = ArrayList<Triple<Char, Int, Int>>(asciiCount)
        val outSlots = ArrayList<Triple<Char, Int, Int>>(asciiCount)
        var slotIdx = 0
        for (code in ASCII_START..ASCII_END) {
            val ch = code.toChar()
            val nx = (slotIdx % cols) * cellSize
            val ny = (slotIdx / cols) * cellSize
            blitNormalGlyph(pm, ch, nx, ny)
            normSlots += Triple(ch, nx, ny)
            slotIdx++

            val ox = (slotIdx % cols) * cellSize
            val oy = (slotIdx / cols) * cellSize
            blitOutlineGlyph(pm, ch, ox, oy)
            outSlots += Triple(ch, ox, oy)
            slotIdx++
        }

        asciiAtlasTexture = Texture(pm).apply {
            setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
        }
        pm.dispose()

        for (i in 0 until asciiCount) {
            val (ch, nx, ny) = normSlots[i]
            val (_, ox, oy) = outSlots[i]
            val normRegion = TextureRegion(asciiAtlasTexture, nx, ny, fontData.glyphWidth, fontData.glyphHeight).apply {
                flip(false, true)
            }
            val outRegion = TextureRegion(asciiAtlasTexture, ox, oy, fontData.outlineWidth, fontData.outlineHeight).apply {
                flip(false, true)
            }
            glyphCache[ch] = GlyphEntry(
                normal = normRegion,
                outline = outRegion,
                advance = fontData.advanceWidth(ch),
                ownsTextures = false,
            )
        }
    }

    fun measureWidth(text: String): Int = fontData.measureWidth(text)

    /**
     * 对齐 `CA.exe sub_76A630` (`style = 2`)：
     * 先在 `(x - 1, y - 1)` 整串绘制 1px 描边字模（`outlineColor`），
     * 再在 `(x, y)` 整串绘制主体字模（`textColor`），确保相邻字符描边不会遮挡前一个字符的主体笔画。
     */
    fun drawOutlined(
        batch: SpriteBatch,
        text: String,
        x: Float,
        y: Float,
        textColor: Color,
        outlineColor: Color = Color.BLACK,
    ) {
        if (text.isEmpty()) return
        val startX = floor(x)
        val startY = floor(y)
        val outW = fontData.outlineWidth.toFloat()
        val outH = fontData.outlineHeight.toFloat()
        val normW = fontData.glyphWidth.toFloat()
        val normH = fontData.glyphHeight.toFloat()

        // Pass 1: 1px 黑色像素描边（整串先画）
        batch.setColor(outlineColor)
        var cursorX = startX
        for (i in text.indices) {
            val ch = text[i]
            val entry = glyphFor(ch)
            if (ch != ' ') {
                batch.draw(entry.outline, cursorX - 1f, startY - 1f, outW, outH)
            }
            cursorX += entry.advance
        }

        // Pass 2: 主体字模（整串后画）
        batch.setColor(textColor)
        cursorX = startX
        for (i in text.indices) {
            val ch = text[i]
            val entry = glyphFor(ch)
            if (ch != ' ') {
                batch.draw(entry.normal, cursorX, startY, normW, normH)
            }
            cursorX += entry.advance
        }

        batch.setColor(Color.WHITE)
    }

    private fun glyphFor(ch: Char): GlyphEntry {
        glyphCache[ch]?.let { return it }
        val ow = fontData.outlineWidth
        val oh = fontData.outlineHeight
        val nw = fontData.glyphWidth
        val nh = fontData.glyphHeight

        val normPm = Pixmap(nw, nh, Pixmap.Format.RGBA8888).apply {
            setBlending(Pixmap.Blending.None)
            setColor(0f, 0f, 0f, 0f)
            fill()
        }
        blitNormalGlyph(normPm, ch, 0, 0)
        val normTex = Texture(normPm).apply {
            setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
        }
        normPm.dispose()

        val outPm = Pixmap(ow, oh, Pixmap.Format.RGBA8888).apply {
            setBlending(Pixmap.Blending.None)
            setColor(0f, 0f, 0f, 0f)
            fill()
        }
        blitOutlineGlyph(outPm, ch, 0, 0)
        val outTex = Texture(outPm).apply {
            setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
        }
        outPm.dispose()

        val entry = GlyphEntry(
            normal = TextureRegion(normTex).apply { flip(false, true) },
            outline = TextureRegion(outTex).apply { flip(false, true) },
            advance = fontData.advanceWidth(ch),
            ownsTextures = true,
        )
        glyphCache[ch] = entry
        return entry
    }

    private fun blitNormalGlyph(pm: Pixmap, ch: Char, dstX: Int, dstY: Int) {
        for (y in 0 until fontData.glyphHeight) {
            for (x in 0 until fontData.glyphWidth) {
                if (fontData.hasNormalPixel(ch, x, y)) {
                    pm.drawPixel(dstX + x, dstY + y, WHITE_RGBA)
                }
            }
        }
    }

    private fun blitOutlineGlyph(pm: Pixmap, ch: Char, dstX: Int, dstY: Int) {
        for (y in 0 until fontData.outlineHeight) {
            for (x in 0 until fontData.outlineWidth) {
                if (fontData.hasOutlinePixel(ch, x, y)) {
                    pm.drawPixel(dstX + x, dstY + y, WHITE_RGBA)
                }
            }
        }
    }

    override fun dispose() {
        asciiAtlasTexture.dispose()
        for (entry in glyphCache.values) {
            if (entry.ownsTextures) {
                entry.normal.texture.dispose()
                entry.outline.texture.dispose()
            }
        }
        glyphCache.clear()
    }

    companion object {
        private const val ASCII_START = 32
        private const val ASCII_END = 126
        private const val WHITE_RGBA = -1 // 0xFFFFFFFF

        private fun nextPow2(v: Int): Int {
            var p = 1
            while (p < v) p = p shl 1
            return p
        }

        fun loadDefault(): NexonPixelFontRenderer? {
            val file = FftFontData.resolveDefaultNameFontFile() ?: return null
            val data = FftFontData.load(file) ?: return null
            return NexonPixelFontRenderer(data)
        }
    }
}
