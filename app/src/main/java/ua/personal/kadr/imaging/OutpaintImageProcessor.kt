package ua.personal.kadr.imaging

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class PreparedInputs(
    val maskGray: ByteArray?,
    val width: Int,
    val height: Int,
    val previewBitmap: Bitmap
) {
    // Colab отримує лише PNG. Нативному рушію потрібен окремий масив RGB.
    val inputRgb: ByteArray by lazy(LazyThreadSafetyMode.NONE) {
        OutpaintImageProcessor.bitmapToRgb(previewBitmap)
    }
}

object OutpaintImageProcessor {

    private const val MAX_DECODE_SIDE = 4096

    fun loadOrientedBitmap(context: Context, uri: Uri): Bitmap {
        val decoded = try {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                val w = info.size.width
                val h = info.size.height
                val maxDim = max(w, h)
                if (maxDim > MAX_DECODE_SIDE) {
                    val scale = MAX_DECODE_SIDE.toFloat() / maxDim.toFloat()
                    decoder.setTargetSize(
                        max(1, (w * scale).roundToInt()),
                        max(1, (h * scale).roundToInt())
                    )
                }
            }
        } catch (_: Throwable) {
            loadOrientedBitmapLegacy(context, uri)
        }

        if (decoded.config == Bitmap.Config.ARGB_8888) return decoded
        val argb = decoded.copy(Bitmap.Config.ARGB_8888, false)
            ?: error("Не вдалося конвертувати зображення у ARGB_8888")
        if (argb !== decoded) decoded.recycle()
        return argb
    }

    private fun loadOrientedBitmapLegacy(context: Context, uri: Uri): Bitmap {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = context.contentResolver.openInputStream(uri)
            ?: error("Не вдалося відкрити зображення")
        boundsStream.use {
            BitmapFactory.decodeStream(it, null, boundsOpts)
        }
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
            error("Не вдалося прочитати розміри зображення")
        }

        var sample = 1
        val maxDim = max(boundsOpts.outWidth, boundsOpts.outHeight)
        while (maxDim / sample > MAX_DECODE_SIDE) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: error("Не вдалося декодувати зображення")

        val rotation = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                when (ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (_: Exception) {
            0f
        }

        if (rotation == 0f) return raw
        val m = Matrix().apply { postRotate(rotation) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    /**
     * Builds the exact RGB buffer (+ optional grayscale mask) for stable-diffusion.cpp.
     */
    fun prepareInputs(
        original: Bitmap,
        plan: GenerationPlan,
        useGreenBorder: Boolean,
        useMask: Boolean,
        maskOverlapPx: Int = 8,
        fluxFill: Boolean = false
    ): PreparedInputs {
        val w = plan.workWidth
        val h = plan.workHeight
        val canvasBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

        val dstRect = Rect(plan.innerX, plan.innerY, plan.innerX + plan.innerW, plan.innerY + plan.innerH)
        val srcRect = Rect(
            plan.origCropX,
            plan.origCropY,
            plan.origCropX + plan.origCropW,
            plan.origCropY + plan.origCropH
        )

        if (fluxFill) {
            // Воркер замінює всі пікселі під маскою. Не кодуємо в PNG зайве розмите віддзеркалення.
            canvas.drawBitmap(original, srcRect, dstRect, paint)
        } else if (useGreenBorder) {
            // Pure #00FF00 expected by fal/flux-2-klein-4B-outpaint-lora
            canvas.drawColor(Color.rgb(0, 255, 0))
            canvas.drawBitmap(original, srcRect, dstRect, paint)
        } else {
            // Edge-clamped / mirrored + softened background avoids sharp seams for SD1.5 / FLUX.3
            canvas.drawBitmap(original, srcRect, dstRect, paint)
            fillEdgeMirrorAndBlur(canvasBmp, dstRect)
            canvas.drawBitmap(original, srcRect, dstRect, paint)
        }

        val mask = if (useMask) {
            buildOutpaintMask(w, h, dstRect, overlapPx = maskOverlapPx)
        } else {
            null
        }
        return PreparedInputs(mask, w, h, canvasBmp)
    }

    fun rgbToBitmap(rgb: ByteArray, width: Int, height: Int): Bitmap {
        val pixels = IntArray(width * height)
        var si = 0
        for (i in pixels.indices) {
            val r = rgb[si++].toInt() and 0xFF
            val g = rgb[si++].toInt() and 0xFF
            val b = rgb[si++].toInt() and 0xFF
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    fun bitmapToRgb(bmp: Bitmap): ByteArray {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = ByteArray(w * h * 3)
        var di = 0
        for (p in pixels) {
            out[di++] = ((p shr 16) and 0xFF).toByte()
            out[di++] = ((p shr 8) and 0xFF).toByte()
            out[di++] = (p and 0xFF).toByte()
        }
        return out
    }

    /**
     * Composites the crisp original bitmap back inside the generated canvas with feathered
     * alpha transition and optional mild seam exposure/color matching.
     */
    fun compositeResult(
        original: Bitmap,
        generatedWork: Bitmap,
        plan: GenerationPlan,
        featherPxWork: Int,
        colorMatch: Boolean,
        keepOriginalFullRes: Boolean,
        maskOverlapPxWork: Int = 0
    ): Bitmap {
        if (!plan.isCropped) {
            return compositeFullCanvas(
                original = original,
                generatedWork = generatedWork,
                plan = plan,
                featherPxWork = featherPxWork,
                colorMatch = colorMatch,
                keepOriginalFullRes = keepOriginalFullRes,
                maskOverlapPxWork = maskOverlapPxWork
            )
        }

        val fullRes = keepOriginalFullRes && plan.fullOutWidth <= 5120 && plan.fullOutHeight <= 5120
        val outScale: Float = if (fullRes) {
            1f
        } else {
            val cropOutRatio = max(
                plan.workWidth.toFloat() / max(1, plan.cropW).toFloat(),
                plan.workHeight.toFloat() / max(1, plan.cropH).toFloat()
            ).coerceAtMost(1f)
            cropOutRatio
        }

        val outW = max(1, (plan.fullOutWidth * outScale).roundToInt())
        val outH = max(1, (plan.fullOutHeight * outScale).roundToInt())
        val outInnerX = (plan.fullInnerX * outScale).roundToInt().coerceIn(0, outW - 1)
        val outInnerY = (plan.fullInnerY * outScale).roundToInt().coerceIn(0, outH - 1)
        val outInnerW = max(1, (plan.fullInnerW * outScale).roundToInt()).coerceAtMost(outW - outInnerX)
        val outInnerH = max(1, (plan.fullInnerH * outScale).roundToInt()).coerceAtMost(outH - outInnerY)

        val outCropX = (plan.cropX * outScale).roundToInt().coerceIn(0, outW - 1)
        val outCropY = (plan.cropY * outScale).roundToInt().coerceIn(0, outH - 1)
        val outCropW = max(1, (plan.cropW * outScale).roundToInt()).coerceAtMost(outW - outCropX)
        val outCropH = max(1, (plan.cropH * outScale).roundToInt()).coerceAtMost(outH - outCropY)

        val cropInnerX = (outInnerX - outCropX).coerceAtLeast(0)
        val cropInnerY = (outInnerY - outCropY).coerceAtLeast(0)
        val cropInnerRight = (outInnerX + outInnerW - outCropX).coerceIn(cropInnerX + 1, outCropW)
        val cropInnerBottom = (outInnerY + outInnerH - outCropY).coerceIn(cropInnerY + 1, outCropH)
        val cropInnerW = cropInnerRight - cropInnerX
        val cropInnerH = cropInnerBottom - cropInnerY

        val origCropBmp = Bitmap.createBitmap(
            original,
            plan.origCropX.coerceIn(0, original.width - 1),
            plan.origCropY.coerceIn(0, original.height - 1),
            plan.origCropW.coerceIn(1, original.width - plan.origCropX.coerceIn(0, original.width - 1)),
            plan.origCropH.coerceIn(1, original.height - plan.origCropY.coerceIn(0, original.height - 1))
        )

        val cropPlan = GenerationPlan(
            workWidth = plan.workWidth,
            workHeight = plan.workHeight,
            innerX = plan.innerX,
            innerY = plan.innerY,
            innerW = plan.innerW,
            innerH = plan.innerH,
            fullOutWidth = outCropW,
            fullOutHeight = outCropH,
            fullInnerX = cropInnerX,
            fullInnerY = cropInnerY,
            fullInnerW = cropInnerW,
            fullInnerH = cropInnerH,
            scaleFromOrigToWork = plan.scaleFromOrigToWork
        )
        val cropComposited = compositeFullCanvas(
            original = origCropBmp,
            generatedWork = generatedWork,
            plan = cropPlan,
            featherPxWork = featherPxWork,
            colorMatch = colorMatch,
            keepOriginalFullRes = true,
            maskOverlapPxWork = maskOverlapPxWork
        )
        if (origCropBmp !== original) origCropBmp.recycle()

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(
            original,
            Rect(0, 0, original.width, original.height),
            Rect(outInnerX, outInnerY, outInnerX + outInnerW, outInnerY + outInnerH),
            paint
        )
        canvas.drawBitmap(
            cropComposited,
            Rect(0, 0, cropComposited.width, cropComposited.height),
            Rect(outCropX, outCropY, outCropX + outCropW, outCropY + outCropH),
            paint
        )
        cropComposited.recycle()
        return out
    }

    private fun compositeFullCanvas(
        original: Bitmap,
        generatedWork: Bitmap,
        plan: GenerationPlan,
        featherPxWork: Int,
        colorMatch: Boolean,
        keepOriginalFullRes: Boolean,
        maskOverlapPxWork: Int = 0
    ): Bitmap {
        val outW: Int
        val outH: Int
        val ix: Int
        val iy: Int
        val iw: Int
        val ih: Int

        if (keepOriginalFullRes && plan.fullOutWidth <= 5120 && plan.fullOutHeight <= 5120) {
            outW = plan.fullOutWidth
            outH = plan.fullOutHeight
            ix = plan.fullInnerX
            iy = plan.fullInnerY
            iw = plan.fullInnerW
            ih = plan.fullInnerH
        } else {
            outW = plan.workWidth
            outH = plan.workHeight
            ix = plan.innerX
            iy = plan.innerY
            iw = plan.innerW
            ih = plan.innerH
        }

        val scaleFactor = outW.toFloat() / max(1, plan.workWidth).toFloat()
        val feather = (featherPxWork * scaleFactor).roundToInt().coerceIn(0, min(iw, ih) / 4)

        val genScaled = if (generatedWork.width != outW || generatedWork.height != outH) {
            Bitmap.createScaledBitmap(generatedWork, outW, outH, true)
        } else {
            generatedWork.copy(Bitmap.Config.ARGB_8888, true)
        }

        val origScaled = if (original.width != iw || original.height != ih) {
            Bitmap.createScaledBitmap(original, iw, ih, true)
        } else {
            original
        }

        val genPixels = IntArray(outW * outH)
        genScaled.getPixels(genPixels, 0, outW, 0, 0, outW, outH)

        val origPixels = IntArray(iw * ih)
        origScaled.getPixels(origPixels, 0, iw, 0, 0, iw, ih)

        // Per-edge smooth local color/exposure matching (C1 continuous through feather zone)
        // Eliminates directional tint seams (e.g. warm sky vs cooler generated sky) without
        // shifting opposite borders or inside the original photo.
        val hasLeftPad = ix > 0
        val hasTopPad = iy > 0
        val hasRightPad = (ix + iw) < outW
        val hasBotPad = (iy + ih) < outH
        val inset = if (colorMatch) (2f * scaleFactor).roundToInt().coerceIn(0, min(iw, ih) / 16) else 0

        if (colorMatch && (hasLeftPad || hasRightPad || hasTopPad || hasBotPad)) {
            val maxShift = 16f
            val outlierThreshold = 40
            val trimRadius = 12
            val overlapScaled = (maskOverlapPxWork.coerceAtLeast(0) * scaleFactor).roundToInt()
            val safetyMargin = if (overlapScaled > 0) max(2, (4f * scaleFactor).roundToInt()) else 0
            val sampleBand = max(4, (8f * scaleFactor).roundToInt())

            val xPadStart = if (hasLeftPad) (overlapScaled + safetyMargin).coerceAtMost(iw / 3) else 0
            val xPadEnd = if (hasRightPad) (iw - (overlapScaled + safetyMargin).coerceAtMost(iw / 3)).coerceAtLeast(xPadStart) else iw
            val sampleX0 = if (xPadStart < xPadEnd) xPadStart else 0
            val sampleX1 = if (xPadStart < xPadEnd) xPadEnd else iw

            val yPadStart = if (hasTopPad) (overlapScaled + safetyMargin).coerceAtMost(ih / 3) else 0
            val yPadEnd = if (hasBotPad) (ih - (overlapScaled + safetyMargin).coerceAtMost(ih / 3)).coerceAtLeast(yPadStart) else ih
            val sampleY0 = if (yPadStart < yPadEnd) yPadStart else 0
            val sampleY1 = if (yPadStart < yPadEnd) yPadEnd else ih

            val histR = IntArray(511)
            val histG = IntArray(511)
            val histB = IntArray(511)

            fun histogramTrimmedMean(hist: IntArray, count: Int): Float {
                var acc = 0
                val mid = count / 2
                var median = 0
                for (i in hist.indices) {
                    acc += hist[i]
                    if (acc > mid) {
                        median = i - 255
                        break
                    }
                }
                val lo = (median - trimRadius + 255).coerceIn(0, 510)
                val hi = (median + trimRadius + 255).coerceIn(0, 510)
                var sum = 0L
                var cnt = 0
                for (i in lo..hi) {
                    val c = hist[i]
                    if (c > 0) {
                        sum += c.toLong() * (i - 255)
                        cnt += c
                    }
                }
                val mean = if (cnt > 0) sum.toFloat() / cnt.toFloat() else median.toFloat()
                return mean.coerceIn(-maxShift, maxShift)
            }

            // Sample strictly inside the unmasked interior band and discard large content mismatches
            // (e.g. shifted hair or object edges) so a single dark feature can never smear a stripe.
            fun robustRegionShift(rx0: Int, ry0: Int, rx1: Int, ry1: Int): FloatArray? {
                if (rx0 >= rx1 || ry0 >= ry1) return null
                java.util.Arrays.fill(histR, 0)
                java.util.Arrays.fill(histG, 0)
                java.util.Arrays.fill(histB, 0)
                val total = (rx1 - rx0) * (ry1 - ry0)
                var valid = 0
                for (y in ry0 until ry1) {
                    val oRow = y * iw
                    val gRow = (iy + y) * outW + ix
                    for (x in rx0 until rx1) {
                        val op = origPixels[oRow + x]
                        val gp = genPixels[gRow + x]
                        val dr = ((op shr 16) and 0xFF) - ((gp shr 16) and 0xFF)
                        val dg = ((op shr 8) and 0xFF) - ((gp shr 8) and 0xFF)
                        val db = (op and 0xFF) - (gp and 0xFF)
                        if (kotlin.math.abs(dr) > outlierThreshold ||
                            kotlin.math.abs(dg) > outlierThreshold ||
                            kotlin.math.abs(db) > outlierThreshold
                        ) {
                            continue
                        }
                        histR[dr + 255]++
                        histG[dg + 255]++
                        histB[db + 255]++
                        valid++
                    }
                }
                val minValid = min(total, max(16, total / 7))
                if (valid < minValid) return null
                val sr = histogramTrimmedMean(histR, valid)
                val sg = histogramTrimmedMean(histG, valid)
                val sb = histogramTrimmedMean(histB, valid)
                return if (sr == 0f && sg == 0f && sb == 0f) null else floatArrayOf(sr, sg, sb)
            }

            val maxActiveEdges = 4
            val shiftR = FloatArray(maxActiveEdges)
            val shiftG = FloatArray(maxActiveEdges)
            val shiftB = FloatArray(maxActiveEdges)
            val invDecay = FloatArray(maxActiveEdges)
            val edgeKind = IntArray(maxActiveEdges) // 0=left, 1=right, 2=top, 3=bottom
            var edgeCount = 0

            fun addEdge(kind: Int, padPx: Int, shift: FloatArray?) {
                if (shift == null) return
                val decay = max(48f * scaleFactor, padPx * 0.7f)
                edgeKind[edgeCount] = kind
                shiftR[edgeCount] = shift[0]
                shiftG[edgeCount] = shift[1]
                shiftB[edgeCount] = shift[2]
                invDecay[edgeCount] = 1f / decay
                edgeCount++
            }

            val xOff = (overlapScaled + safetyMargin).coerceAtMost(iw / 3)
            val xBand = sampleBand.coerceAtMost(max(1, iw / 6))
            val yOff = (overlapScaled + safetyMargin).coerceAtMost(ih / 3)
            val yBand = sampleBand.coerceAtMost(max(1, ih / 6))

            if (hasLeftPad) {
                val x1 = (xOff + xBand).coerceIn(xOff + 1, iw)
                addEdge(0, ix, robustRegionShift(xOff, sampleY0, x1, sampleY1))
            }
            if (hasRightPad) {
                val x0 = (iw - xOff - xBand).coerceIn(0, max(0, iw - xOff - 1))
                val x1 = (iw - xOff).coerceIn(x0 + 1, iw)
                addEdge(1, outW - (ix + iw), robustRegionShift(x0, sampleY0, x1, sampleY1))
            }
            if (hasTopPad) {
                val y1 = (yOff + yBand).coerceIn(yOff + 1, ih)
                addEdge(2, iy, robustRegionShift(sampleX0, yOff, sampleX1, y1))
            }
            if (hasBotPad) {
                val y0 = (ih - yOff - yBand).coerceIn(0, max(0, ih - yOff - 1))
                val y1 = (ih - yOff).coerceIn(y0 + 1, ih)
                addEdge(3, outH - (iy + ih), robustRegionShift(sampleX0, y0, sampleX1, y1))
            }

            if (edgeCount > 0) {
                val lutMaxU = 4f
                val lutSize = 1024
                val lutScale = lutSize / lutMaxU
                val falloffLut = FloatArray(lutSize + 1) { idx ->
                    val u = idx.toFloat() / lutScale
                    kotlin.math.exp(-Math.pow(u.toDouble(), 1.3).toFloat())
                }
                fun falloff(u: Float): Float {
                    if (u <= 0f) return 1f
                    if (u >= lutMaxU) return 0f
                    return falloffLut[(u * lutScale).toInt()]
                }

                val coreLeft = if (hasLeftPad) ix + inset + feather else 0
                val coreRight = if (hasRightPad) ix + iw - inset - feather else outW
                val coreTop = if (hasTopPad) iy + inset + feather else 0
                val coreBot = if (hasBotPad) iy + ih - inset - feather else outH
                val origRight = ix + iw - 1
                val origBot = iy + ih - 1

                for (y in 0 until outH) {
                    val inCoreY = y in coreTop until coreBot
                    val dyAbove = if (y < iy) (iy - y).toFloat() else 0f
                    val dyBelow = if (y > origBot) (y - origBot).toFloat() else 0f
                    val dyOutside = if (y < iy) dyAbove else dyBelow
                    val row = y * outW
                    for (x in 0 until outW) {
                        if (inCoreY && x in coreLeft until coreRight) continue
                        val dxLeft = if (x < ix) (ix - x).toFloat() else 0f
                        val dxRight = if (x > origRight) (x - origRight).toFloat() else 0f
                        val dxOutside = if (x < ix) dxLeft else dxRight

                        var sumW = 0f
                        var maxW = 0f
                        var accR = 0f
                        var accG = 0f
                        var accB = 0f
                        for (e in 0 until edgeCount) {
                            val dist = when (edgeKind[e]) {
                                0 -> kotlin.math.hypot(dxLeft, dyOutside)
                                1 -> kotlin.math.hypot(dxRight, dyOutside)
                                2 -> kotlin.math.hypot(dxOutside, dyAbove)
                                else -> kotlin.math.hypot(dxOutside, dyBelow)
                            }
                            val w = falloff(dist * invDecay[e])
                            if (w <= 0f) continue
                            sumW += w
                            if (w > maxW) maxW = w
                            accR += shiftR[e] * w
                            accG += shiftG[e] * w
                            accB += shiftB[e] * w
                        }
                        if (sumW <= 1e-6f) continue
                        val scale = maxW / sumW
                        val dr = (accR * scale).coerceIn(-maxShift, maxShift)
                        val dg = (accG * scale).coerceIn(-maxShift, maxShift)
                        val db = (accB * scale).coerceIn(-maxShift, maxShift)
                        val p = genPixels[row + x]
                        val r = (((p shr 16) and 0xFF) + dr).roundToInt().coerceIn(0, 255)
                        val g = (((p shr 8) and 0xFF) + dg).roundToInt().coerceIn(0, 255)
                        val b = ((p and 0xFF) + db).roundToInt().coerceIn(0, 255)
                        genPixels[row + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
        }

        for (y in 0 until ih) {
            val distTop = if (hasTopPad) (y - inset) else Int.MAX_VALUE
            val distBot = if (hasBotPad) (ih - 1 - inset - y) else Int.MAX_VALUE
            val dy = min(distTop, distBot)
            val gyRow = (iy + y) * outW
            val oyRow = y * iw
            for (x in 0 until iw) {
                val distLeft = if (hasLeftPad) (x - inset) else Int.MAX_VALUE
                val distRight = if (hasRightPad) (iw - 1 - inset - x) else Int.MAX_VALUE
                val d = min(dy, min(distLeft, distRight))
                if (d < 0) continue
                val alpha = if (feather <= 0 || d >= feather) {
                    1f
                } else {
                    val t = (d.toFloat() / feather.toFloat()).coerceIn(0f, 1f)
                    // Smoothstep
                    t * t * (3f - 2f * t)
                }
                val op = origPixels[oyRow + x]
                if (alpha >= 0.999f) {
                    genPixels[gyRow + ix + x] = op
                } else {
                    val gp = genPixels[gyRow + ix + x]
                    val r = (((op shr 16) and 0xFF) * alpha + ((gp shr 16) and 0xFF) * (1f - alpha)).roundToInt()
                    val g = (((op shr 8) and 0xFF) * alpha + ((gp shr 8) and 0xFF) * (1f - alpha)).roundToInt()
                    val b = ((op and 0xFF) * alpha + (gp and 0xFF) * (1f - alpha)).roundToInt()
                    genPixels[gyRow + ix + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        out.setPixels(genPixels, 0, outW, 0, 0, outW, outH)
        if (origScaled !== original) origScaled.recycle()
        genScaled.recycle()
        return out
    }

    private fun fillEdgeMirrorAndBlur(bmp: Bitmap, inner: Rect) {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        val l = inner.left.coerceIn(0, w - 1)
        val t = inner.top.coerceIn(0, h - 1)
        val r = (inner.right - 1).coerceIn(l, w - 1)
        val b = (inner.bottom - 1).coerceIn(t, h - 1)
        val iw = max(1, r - l)
        val ih = max(1, b - t)

        fun mirrorCoord(v: Int, minC: Int, maxC: Int, span: Int): Int {
            if (v in minC..maxC) return v
            val d = if (v < minC) (minC - 1 - v) else (v - maxC - 1)
            val period = span * 2
            val m = if (period > 0) d % period else 0
            val offset = if (m < span) m else (period - 1 - m)
            return if (v < minC) (minC + offset).coerceIn(minC, maxC) else (maxC - offset).coerceIn(minC, maxC)
        }

        for (y in 0 until h) {
            val sy = mirrorCoord(y, t, b, ih)
            for (x in 0 until w) {
                if (x in l..r && y in t..b) continue
                val sx = mirrorCoord(x, l, r, iw)
                px[y * w + x] = px[sy * w + sx]
            }
        }

        // Fast 2-pass separable box blur only on outpaint border
        val tmp = IntArray(w * h)
        val radius = 10
        repeat(2) {
            // Horizontal
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    if (x in l..r && y in t..b) {
                        tmp[row + x] = px[row + x]
                        continue
                    }
                    var sr = 0; var sg = 0; var sb = 0; var cnt = 0
                    val x0 = max(0, x - radius)
                    val x1 = min(w - 1, x + radius)
                    for (kx in x0..x1 step 2) {
                        val c = px[row + kx]
                        sr += (c shr 16) and 0xFF
                        sg += (c shr 8) and 0xFF
                        sb += c and 0xFF
                        cnt++
                    }
                    tmp[row + x] = (0xFF shl 24) or ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sb / cnt)
                }
            }
            // Vertical
            for (y in 0 until h) {
                val row = y * w
                val y0 = max(0, y - radius)
                val y1 = min(h - 1, y + radius)
                for (x in 0 until w) {
                    if (x in l..r && y in t..b) {
                        px[row + x] = tmp[row + x]
                        continue
                    }
                    var sr = 0; var sg = 0; var sb = 0; var cnt = 0
                    for (ky in y0..y1 step 2) {
                        val c = tmp[ky * w + x]
                        sr += (c shr 16) and 0xFF
                        sg += (c shr 8) and 0xFF
                        sb += c and 0xFF
                        cnt++
                    }
                    px[row + x] = (0xFF shl 24) or ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sb / cnt)
                }
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
    }

    private fun buildOutpaintMask(w: Int, h: Int, inner: Rect, overlapPx: Int): ByteArray {
        val out = ByteArray(w * h)
        val hasLeft = inner.left > 0
        val hasTop = inner.top > 0
        val hasRight = inner.right < w
        val hasBot = inner.bottom < h
        val l = if (hasLeft) inner.left + overlapPx else 0
        val t = if (hasTop) inner.top + overlapPx else 0
        val r = if (hasRight) inner.right - overlapPx else w
        val b = if (hasBot) inner.bottom - overlapPx else h
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val inside = x >= l && x < r && y >= t && y < b
                out[row + x] = if (inside) 0.toByte() else 255.toByte()
            }
        }
        return out
    }

    fun saveToGallery(context: Context, bitmap: Bitmap): Uri {
        val fileName = "kadr_${System.currentTimeMillis()}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Kadr")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Не вдалося створити запис у галереї")
        try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "Помилка кодування PNG" }
            } ?: error("Не вдалося записати PNG")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            context.contentResolver.update(uri, values, null, null)
            Log.i("OutpaintImage", "Saved ${bitmap.width}x${bitmap.height} to $uri")
            return uri
        } catch (t: Throwable) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            Log.e("OutpaintImage", "saveToGallery failed", t)
            throw t
        }
    }

    fun writeShareTempFile(context: Context, bitmap: Bitmap): File {
        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
        val file = File(dir, "kadr_share.png")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        return file
    }
}
