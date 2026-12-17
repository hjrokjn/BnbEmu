package bnbemu.client.assets

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NexonFftFontTest {

    @Test
    fun loadsCxUniGulimAndDecodesBot2Glyphs() {
        val file = FftFontData.resolveDefaultNameFontFile()
        assertNotNull(file, "CxUniGulim.fft / CxUni.fft should exist under resource/other/")
        val font = FftFontData.load(file!!)
        assertNotNull(font, "Failed to parse ${file.path}")
        font!!

        assertEquals(65535, font.glyphCount)
        assertEquals(12, font.glyphWidth)
        assertEquals(12, font.glyphHeight)
        assertEquals(14, font.outlineWidth)
        assertEquals(14, font.outlineHeight)

        // CxUniGulim.fft 中半角字符宽 6px，"Bot2" 总宽 24px
        if (file.name.equals("CxUniGulim.fft", ignoreCase = true)) {
            assertEquals(6, font.advanceWidth('B'))
            assertEquals(6, font.advanceWidth('o'))
            assertEquals(6, font.advanceWidth('t'))
            assertEquals(6, font.advanceWidth('2'))
            assertEquals(24, font.measureWidth("Bot2"))
        } else {
            assertTrue(font.measureWidth("Bot2") > 0)
        }

        // 空格与全角字符宽度
        assertEquals(6, font.advanceWidth(' '))
        assertEquals(12, font.advanceWidth('泡'))

        // 验证 "Bot2" 每个字符主体与描边均非空，且每个主体像素的上下左右 4-邻域都被主体或描边闭合覆盖
        val dirs = arrayOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)
        for (ch in "Bot2") {
            var normalCount = 0
            var outlineCount = 0
            for (y in 0 until font.glyphHeight) {
                for (x in 0 until font.glyphWidth) {
                    if (font.hasNormalPixel(ch, x, y)) {
                        normalCount++
                        for ((dx, dy) in dirs) {
                            val coveredByNormal = font.hasNormalPixel(ch, x + dx, y + dy)
                            val coveredByOutline = font.hasOutlinePixel(ch, x + 1 + dx, y + 1 + dy)
                            assertTrue(
                                coveredByNormal || coveredByOutline,
                                "Pixel ($x,$y) neighbor (${x + dx},${y + dy}) of '$ch' should be covered by glyph or outline",
                            )
                        }
                    }
                }
            }
            for (y in 0 until font.outlineHeight) {
                for (x in 0 until font.outlineWidth) {
                    if (font.hasOutlinePixel(ch, x, y)) outlineCount++
                }
            }
            assertTrue(normalCount > 0, "Normal glyph for '$ch' should not be empty")
            assertTrue(outlineCount > 0, "Outline glyph for '$ch' should not be empty")
        }
    }
}
