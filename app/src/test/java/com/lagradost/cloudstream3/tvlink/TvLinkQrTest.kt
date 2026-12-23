package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkQrTest {
    private val invite = "cstvlink://pair?h=192.0.2.14&p=46910&kid=${"03".repeat(16)}" +
        "&psk=${"07".repeat(32)}&exp=2000&n=Living%20Room%20TV"
    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    @Test
    fun pixels_are_opaque_black_modules_on_white_with_quiet_zone() {
        val modules = TvLinkQr.modules(invite)
        val scale = 3
        val (pixels, side) = TvLinkQr.pixels(modules, scale)
        assertEquals((modules.size + 2 * TvLinkQr.QUIET_MODULES) * scale, side)
        // Only pure opaque black and white; no alpha, no theme colour.
        assertTrue(pixels.all { it == black || it == white })
        assertTrue(pixels.any { it == black })
        // Quiet zone: every pixel within 4 modules of each edge is white.
        val margin = TvLinkQr.QUIET_MODULES * scale
        for (y in 0 until side) for (x in 0 until side) {
            if (x < margin || y < margin || x >= side - margin || y >= side - margin) {
                assertEquals(white, pixels[y * side + x])
            }
        }
        // Each dark module renders as black, each light module as white.
        for (r in modules.indices) for (c in modules[r].indices) {
            val px = pixels[((r + TvLinkQr.QUIET_MODULES) * scale) * side + (c + TvLinkQr.QUIET_MODULES) * scale]
            assertEquals(if (modules[r][c]) black else white, px)
        }
    }

    @Test
    fun finder_pattern_corner_is_dark() {
        val modules = TvLinkQr.modules(invite)
        assertTrue(modules[0][0])
        assertTrue(modules[0][modules.size - 1])
        assertTrue(modules[modules.size - 1][0])
    }

    @Test
    fun scale_is_whole_pixels_that_fit_the_box_including_quiet_zone() {
        val count = TvLinkQr.modules(invite).size
        // 476dp box at 2x density is 952px.
        val scale = TvLinkQr.scaleFor(count, 952)
        val side = (count + 2 * TvLinkQr.QUIET_MODULES) * scale
        assertTrue(side <= 952)
        assertTrue(side + (count + 2 * TvLinkQr.QUIET_MODULES) > 952) // the next scale would not fit
        assertEquals(1, TvLinkQr.scaleFor(count, 10))
    }
}
