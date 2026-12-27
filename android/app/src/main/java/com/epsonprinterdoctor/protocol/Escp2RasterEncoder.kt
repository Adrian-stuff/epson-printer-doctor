package com.epsonprinterdoctor.protocol

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.LocalDateTime
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Print quality presets with exact Epson ESC/P-2 resolution (`ESC ( D`),
 * unit scaling (`ESC ( U`), print method (`ESC ( m`), and droplet size (`ESC ( e`).
 */
enum class PrintQuality(
    val label: String,
    val hDpi: Int,
    val vDpi: Int,
    val methodId: Int,
    val dotSizeId: Int,
    val economyFast: Boolean,
    val defaultDirection: PrintDirection
) {
    DRAFT(
        label = "Draft (360×120)",
        hDpi = 360,
        vDpi = 120,
        methodId = 0x11, // fast_eco
        dotSizeId = 0x10, // economy
        economyFast = true,
        defaultDirection = PrintDirection.BIDIRECTIONAL
    ),
    NORMAL(
        label = "Normal (360×180)",
        hDpi = 360,
        vDpi = 180,
        methodId = 0x21, // normal
        dotSizeId = 0x11, // VSD1 2-bit
        economyFast = false,
        defaultDirection = PrintDirection.BIDIRECTIONAL
    ),
    HIGH(
        label = "High (360×360)",
        hDpi = 360,
        vDpi = 360,
        methodId = 0x12, // fine
        dotSizeId = 0x12, // VSD2 2-bit
        economyFast = false,
        defaultDirection = PrintDirection.AUTO
    ),
    BEST(
        label = "Best Photo (720×360)",
        hDpi = 720,
        vDpi = 360,
        methodId = 0x13, // super fine
        dotSizeId = 0x13, // VSD3 2-bit
        economyFast = false,
        defaultDirection = PrintDirection.UNIDIRECTIONAL
    )
}

enum class PaperSize(
    val label: String,
    val widthMm: Double,
    val heightMm: Double,
    val miCode: Int
) {
    A4("A4 (210×297 mm)", 210.0, 297.0, 0),
    LETTER("Letter (8.5×11 in)", 215.9, 279.4, 1),
    PHOTO_4X6("4×6 Photo (102×152 mm)", 101.6, 152.4, 10),
    PHOTO_5X7("5×7 Photo (127×178 mm)", 127.0, 177.8, 11),
    A5("A5 (148×210 mm)", 148.0, 210.0, 3),
    LEGAL("Legal (8.5×14 in)", 215.9, 355.6, 2)
}

enum class MediaType(val label: String, val miCode: Int) {
    PLAIN("Plain Paper", 0x00),
    MATTE("Matte / Inkjet", 0x01),
    GLOSSY("Glossy Photo", 0x02)
}

enum class PrintDirection(val label: String, val escUByte: Int) {
    AUTO("Auto", 0x02),
    BIDIRECTIONAL("Bi-directional (Fast)", 0x00),
    UNIDIRECTIONAL("Uni-directional (Sharp)", 0x01)
}

enum class ImageScaleMode(val label: String) {
    FIT("Fit"),
    FILL("Fill / Crop"),
    STRETCH("Stretch")
}

enum class BorderlessExpansion(val label: String, val bleedMm: Double) {
    MIN("Min (1.5 mm)", 1.5),
    STANDARD("Standard (3.0 mm)", 3.0),
    MAX("Max (5.0 mm)", 5.0)
}

enum class TestChartKind(val label: String) {
    CUSTOM_IMAGE("Custom Image"),
    CMYK_GRADIENT("CMYK Gradients & Swatches"),
    BORDERLESS_CALIBRATION("Borderless & Margin Frame"),
    BANDING_ALIGNMENT("Banding & Alignment Grid")
}

