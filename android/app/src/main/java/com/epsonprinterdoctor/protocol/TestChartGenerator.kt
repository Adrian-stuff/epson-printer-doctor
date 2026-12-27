package com.epsonprinterdoctor.protocol

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Generates high-precision diagnostic test charts as pure [RgbImage] canvases
 * (works identically on Android preview/printing and JVM unit tests).
 */
object TestChartGenerator {

    fun generate(kind: TestChartKind, width: Int, height: Int): RgbImage {
        return when (kind) {
            TestChartKind.CMYK_GRADIENT -> generateCmykGradientChart(width, height)
            TestChartKind.BORDERLESS_CALIBRATION -> generateBorderlessCalibrationChart(width, height)
            TestChartKind.BANDING_ALIGNMENT -> generateBandingAlignmentChart(width, height)
            TestChartKind.CUSTOM_IMAGE -> generateCmykGradientChart(width, height)
        }
    }

    /**
     * CMYK, RGB, and Grayscale smooth ramps + step wedges + high-frequency resolution bars.
     * Immediately reveals nozzle clogs, ink starvation, color casts, and droplet quality differences.
     */
    fun generateCmykGradientChart(width: Int, height: Int): RgbImage {
        val px = IntArray(width * height) { 0xFFFFFFFF.toInt() }
        val padX = (width * 0.04).roundToInt().coerceAtLeast(4)
        val padY = (height * 0.03).roundToInt().coerceAtLeast(4)
        val innerW = (width - padX * 2).coerceAtLeast(8)
        val innerH = (height - padY * 2).coerceAtLeast(8)

        // Border box
        drawRectOutline(px, width, height, padX / 2, padY / 2, width - padX, height - padY, 2, 0xFF222222.toInt())

        // 8 horizontal gradient ramps: Cyan, Magenta, Yellow, Black, Red, Green, Blue, Grayscale
        val rampColors = listOf(
            Triple(0, 255, 255),   // Cyan
            Triple(255, 0, 255),   // Magenta
            Triple(255, 255, 0),   // Yellow
            Triple(0, 0, 0),       // Black
            Triple(255, 0, 0),     // Red
            Triple(0, 180, 0),     // Green
            Triple(0, 0, 255),     // Blue
            Triple(30, 30, 30)     // Neutral Gray
        )

        val rampSectionH = (innerH * 0.62).roundToInt()
        val rowPitch = rampSectionH / rampColors.size
        val barH = (rowPitch * 0.72).roundToInt().coerceAtLeast(4)

        for ((idx, rgb) in rampColors.withIndex()) {
            val y0 = padY + idx * rowPitch
            for (y in y0 until min(height, y0 + barH)) {
                val rowOff = y * width
                for (x in padX until min(width, padX + innerW)) {
                    val t = (x - padX).toDouble() / (innerW - 1).coerceAtLeast(1)
                    val r = (255.0 * (1.0 - t) + rgb.first * t).roundToInt().coerceIn(0, 255)
                    val g = (255.0 * (1.0 - t) + rgb.second * t).roundToInt().coerceIn(0, 255)
                    val b = (255.0 * (1.0 - t) + rgb.third * t).roundToInt().coerceIn(0, 255)
                    px[rowOff + x] = packRgb(r, g, b)
                }
            }
        }

        // 10-step grayscale wedge + CMYK solid swatches
        val wedgeY = padY + rampSectionH + (innerH * 0.03).roundToInt()
        val wedgeH = (innerH * 0.12).roundToInt().coerceAtLeast(8)
        val steps = 10
        val stepW = innerW / steps
        for (s in 0 until steps) {
            val lum = (255.0 * (1.0 - s.toDouble() / (steps - 1))).roundToInt().coerceIn(0, 255)
            val col = packRgb(lum, lum, lum)
            fillRect(px, width, height, padX + s * stepW, wedgeY, stepW - 2, wedgeH, col)
            drawRectOutline(px, width, height, padX + s * stepW, wedgeY, stepW - 2, wedgeH, 1, 0xFF444444.toInt())
        }

        // Bottom resolution & micro-line test strip (1px, 2px, 3px, 4px vertical & horizontal bars)
        val resY = wedgeY + wedgeH + (innerH * 0.04).roundToInt()
        val resH = (padY + innerH - resY).coerceAtLeast(8)
        val blockW = innerW / 4
        val pitches = intArrayOf(2, 4, 6, 8)
        val blockColors = intArrayOf(
            0xFF000000.toInt(),
            0xFF00A9E0.toInt(),
            0xFFD6248A.toInt(),
            0xFFE6B800.toInt()
        )
        for (b in 0 until 4) {
            val bx = padX + b * blockW
            val p = pitches[b]
            val c = blockColors[b]
            for (y in resY until min(height, resY + resH)) {
                val rowOff = y * width
                val inBottomHalf = (y - resY) > resH / 2
                for (x in bx until min(width, bx + blockW - 4)) {
                    val on = if (inBottomHalf) {
                        ((y - resY) % p) < (p / 2)
                    } else {
                        ((x - bx) % p) < (p / 2)
                    }
                    if (on) px[rowOff + x] = c
                }
            }
        }

        return RgbImage(width, height, px)
    }

