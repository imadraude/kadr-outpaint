package ua.personal.kadr.imaging

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Coordinates in normalized original-image space:
 * Original image occupies [0, 0, origW, origH].
 * Expanded outpaint canvas occupies [left, top, right, bottom], where:
 *   left <= 0, top <= 0, right >= origW, bottom >= origH.
 */
data class ExpandBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun clampContaining(origW: Int, origH: Int, maxScale: Float = 3.5f): ExpandBounds {
        val maxW = origW * maxScale
        val maxH = origH * maxScale
        var l = min(0f, left)
        var t = min(0f, top)
        var r = max(origW.toFloat(), right)
        var b = max(origH.toFloat(), bottom)
        if (r - l > maxW) {
            val extra = (r - l) - maxW
            val leftPad = -l
            val rightPad = r - origW
            val totalPad = max(1f, leftPad + rightPad)
            l += extra * (leftPad / totalPad)
            r -= extra * (rightPad / totalPad)
        }
        if (b - t > maxH) {
            val extra = (b - t) - maxH
            val topPad = -t
            val botPad = b - origH
            val totalPad = max(1f, topPad + botPad)
            t += extra * (topPad / totalPad)
            b -= extra * (botPad / totalPad)
        }
        return ExpandBounds(
            left = min(0f, l),
            top = min(0f, t),
            right = max(origW.toFloat(), r),
            bottom = max(origH.toFloat(), b)
        )
    }

    fun hasExpansion(origW: Int, origH: Int, eps: Float = 1.5f): Boolean =
        left < -eps || top < -eps || right > origW + eps || bottom > origH + eps

    fun expansionPercent(origW: Int, origH: Int): Int {
        val origArea = max(1f, origW.toFloat() * origH.toFloat())
        val newArea = max(origArea, width * height)
        return (((newArea / origArea) - 1f) * 100f).roundToInt()
    }
}

data class RatioPreset(
    val id: String,
    val label: String,
    val ratio: Float? // width / height, null = free
)

data class GenerationPlan(
    val workWidth: Int,
    val workHeight: Int,
    val innerX: Int,
    val innerY: Int,
    val innerW: Int,
    val innerH: Int,
    val fullOutWidth: Int,
    val fullOutHeight: Int,
    val fullInnerX: Int,
    val fullInnerY: Int,
    val fullInnerW: Int,
    val fullInnerH: Int,
    val scaleFromOrigToWork: Float,
    val cropX: Int = 0,
    val cropY: Int = 0,
    val cropW: Int = fullOutWidth,
    val cropH: Int = fullOutHeight,
    val origCropX: Int = 0,
    val origCropY: Int = 0,
    val origCropW: Int = fullInnerW,
    val origCropH: Int = fullInnerH
) {
    val isCropped: Boolean
        get() = cropX > 0 || cropY > 0 || cropW < fullOutWidth || cropH < fullOutHeight
}

object OutpaintMath {

    fun defaultPresets(screenWidth: Int, screenHeight: Int): List<RatioPreset> {
        val screenRatio = if (screenWidth > 0 && screenHeight > 0) {
            screenWidth.toFloat() / screenHeight.toFloat()
        } else {
            9f / 20f
        }
        return listOf(
            RatioPreset("free", "Вільний", null),
            RatioPreset("1:1", "1:1", 1f),
            RatioPreset("4:5", "4:5", 4f / 5f),
            RatioPreset("9:16", "9:16", 9f / 16f),
            RatioPreset("16:9", "16:9", 16f / 9f),
            RatioPreset("3:2", "3:2", 3f / 2f),
            RatioPreset("2:3", "2:3", 2f / 3f),
            RatioPreset("screen", "Екран", screenRatio)
        )
    }

    fun initialExpandBounds(origW: Int, origH: Int, padFraction: Float = 0.2f): ExpandBounds {
        val isWide = origW > origH * 1.25f
        val px = (origW * if (isWide) padFraction * 0.5f else padFraction).roundToInt().toFloat()
        val py = (origH * if (isWide) padFraction else padFraction * 0.5f).roundToInt().toFloat()
        return ExpandBounds(-px, -py, origW + px, origH + py)
    }