data class PrintJobSettings(
    val quality: PrintQuality = PrintQuality.NORMAL,
    val paperSize: PaperSize = PaperSize.A4,
    val mediaType: MediaType = MediaType.PLAIN,
    val borderless: Boolean = false,
    val borderlessExpansion: BorderlessExpansion = BorderlessExpansion.STANDARD,
    val monochrome: Boolean = false,
    val direction: PrintDirection = PrintDirection.AUTO,
    val quietMode: Boolean = false,
    val scaleMode: ImageScaleMode = ImageScaleMode.FIT,
    val marginMm: Double = 6.0
)

/**
 * Raw ARGB pixel grid independent of Android `Bitmap` so rasterization, dithering,
 * borderless bleed math, and RLE compression are 100% unit-testable on the JVM.
 */
class RgbImage(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        require(argb.size == width * height) { "argb size mismatch" }
    }

    fun getPixel(x: Int, y: Int): Int = argb[y * width + x]
}

/**
 * Complete Epson ESC/P-2 raster image encoder supporting:
 *  - 4 quality levels (Draft 360×120 → Best Photo 720×360 with VSD0..VSD3 droplets)
 *  - Borderless printing (`US 00 02` + `FP 0xFFB0` + negative/bleed page format `ESC ( c` / `ESC ( S`)
 *  - Paper sizes (`MI` + `ESC ( C` / `ESC ( S`), media types, bi-di / uni-di (`ESC U`), quiet mode (`US 05`)
 *  - CMYK separation with GCR/UCR + 4-level (2-bit) Floyd–Steinberg error-diffusion dithering
 *  - Epson PackBits RLE compression (`ESC i` with `c=0x01`, `b=0x02`)
 */
object Escp2RasterEncoder {
    private const val BASE_UNIT = 1440
    private const val RASTER_BASE = 14400
    private const val BAND_HEIGHT = 48

    // ESC i channel codes (from epson_escp2/epson_decode.py)
    private const val CH_BLACK = 0x00
    private const val CH_MAGENTA = 0x01
    private const val CH_CYAN = 0x02
    private const val CH_YELLOW = 0x04

    /**
     * Compute target pixel dimensions (at print DPI) for the printable region.
     * Width is always rounded to a multiple of 4 pixels (1 byte at 2-bit depth).
     */
    fun computeTargetSize(settings: PrintJobSettings): Pair<Int, Int> {
        val hDpi = settings.quality.hDpi
        val vDpi = settings.quality.vDpi
        val printWidthMm = if (settings.borderless) {
            settings.paperSize.widthMm + settings.borderlessExpansion.bleedMm * 2.0
        } else {
            (settings.paperSize.widthMm - settings.marginMm * 2.0).coerceAtLeast(20.0)
        }
        val printHeightMm = if (settings.borderless) {
            settings.paperSize.heightMm + settings.borderlessExpansion.bleedMm * 2.0
        } else {
            (settings.paperSize.heightMm - settings.marginMm * 2.0).coerceAtLeast(20.0)
        }
        val wPx = ((printWidthMm / 25.4) * hDpi).roundToInt().let { ((it + 3) / 4) * 4 }.coerceAtLeast(8)
        val hPx = ((printHeightMm / 25.4) * vDpi).roundToInt().coerceAtLeast(8)
        return wPx to hPx
    }