    /**
     * Full-bleed borderless & margin calibration frame:
     * Colored edge bleed strips right to pixel 0 / width-1, inner millimeter-style tick marks,
     * corner alignment crosshairs, and a centered circular registration bullseye.
     */
    fun generateBorderlessCalibrationChart(width: Int, height: Int): RgbImage {
        val px = IntArray(width * height) { 0xFFFFFFFF.toInt() }
        val edge = (min(width, height) * 0.035).roundToInt().coerceAtLeast(6)

        // Full-bleed 4-color perimeter frame (verifies zero white margins on all 4 edges!)
        fillRect(px, width, height, 0, 0, width, edge, 0xFF00A9E0.toInt())                      // Top = Cyan
        fillRect(px, width, height, 0, height - edge, width, edge, 0xFFD6248A.toInt())         // Bottom = Magenta
        fillRect(px, width, height, 0, edge, edge, height - edge * 2, 0xFFF5C400.toInt())      // Left = Yellow
        fillRect(px, width, height, width - edge, edge, edge, height - edge * 2, 0xFF1A1A1A.toInt()) // Right = Black

        // Secondary inner calibration rings (3 inset boxes at 1x, 2x, 3x edge thickness)
        for (step in 1..3) {
            val inset = edge * (step + 1)
            if (width > inset * 2 + 8 && height > inset * 2 + 8) {
                val col = when (step) {
                    1 -> 0xFFC0392B.toInt()
                    2 -> 0xFF1E8449.toInt()
                    else -> 0xFF0F4C81.toInt()
                }
                drawRectOutline(px, width, height, inset, inset, width - inset * 2, height - inset * 2, 2, col)
            }
        }

        // Ruler ticks along all 4 edges
        val tickStepX = (width / 20).coerceAtLeast(8)
        for (x in 0 until width step tickStepX) {
            val major = (x / tickStepX) % 5 == 0
            val len = if (major) edge * 2 else edge + edge / 2
            fillRect(px, width, height, x, 0, 2, len, 0xFF000000.toInt())
            fillRect(px, width, height, x, height - len, 2, len, 0xFF000000.toInt())
        }
        val tickStepY = (height / 24).coerceAtLeast(8)
        for (y in 0 until height step tickStepY) {
            val major = (y / tickStepY) % 5 == 0
            val len = if (major) edge * 2 else edge + edge / 2
            fillRect(px, width, height, 0, y, len, 2, 0xFF000000.toInt())
            fillRect(px, width, height, width - len, y, len, 2, 0xFF000000.toInt())
        }

        // Diagonal corner-to-corner hairline cross
        val cx = width / 2.0
        val cy = height / 2.0
        val maxR = min(width, height) * 0.28
        for (y in edge * 4 until (height - edge * 4)) {
            val rowOff = y * width
            for (x in edge * 4 until (width - edge * 4)) {
                val dx = x - cx
                val dy = y - cy
                val d = hypot(dx, dy)
                if (abs(dx) < 1.5 || abs(dy) < 1.5) {
                    px[rowOff + x] = 0xFF333333.toInt()
                } else if (d < maxR) {
                    val ring = (d / (maxR / 6.0)).toInt()
                    val onCircle = abs(d - (ring + 1) * (maxR / 6.0)) < 1.8
                    if (onCircle) {
                        px[rowOff + x] = when (ring % 4) {
                            0 -> 0xFF000000.toInt()
                            1 -> 0xFF00A9E0.toInt()
                            2 -> 0xFFD6248A.toInt()
                            else -> 0xFFE6B800.toInt()
                        }
                    }
                }
            }
        }

        return RgbImage(width, height, px)
    }