    fun fitToAspectRatio(origW: Int, origH: Int, targetRatio: Float, minMarginFraction: Float = 0f): ExpandBounds {
        val ow = origW.toFloat()
        val oh = origH.toFloat()
        val baseW = ow * (1f + minMarginFraction * 2f)
        val baseH = oh * (1f + minMarginFraction * 2f)
        val currentRatio = baseW / baseH
        val targetW: Float
        val targetH: Float
        if (currentRatio < targetRatio) {
            // Need wider frame
            targetH = baseH
            targetW = baseH * targetRatio
        } else {
            // Need taller frame
            targetW = baseW
            targetH = baseW / targetRatio
        }
        val padX = (targetW - ow) * 0.5f
        val padY = (targetH - oh) * 0.5f
        return ExpandBounds(-padX, -padY, ow + padX, oh + padY).clampContaining(origW, origH, maxScale = 4.0f)
    }

    fun alignTo(value: Float, multiple: Int): Int {
        val m = max(1, multiple)
        val rounded = ((value / m).roundToInt() * m)
        return max(m, rounded)
    }

    fun buildGenerationPlan(
        origW: Int,
        origH: Int,
        bounds: ExpandBounds,
        maxWorkSide: Int,
        alignMultiple: Int,
        smartCrop: Boolean = false,
        focusSingleEdge: Boolean = false
    ): GenerationPlan {
        val clamped = bounds.clampContaining(origW, origH, maxScale = 4.0f)
        val canvasW = max(1f, clamped.width)
        val canvasH = max(1f, clamped.height)

        // Full-resolution output rectangle keeping original bitmap at 1:1 native sharpness
        val fullInnerX = (-clamped.left).roundToInt().coerceAtLeast(0)
        val fullInnerY = (-clamped.top).roundToInt().coerceAtLeast(0)
        val fullRightPad = (clamped.right - origW).roundToInt().coerceAtLeast(0)
        val fullBotPad = (clamped.bottom - origH).roundToInt().coerceAtLeast(0)
        val fullOutW = origW + fullInnerX + fullRightPad
        val fullOutH = origH + fullInnerY + fullBotPad

        // Limit working long side for mobile RAM/GPU safety
        val longest = max(canvasW, canvasH)
        val rawScale = if (longest > maxWorkSide) maxWorkSide / longest else 1f

        var cropX = 0
        var cropY = 0
        var cropW = fullOutW
        var cropH = fullOutH

        // Обрізання кута відкидає частину обох смуг розширення.
        val singleEdge = listOf(fullInnerX, fullInnerY, fullRightPad, fullBotPad).count { it > 0 } == 1
        if (smartCrop && (!focusSingleEdge || singleEdge)) {
            if (fullInnerX > 0 && fullRightPad == 0) {
                val ctxW = max((fullInnerX * 2.2f).roundToInt(), (origW * 0.45f).roundToInt())
                cropX = 0
                cropW = min(fullOutW, fullInnerX + ctxW)
            } else if (fullRightPad > 0 && fullInnerX == 0) {
                val ctxW = max((fullRightPad * 2.2f).roundToInt(), (origW * 0.45f).roundToInt())
                cropW = min(fullOutW, fullRightPad + ctxW)
                cropX = fullOutW - cropW
            }

            if (fullInnerY > 0 && fullBotPad == 0) {
                val ctxH = max((fullInnerY * 2.2f).roundToInt(), (origH * 0.45f).roundToInt())
                cropY = 0
                cropH = min(fullOutH, fullInnerY + ctxH)
            } else if (fullBotPad > 0 && fullInnerY == 0) {
                val ctxH = max((fullBotPad * 2.2f).roundToInt(), (origH * 0.45f).roundToInt())
                cropH = min(fullOutH, fullBotPad + ctxH)
                cropY = fullOutH - cropH
            }

            val fullArea = fullOutW.toLong() * fullOutH.toLong()
            val cropArea = cropW.toLong() * cropH.toLong()
            if (cropArea >= (fullArea * 88L) / 100L) {
                cropX = 0
                cropY = 0
                cropW = fullOutW
                cropH = fullOutH
            }
        }

        val isCropped = cropX > 0 || cropY > 0 || cropW < fullOutW || cropH < fullOutH
        val origCropX = (cropX - fullInnerX).coerceIn(0, origW)
        val origCropY = (cropY - fullInnerY).coerceIn(0, origH)
        val origCropRight = (cropX + cropW - fullInnerX).coerceIn(origCropX, origW)
        val origCropBottom = (cropY + cropH - fullInnerY).coerceIn(origCropY, origH)
        val origCropW = origCropRight - origCropX
        val origCropH = origCropBottom - origCropY

        val padLeftInCrop = max(0, fullInnerX - cropX)
        val padTopInCrop = max(0, fullInnerY - cropY)
        val padRightInCrop = max(0, (cropX + cropW) - (fullInnerX + origW))
        val padBotInCrop = max(0, (cropY + cropH) - (fullInnerY + origH))

        var cropScale = rawScale
        if (focusSingleEdge && isCropped) {
            cropScale = min(1f, maxWorkSide.toFloat() / max(cropW, cropH))
        } else if (isCropped && min(cropW * cropScale, cropH * cropScale) < 384f) {
            val maxAllowedScale = min(1f, maxWorkSide.toFloat() / max(1, max(cropW, cropH)).toFloat())
            cropScale = min(maxAllowedScale, cropScale * (384f / max(1f, min(cropW * cropScale, cropH * cropScale))))
        }

        val workW = alignTo(cropW * cropScale, alignMultiple).coerceIn(256, maxWorkSide)
        val workH = alignTo(cropH * cropScale, alignMultiple).coerceIn(256, maxWorkSide)

        // Map cropped original image rectangle into working canvas while keeping zero-pad edges flush
        val scaleX = workW.toFloat() / max(1, cropW).toFloat()
        val scaleY = workH.toFloat() / max(1, cropH).toFloat()

        val innerX = if (padLeftInCrop == 0) 0 else (padLeftInCrop * scaleX).roundToInt().coerceIn(0, workW - 64)
        val innerRight = if (padRightInCrop == 0) workW else (workW - (padRightInCrop * scaleX).roundToInt()).coerceIn(innerX + 64, workW)
        val innerY = if (padTopInCrop == 0) 0 else (padTopInCrop * scaleY).roundToInt().coerceIn(0, workH - 64)
        val innerBottom = if (padBotInCrop == 0) workH else (workH - (padBotInCrop * scaleY).roundToInt()).coerceIn(innerY + 64, workH)
        val innerW = (innerRight - innerX).coerceIn(64, workW)
        val innerH = (innerBottom - innerY).coerceIn(64, workH)

        val fitScale = min(scaleX, scaleY)

        return GenerationPlan(
            workWidth = workW,
            workHeight = workH,
            innerX = innerX,
            innerY = innerY,
            innerW = innerW,
            innerH = innerH,
            fullOutWidth = fullOutW,
            fullOutHeight = fullOutH,
            fullInnerX = fullInnerX,
            fullInnerY = fullInnerY,
            fullInnerW = origW,
            fullInnerH = origH,
            scaleFromOrigToWork = fitScale,
            cropX = cropX,
            cropY = cropY,
            cropW = cropW,
            cropH = cropH,
            origCropX = origCropX,
            origCropY = origCropY,
            origCropW = origCropW,
            origCropH = origCropH
        )
    }

    /**
     * Memory-safe cap on working dimensions for Nothing Phone (2a) free RAM.
     */
    fun recommendMaxSide(availableRamMb: Long): Int = when {
        availableRamMb >= 5500 -> 1024
        availableRamMb >= 4000 -> 896
        availableRamMb >= 3000 -> 768
        else -> 640
    }
}