    /**
     * Scale/crop [source] into a white canvas of [targetW] x [targetH] respecting [scaleMode]
     * and accounting for non-square printer pixels (`hDpi != vDpi`, e.g. 360×120 or 720×360).
     */
    fun resampleToCanvas(
        source: RgbImage,
        targetW: Int,
        targetH: Int,
        hDpi: Int,
        vDpi: Int,
        scaleMode: ImageScaleMode
    ): RgbImage {
        val out = IntArray(targetW * targetH) { 0xFFFFFFFF.toInt() }
        // Physical dimensions of the target canvas in inches
        val canvasWIn = targetW.toDouble() / hDpi
        val canvasHIn = targetH.toDouble() / vDpi
        val srcAspect = source.width.toDouble() / source.height.toDouble()
        val canvasAspect = canvasWIn / canvasHIn

        val dstW: Int
        val dstH: Int
        var cropX = 0.0
        var cropY = 0.0
        var cropW = source.width.toDouble()
        var cropH = source.height.toDouble()

        when (scaleMode) {
            ImageScaleMode.STRETCH -> {
                dstW = targetW
                dstH = targetH
            }
            ImageScaleMode.FIT -> {
                if (srcAspect >= canvasAspect) {
                    dstW = targetW
                    val physH = canvasWIn / srcAspect
                    dstH = (physH * vDpi).roundToInt().coerceIn(1, targetH)
                } else {
                    dstH = targetH
                    val physW = canvasHIn * srcAspect
                    dstW = (physW * hDpi).roundToInt().coerceIn(1, targetW)
                }
            }
            ImageScaleMode.FILL -> {
                dstW = targetW
                dstH = targetH
                if (srcAspect > canvasAspect) {
                    cropW = source.height.toDouble() * canvasAspect
                    cropX = (source.width - cropW) / 2.0
                } else {
                    cropH = source.width.toDouble() / canvasAspect
                    cropY = (source.height - cropH) / 2.0
                }
            }
        }

        val offX = (targetW - dstW) / 2
        val offY = (targetH - dstH) / 2

        for (y in 0 until dstH) {
            val sy = (cropY + (y + 0.5) * cropH / dstH).toInt().coerceIn(0, source.height - 1)
            val dstRow = (offY + y) * targetW
            for (x in 0 until dstW) {
                val sx = (cropX + (x + 0.5) * cropW / dstW).toInt().coerceIn(0, source.width - 1)
                out[dstRow + offX + x] = source.getPixel(sx, sy)
            }
        }
        return RgbImage(targetW, targetH, out)
    }

    /**
     * Encode [source] into a complete, ready-to-print ESC/P-2 byte array using [settings].
     * Delegates to [encodeImageToStream] (streaming band-by-band with <1 MB working memory).
     */
    fun encodeImage(
        source: RgbImage,
        settings: PrintJobSettings,
        now: LocalDateTime = LocalDateTime.now(),
        alreadyResampled: Boolean = false
    ): ByteArray {
        val out = ByteArrayOutputStream(65536)
        encodeImageToStream(
            source = source,
            settings = settings,
            out = out,
            now = now,
            alreadyResampled = alreadyResampled
        )
        return out.toByteArray()
    }