    /**
     * Banding & Bi-Directional Alignment diagnostic grid:
     * Dense solid CMYK patches (reveals horizontal pass banding), vertical vernier alignment lines
     * (reveals bi-di head skew), and fine checkerboard patches.
     */
    fun generateBandingAlignmentChart(width: Int, height: Int): RgbImage {
        val px = IntArray(width * height) { 0xFFFFFFFF.toInt() }
        val padX = (width * 0.05).roundToInt().coerceAtLeast(4)
        val padY = (height * 0.04).roundToInt().coerceAtLeast(4)
        val innerW = (width - padX * 2).coerceAtLeast(16)
        val innerH = (height - padY * 2).coerceAtLeast(16)

        // Top 45%: Tall solid CMYK + 50% Gray banding bars (horizontal banding shows up instantly)
        val bandH = (innerH * 0.44).roundToInt()
        val colors = intArrayOf(
            0xFF000000.toInt(),
            0xFF777777.toInt(),
            0xFF00A9E0.toInt(),
            0xFFD6248A.toInt(),
            0xFFF5C400.toInt()
        )
        val colW = innerW / colors.size
        for ((i, c) in colors.withIndex()) {
            fillRect(px, width, height, padX + i * colW + 2, padY, colW - 6, bandH, c)
        }

        // Middle 28%: Bi-directional vertical alignment vernier lines (shifted top vs bottom halves)
        val alignY = padY + bandH + (innerH * 0.05).roundToInt()
        val alignH = (innerH * 0.25).roundToInt().coerceAtLeast(16)
        val halfH = alignH / 2
        val lineStep = (innerW / 24).coerceAtLeast(6)
        for (i in 0 until 24) {
            val xTop = padX + i * lineStep + lineStep / 2
            val shift = (i % 5) - 2 // -2, -1, 0, +1, +2 px vernier test
            fillRect(px, width, height, xTop, alignY, 2, halfH - 2, 0xFF000000.toInt())
            fillRect(px, width, height, xTop + shift, alignY + halfH + 2, 2, halfH - 2, 0xFF0F4C81.toInt())
        }
        // Horizontal separator rule
        fillRect(px, width, height, padX, alignY + halfH - 1, innerW, 2, 0xFFC0392B.toInt())

        // Bottom 22%: Fine checkerboard & crosshatch registration grid
        val gridY = alignY + alignH + (innerH * 0.04).roundToInt()
        val gridH = (padY + innerH - gridY).coerceAtLeast(12)
        val cell = (min(width, height) / 60).coerceAtLeast(3)
        for (y in gridY until min(height, gridY + gridH)) {
            val rowOff = y * width
            val gy = (y - gridY) / cell
            for (x in padX until min(width, padX + innerW)) {
                val gx = (x - padX) / cell
                if ((gx + gy) % 2 == 0) {
                    px[rowOff + x] = 0xFF222222.toInt()
                }
            }
        }

        return RgbImage(width, height, px)
    }

    private fun packRgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun fillRect(px: IntArray, w: Int, h: Int, x0: Int, y0: Int, rw: Int, rh: Int, color: Int) {
        val sx = x0.coerceIn(0, w)
        val sy = y0.coerceIn(0, h)
        val ex = (x0 + rw).coerceIn(0, w)
        val ey = (y0 + rh).coerceIn(0, h)
        for (y in sy until ey) {
            val off = y * w
            for (x in sx until ex) px[off + x] = color
        }
    }

    private fun drawRectOutline(
        px: IntArray, w: Int, h: Int, x0: Int, y0: Int, rw: Int, rh: Int, thickness: Int, color: Int
    ) {
        fillRect(px, w, h, x0, y0, rw, thickness, color)
        fillRect(px, w, h, x0, y0 + rh - thickness, rw, thickness, color)
        fillRect(px, w, h, x0, y0, thickness, rh, color)
        fillRect(px, w, h, x0 + rw - thickness, y0, thickness, rh, color)
    }
}
