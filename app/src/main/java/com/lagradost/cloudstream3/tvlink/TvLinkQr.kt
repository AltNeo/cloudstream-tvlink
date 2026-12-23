package com.lagradost.cloudstream3.tvlink

import android.graphics.Bitmap
import qrcode.QRCode

/** Black modules on an opaque white background with a quiet zone, regardless of app theme. */
internal object TvLinkQr {
    const val QUIET_MODULES = 4
    private const val BLACK = 0xFF000000.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()

    fun modules(value: String): List<BooleanArray> =
        QRCode.ofSquares().build(value).rawData.map { row -> BooleanArray(row.size) { row[it].dark } }

    /** Returns opaque ARGB pixels and the side length in pixels. */
    fun pixels(modules: List<BooleanArray>, scale: Int): Pair<IntArray, Int> {
        require(modules.isNotEmpty() && scale >= 1)
        val count = modules.size
        val side = (count + 2 * QUIET_MODULES) * scale
        val out = IntArray(side * side) { WHITE }
        for (row in 0 until count) {
            for (col in 0 until modules[row].size) {
                if (!modules[row][col]) continue
                val x0 = (col + QUIET_MODULES) * scale
                val y0 = (row + QUIET_MODULES) * scale
                for (y in y0 until y0 + scale) {
                    for (x in x0 until x0 + scale) out[y * side + x] = BLACK
                }
            }
        }
        return out to side
    }

    /** Whole pixels per module (quiet zone included) that fit a square of [availablePx]; at least 1. */
    fun scaleFor(moduleCount: Int, availablePx: Int): Int =
        (availablePx / (moduleCount + 2 * QUIET_MODULES)).coerceAtLeast(1)

    /** A 1:1 pixel bitmap at the largest whole-module scale that fits. Null if encoding fails. */
    fun bitmap(value: String, availablePx: Int): Bitmap? = runCatching {
        val modules = modules(value)
        val (pixels, side) = pixels(modules, scaleFor(modules.size, availablePx))
        Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
    }.getOrNull()
}