    /**
     * Stream-encode [source] directly into [out] band-by-band (48 rows at a time).
     *
     * Peak working memory is ~500 KB even for A4/Legal Best Photo (720×360 DPI, 25M+ pixels),
     * avoiding full-page ARGB/FloatArray allocations that previously caused OutOfMemoryError on Android.
     */
    fun encodeImageToStream(
        source: RgbImage,
        settings: PrintJobSettings,
        out: OutputStream,
        now: LocalDateTime = LocalDateTime.now(),
        alreadyResampled: Boolean = false,
        onProgress: ((percent: Int) -> Unit)? = null
    ) {
        val hDpi = settings.quality.hDpi
        val vDpi = settings.quality.vDpi
        val pUnit = BASE_UNIT / vDpi // Page & Vertical unit divisor (1440 / vDpi)
        val vUnit = BASE_UNIT / vDpi
        val hUnit = BASE_UNIT / hDpi

        val (targetW, targetH) = computeTargetSize(settings)

        // Compute direct source -> target mapping without allocating a full targetW x targetH RgbImage
        val directCopy = alreadyResampled && source.width == targetW && source.height == targetH
        val dstW: Int
        val dstH: Int
        var cropX = 0.0
        var cropY = 0.0
        var cropW = source.width.toDouble()
        var cropH = source.height.toDouble()

        if (directCopy) {
            dstW = targetW
            dstH = targetH
        } else {
            val canvasWIn = targetW.toDouble() / hDpi
            val canvasHIn = targetH.toDouble() / vDpi
            val srcAspect = source.width.toDouble() / source.height.toDouble()
            val canvasAspect = canvasWIn / canvasHIn
            when (settings.scaleMode) {
                ImageScaleMode.STRETCH -> {
                    dstW = targetW
                    dstH = targetH
                }
                ImageScaleMode.FIT -> {
                    if (srcAspect >= canvasAspect) {
                        dstW = targetW
                        dstH = ((canvasWIn / srcAspect) * vDpi).roundToInt().coerceIn(1, targetH)
                    } else {
                        dstH = targetH
                        dstW = ((canvasHIn * srcAspect) * hDpi).roundToInt().coerceIn(1, targetW)
                    }
                }
                ImageScaleMode.FILL -> {
                    dstW = targetW
                    dstH = targetH
                    if (srcAspect > canvasAspect) {
                        cropW = source.height.toDouble() * canvasAspect
                        cropX = (source.width - cropW) / 2.0
                    } else {
                        cropH = source.width.toDouble() / canvasAspect
                        cropY = (source.height - cropH) / 2.0
                    }
                }
            }
        }
        val offX = (targetW - dstW) / 2
        val offY = (targetH - dstH) / 2

        // Precompute horizontal source lookup table (~24 KB max)
        val sxTable = IntArray(dstW) { dx ->
            if (directCopy) dx
            else (cropX + (dx + 0.5) * cropW / dstW).toInt().coerceIn(0, source.width - 1)
        }

        // 1. Remote Mode Job Setup (TI, JS, PM, DP, SN, MI, US, FP, PP)
        out.write(Escp2Commands.EXIT_PACKET_MODE)
        out.write(Escp2Commands.ENTER_REMOTE_MODE)
        out.write(Escp2Commands.setTimer(now))
        out.write(Escp2Commands.remoteCmd("JS", byteArrayOf(0x00, 0x00, 0x00, 0x00)))
        out.write(Escp2Commands.remoteCmd("PM", byteArrayOf(0x00, 0x00)))
        out.write(Escp2Commands.remoteCmd("DP", byteArrayOf(0x00, 0x00))) // Simplex
        out.write(Escp2Commands.remoteCmd("SN", byteArrayOf(0x00)))       // Paper feed setup
        // MI: 00 01 <mediaType> <paperSize>
        out.write(
            Escp2Commands.remoteCmd(
                "MI",
                byteArrayOf(0x00, 0x01, settings.mediaType.miCode.toByte(), settings.paperSize.miCode.toByte())
            )
        )
        // US 00: Bottom margin (00=Standard, 02=Borderless)
        out.write(
            Escp2Commands.remoteCmd(
                "US",
                byteArrayOf(0x00, 0x00, if (settings.borderless) 0x02 else 0x00)
            )
        )
        // US 04: Economy mode (00=Fast, 01=Normal)
        out.write(
            Escp2Commands.remoteCmd(
                "US",
                byteArrayOf(0x00, 0x04, if (settings.quality.economyFast) 0x00 else 0x01)
            )
        )
        // US 05: Load / Quiet mode (00=Fast Default, 01=Silent/Quiet)
        out.write(
            Escp2Commands.remoteCmd(
                "US",
                byteArrayOf(0x00, 0x05, if (settings.quietMode) 0x01 else 0x00)
            )
        )
        // FP: Horizontal print position (0x0000 = Standard, 0xFFB0 = Borderless overspray)
        out.write(
            Escp2Commands.remoteCmd(
                "FP",
                if (settings.borderless) {
                    byteArrayOf(0x00, 0xB0.toByte(), 0xFF.toByte())
                } else {
                    byteArrayOf(0x00, 0x00, 0x00)
                }
            )
        )
        // PP: Paper path Auto Select
        out.write(Escp2Commands.remoteCmd("PP", byteArrayOf(0x00, 0x01, 0xFE.toByte())))
        out.write(Escp2Commands.EXIT_REMOTE_MODE)

        // 2. ESC/P-2 Graphics Setup
        out.write(byteArrayOf(0x1B, '('.code.toByte(), 'G'.code.toByte(), 0x01, 0x00, 0x01))
        out.write(
            byteArrayOf(
                0x1B, '('.code.toByte(), 'U'.code.toByte(), 0x05, 0x00,
                pUnit.toByte(), vUnit.toByte(), hUnit.toByte(),
                (BASE_UNIT and 0xFF).toByte(), ((BASE_UNIT ushr 8) and 0xFF).toByte()
            )
        )
        out.write(byteArrayOf(0x1B, 'U'.code.toByte(), settings.direction.escUByte.toByte()))
        out.write(byteArrayOf(0x1B, '('.code.toByte(), 'i'.code.toByte(), 0x01, 0x00, 0x00))

        val pageWidthP = ((settings.paperSize.widthMm / 25.4) * vDpi).roundToInt()
        val pageHeightP = ((settings.paperSize.heightMm / 25.4) * vDpi).roundToInt()
        val bleedP = if (settings.borderless) {
            ((settings.borderlessExpansion.bleedMm / 25.4) * vDpi).roundToInt()
        } else 0
        val marginP = if (settings.borderless) 0 else ((settings.marginMm / 25.4) * vDpi).roundToInt()
        val marginH = if (settings.borderless) 0 else ((settings.marginMm / 25.4) * hDpi).roundToInt()

        // ESC ( C: Set page length (4-byte LE)
        out.write(byteArrayOf(0x1B, '('.code.toByte(), 'C'.code.toByte(), 0x04, 0x00))
        writeLe32(out, pageHeightP)

        // ESC ( c: Extended page format (top, bottom in P units)
        val topMarginP = if (settings.borderless) -bleedP else marginP
        val bottomMarginP = if (settings.borderless) pageHeightP + bleedP else pageHeightP - marginP
        out.write(byteArrayOf(0x1B, '('.code.toByte(), 'c'.code.toByte(), 0x08, 0x00))
        writeLe32(out, topMarginP)
        writeLe32(out, bottomMarginP)

        // ESC ( S: Paper size (width, height in P units)
        out.write(byteArrayOf(0x1B, '('.code.toByte(), 'S'.code.toByte(), 0x08, 0x00))
        writeLe32(out, if (settings.borderless) pageWidthP + bleedP * 2 else pageWidthP)
        writeLe32(out, if (settings.borderless) pageHeightP + bleedP * 2 else pageHeightP)

        // ESC ( K: Color / Monochrome mode
        if (settings.monochrome) {
            out.write(byteArrayOf(0x1B, '('.code.toByte(), 'K'.code.toByte(), 0x02, 0x00, 0x00, 0x01))
        } else {
            out.write(byteArrayOf(0x1B, '('.code.toByte(), 'K'.code.toByte(), 0x02, 0x00, 0x00, 0x02))
        }

        // ESC ( D: Raster resolution (r=14400, v=14400/vDpi, h=14400/hDpi)
        val vDiv = RASTER_BASE / vDpi
        val hDiv = RASTER_BASE / hDpi
        out.write(
            byteArrayOf(
                0x1B, '('.code.toByte(), 'D'.code.toByte(), 0x04, 0x00,
                (RASTER_BASE and 0xFF).toByte(), ((RASTER_BASE ushr 8) and 0xFF).toByte(),
                vDiv.toByte(), hDiv.toByte()
            )
        )
        out.write(byteArrayOf(0x1B, '('.code.toByte(), 'm'.code.toByte(), 0x01, 0x00, settings.quality.methodId.toByte()))
        out.write(byteArrayOf(0x1B, '('.code.toByte(), 'e'.code.toByte(), 0x02, 0x00, 0x00, settings.quality.dotSizeId.toByte()))

        // 3. Streaming Band-by-Band 2-bit Floyd-Steinberg Dithering + PackBits RLE
        val channelCodes = if (settings.monochrome) {
            intArrayOf(CH_BLACK)
        } else {
            intArrayOf(CH_BLACK, CH_CYAN, CH_MAGENTA, CH_YELLOW)
        }
        val numCh = channelCodes.size
        val bytesPerRow = (targetW + 3) / 4
        val bandBufs = Array(numCh) { ByteArray(BAND_HEIGHT * bytesPerRow) }
        val errCur = Array(numCh) { FloatArray(targetW) }
        val errNext = Array(numCh) { FloatArray(targetW) }
        val bandHasInk = BooleanArray(numCh)

        val srcArgb = source.argb
        val srcW = source.width
        val srcH = source.height
        val mono = settings.monochrome
        var pendingAdvanceY = marginP
        var lastReportedPct = -1

        val escV = byteArrayOf(0x1B, '('.code.toByte(), 'v'.code.toByte(), 0x04, 0x00)
        val escDollar = byteArrayOf(
            0x1B, '('.code.toByte(), '$'.code.toByte(), 0x04, 0x00,
            (marginH and 0xFF).toByte(),
            ((marginH ushr 8) and 0xFF).toByte(),
            ((marginH ushr 16) and 0xFF).toByte(),
            ((marginH ushr 24) and 0xFF).toByte()
        )
        val escIHeader = ByteArray(9)
        escIHeader[0] = 0x1B
        escIHeader[1] = 'i'.code.toByte()
        escIHeader[3] = 0x01 // RLE compression
        escIHeader[4] = 0x02 // 2 bits/pixel
        escIHeader[5] = (bytesPerRow and 0xFF).toByte()
        escIHeader[6] = ((bytesPerRow ushr 8) and 0xFF).toByte()

        var yStart = 0
        while (yStart < targetH) {
            val bandH = min(BAND_HEIGHT, targetH - yStart)
            val bandByteLen = bandH * bytesPerRow
            for (ch in 0 until numCh) {
                bandBufs[ch].fill(0, 0, bandByteLen)
                bandHasInk[ch] = false
            }

            for (ry in 0 until bandH) {
                val y = yStart + ry
                val inY = y >= offY && y < offY + dstH
                val srcRowOff = if (inY) {
                    val sy = if (directCopy) y
                    else (cropY + (y - offY + 0.5) * cropH / dstH).toInt().coerceIn(0, srcH - 1)
                    sy * srcW
                } else -1

                val outRow = ry * bytesPerRow
                val kCur = errCur[0]
                val kNext = errNext[0]
                val kBand = bandBufs[0]

                if (mono) {
                    var kHas = false
                    for (x in 0 until targetW) {
                        val baseK = if (inY && x >= offX && x < offX + dstW) {
                            val p = srcArgb[srcRowOff + sxTable[x - offX]]
                            val r = (p ushr 16) and 0xFF
                            val g = (p ushr 8) and 0xFF
                            val b = p and 0xFF
                            1.0f - (0.299f * r + 0.587f * g + 0.114f * b) / 255.0f
                        } else 0f

                        val oldVal = (baseK + kCur[x]).coerceIn(0f, 1f)
                        val level = (oldVal * 3.0f).roundToInt().coerceIn(0, 3)
                        if (level != 0) {
                            val byteIdx = outRow + (x ushr 2)
                            val shift = 6 - ((x and 3) shl 1)
                            kBand[byteIdx] = (kBand[byteIdx].toInt() or (level shl shift)).toByte()
                            kHas = true
                        }
                        val err = oldVal - (level / 3.0f)
                        if (err != 0f) {
                            if (x + 1 < targetW) kCur[x + 1] += err * (7f / 16f)
                            if (x > 0) kNext[x - 1] += err * (3f / 16f)
                            kNext[x] += err * (5f / 16f)
                            if (x + 1 < targetW) kNext[x + 1] += err * (1f / 16f)
                        }
                    }
                    if (kHas) bandHasInk[0] = true
                } else {
                    val cCur = errCur[1]; val cNext = errNext[1]; val cBand = bandBufs[1]
                    val mCur = errCur[2]; val mNext = errNext[2]; val mBand = bandBufs[2]
                    val yCur = errCur[3]; val yNext = errNext[3]; val yBand = bandBufs[3]
                    var kHas = false; var cHas = false; var mHas = false; var yHas = false

                    for (x in 0 until targetW) {
                        var baseK = 0f; var baseC = 0f; var baseM = 0f; var baseY = 0f
                        if (inY && x >= offX && x < offX + dstW) {
                            val p = srcArgb[srcRowOff + sxTable[x - offX]]
                            val r = ((p ushr 16) and 0xFF) * (1f / 255f)
                            val g = ((p ushr 8) and 0xFF) * (1f / 255f)
                            val b = (p and 0xFF) * (1f / 255f)
                            val cRaw = 1f - r
                            val mRaw = 1f - g
                            val yRaw = 1f - b
                            val kMin = min(cRaw, min(mRaw, yRaw))
                            val kGcr = kMin * 0.85f
                            val denom = 1f - kGcr
                            if (denom > 0.001f) {
                                val invD = 1f / denom
                                baseC = ((cRaw - kGcr) * invD).coerceIn(0f, 1f)
                                baseM = ((mRaw - kGcr) * invD).coerceIn(0f, 1f)
                                baseY = ((yRaw - kGcr) * invD).coerceIn(0f, 1f)
                            }
                            baseK = kMin.coerceIn(0f, 1f)
                        }

                        val byteIdx = outRow + (x ushr 2)
                        val shift = 6 - ((x and 3) shl 1)

                        // Black
                        val kv = (baseK + kCur[x]).coerceIn(0f, 1f)
                        val kl = (kv * 3f + 0.5f).toInt().coerceIn(0, 3)
                        if (kl != 0) {
                            kBand[byteIdx] = (kBand[byteIdx].toInt() or (kl shl shift)).toByte()
                            kHas = true
                        }
                        val ke = kv - (kl * (1f / 3f))
                        if (ke != 0f) {
                            if (x + 1 < targetW) kCur[x + 1] += ke * (7f / 16f)
                            if (x > 0) kNext[x - 1] += ke * (3f / 16f)
                            kNext[x] += ke * (5f / 16f)
                            if (x + 1 < targetW) kNext[x + 1] += ke * (1f / 16f)
                        }

                        // Cyan
                        val cv = (baseC + cCur[x]).coerceIn(0f, 1f)
                        val cl = (cv * 3f + 0.5f).toInt().coerceIn(0, 3)
                        if (cl != 0) {
                            cBand[byteIdx] = (cBand[byteIdx].toInt() or (cl shl shift)).toByte()
                            cHas = true
                        }
                        val ce = cv - (cl * (1f / 3f))
                        if (ce != 0f) {
                            if (x + 1 < targetW) cCur[x + 1] += ce * (7f / 16f)
                            if (x > 0) cNext[x - 1] += ce * (3f / 16f)
                            cNext[x] += ce * (5f / 16f)
                            if (x + 1 < targetW) cNext[x + 1] += ce * (1f / 16f)
                        }

                        // Magenta
                        val mv = (baseM + mCur[x]).coerceIn(0f, 1f)
                        val ml = (mv * 3f + 0.5f).toInt().coerceIn(0, 3)
                        if (ml != 0) {
                            mBand[byteIdx] = (mBand[byteIdx].toInt() or (ml shl shift)).toByte()
                            mHas = true
                        }
                        val me = mv - (ml * (1f / 3f))
                        if (me != 0f) {
                            if (x + 1 < targetW) mCur[x + 1] += me * (7f / 16f)
                            if (x > 0) mNext[x - 1] += me * (3f / 16f)
                            mNext[x] += me * (5f / 16f)
                            if (x + 1 < targetW) mNext[x + 1] += me * (1f / 16f)
                        }

                        // Yellow
                        val yv = (baseY + yCur[x]).coerceIn(0f, 1f)
                        val yl = (yv * 3f + 0.5f).toInt().coerceIn(0, 3)
                        if (yl != 0) {
                            yBand[byteIdx] = (yBand[byteIdx].toInt() or (yl shl shift)).toByte()
                            yHas = true
                        }
                        val ye = yv - (yl * (1f / 3f))
                        if (ye != 0f) {
                            if (x + 1 < targetW) yCur[x + 1] += ye * (7f / 16f)
                            if (x > 0) yNext[x - 1] += ye * (3f / 16f)
                            yNext[x] += ye * (5f / 16f)
                            if (x + 1 < targetW) yNext[x + 1] += ye * (1f / 16f)
                        }
                    }
                    if (kHas) bandHasInk[0] = true
                    if (cHas) bandHasInk[1] = true
                    if (mHas) bandHasInk[2] = true
                    if (yHas) bandHasInk[3] = true
                }

                // Rotate error buffers for next scanline
                for (ch in 0 until numCh) {
                    val tmp = errCur[ch]
                    errCur[ch] = errNext[ch]
                    errNext[ch] = tmp
                    errNext[ch].fill(0f)
                }
            }

            // Emit active channels in this band directly to stream
            var anyInk = false
            for (ch in 0 until numCh) {
                if (bandHasInk[ch]) {
                    anyInk = true
                    break
                }
            }
            if (anyInk) {
                if (pendingAdvanceY > 0) {
                    out.write(escV)
                    writeLe32(out, pendingAdvanceY)
                    pendingAdvanceY = 0
                }
                escIHeader[7] = (bandH and 0xFF).toByte()
                escIHeader[8] = ((bandH ushr 8) and 0xFF).toByte()
                for (ch in 0 until numCh) {
                    if (!bandHasInk[ch]) continue
                    out.write(escDollar)
                    escIHeader[2] = channelCodes[ch].toByte()
                    out.write(escIHeader)
                    rleEncodeTo(bandBufs[ch], bandByteLen, out)
                }
            }

            pendingAdvanceY += bandH
            yStart += bandH

            if (onProgress != null) {
                val pct = ((yStart * 100L) / targetH).toInt().coerceIn(0, 100)
                if (pct - lastReportedPct >= 5 || pct == 100) {
                    lastReportedPct = pct
                    onProgress(pct)
                }
            }
        }

        // 5. Eject Page & Clean Job Termination
        out.write(byteArrayOf('\r'.code.toByte(), 0x0C)) // CR + FF
        out.write(Escp2Commands.INITIALIZE_PRINTER)
        out.write(Escp2Commands.REMOTE_MODE)
        out.write(Escp2Commands.LOAD_DEFAULTS)
        out.write(Escp2Commands.EXIT_REMOTE_MODE)
        out.write(Escp2Commands.INITIALIZE_PRINTER)
        out.write(Escp2Commands.REMOTE_MODE)
        out.write(Escp2Commands.LOAD_DEFAULTS)
        out.write(Escp2Commands.JOB_END)
        out.write(Escp2Commands.EXIT_REMOTE_MODE)
        out.flush()
    }

    /**
     * Epson PackBits Run-Length Encoding (`tri_attr.rle_encode` parity).
     *  - Run of 2..129 identical bytes -> `[257 - runLen, byte]`
     *  - Literal run of 1..128 bytes   -> `[litLen - 1, b0, b1, ...]`
     */
    fun rleEncode(data: ByteArray, length: Int = data.size): ByteArray {
        val out = ByteArrayOutputStream(length)
        rleEncodeTo(data, length, out)
        return out.toByteArray()
    }

    fun rleEncodeTo(data: ByteArray, length: Int, out: OutputStream) {
        var i = 0
        while (i < length) {
            val cur = data[i]
            var run = 1
            while (i + run < length && data[i + run] == cur && run < 129) {
                run++
            }
            if (run >= 2) {
                out.write(257 - run)
                out.write(cur.toInt() and 0xFF)
                i += run
            } else {
                val start = i
                while (i < length && i - start < 128) {
                    if (i + 1 < length && data[i] == data[i + 1]) break
                    i++
                }
                val litLen = i - start
                if (litLen > 0) {
                    out.write(litLen - 1)
                    out.write(data, start, litLen)
                }
            }
        }
    }

    private fun writeLe32(out: OutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }
}
