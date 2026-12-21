package ua.personal.kadr.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import ua.personal.kadr.imaging.ExpandBounds
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class OutpaintCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var originalBitmap: Bitmap? = null
        set(value) {
            field = value
            if (value != null) {
                bounds = ExpandBounds(0f, 0f, value.width.toFloat(), value.height.toFloat())
            }
            invalidate()
        }

    var resultBitmap: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    var previewBitmap: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    var bounds: ExpandBounds = ExpandBounds(0f, 0f, 100f, 100f)
        set(value) {
            val bmp = originalBitmap
            field = if (bmp != null) value.clampContaining(bmp.width, bmp.height, maxScale = 4.0f) else value
            invalidate()
        }

    var lockedRatio: Float? = null
    var showGreenTint: Boolean = true
    var showResultMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var compareSplitEnabled: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var compareSplitFraction: Float = 0.5f
        set(value) {
            field = value.coerceIn(0.05f, 0.95f)
            invalidate()
        }

    var dimensionLabel: String = ""
        set(value) {
            field = value
            invalidate()
        }

    var isInteractionEnabled: Boolean = true
    var onBoundsChanged: ((ExpandBounds) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlopPx = 28f * density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#181C23")
        strokeWidth = 1f * density
    }
    private val maskGreenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2B00FF00")
        style = Paint.Style.FILL
    }
    private val maskNeutralPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#224E5B70")
        style = Paint.Style.FILL
    }
    private val maskStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AA00E676")
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }
    private val outerFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4F5F7")
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }
    private val innerFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val handleAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D71921")
        style = Paint.Style.FILL
    }
    private val handleWhitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4F5F7")
        style = Paint.Style.STROKE
        strokeWidth = 3.2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D813151A")
        style = Paint.Style.FILL
    }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#445C6475")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4F5F7")
        textSize = 11.5f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val splitLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4F5F7")
        strokeWidth = 2f * density
    }

    private val compareLabelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B313151A")
        style = Paint.Style.FILL
    }
    private val compareLabelRect = RectF()
    private val frameScreenRect = RectF()
    private val origScreenRect = RectF()
    private val badgeRect = RectF()

    private var currentScale = 1f
    private var currentOffsetX = 0f
    private var currentOffsetY = 0f

    private enum class DragMode {
        NONE, LEFT, RIGHT, TOP, BOTTOM, TL, TR, BL, BR, MOVE_INNER, SPLIT_SLIDER
    }

    private var dragMode = DragMode.NONE
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var activeStartBounds = bounds

    private fun computeTransform(bmpW: Float, bmpH: Float) {
        val padSides = 32f * density
        val padTop = 46f * density
        val padBottom = 32f * density
        val availW = max(1f, width - padSides * 2f)
        val availH = max(1f, height - padTop - padBottom)
        val fw = max(1f, bounds.width)
        val fh = max(1f, bounds.height)
        val s = min(availW / fw, availH / fh)
        currentScale = s
        val drawnW = fw * s
        val drawnH = fh * s
        val leftX = (width - drawnW) * 0.5f
        val topY = padTop + (availH - drawnH) * 0.5f
        currentOffsetX = leftX - bounds.left * s
        currentOffsetY = topY - bounds.top * s

        frameScreenRect.set(leftX, topY, leftX + drawnW, topY + drawnH)
        origScreenRect.set(
            currentOffsetX,
            currentOffsetY,
            currentOffsetX + bmpW * s,
            currentOffsetY + bmpH * s
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawBackgroundGrid(canvas)

        val res = resultBitmap
        if (showResultMode && res != null) {
            drawResult(canvas, originalBitmap, res)
            return
        }

        val orig = originalBitmap ?: return
        val prev = previewBitmap

        computeTransform(orig.width.toFloat(), orig.height.toFloat())

        // Expanded outpaint zone background
        canvas.drawRect(frameScreenRect, if (showGreenTint) maskGreenPaint else maskNeutralPaint)

        // Show live diffusion preview inside expanded frame if running
        if (prev != null) {
            canvas.drawBitmap(prev, null, frameScreenRect, bitmapPaint)
        } else {
            canvas.drawBitmap(orig, null, origScreenRect, bitmapPaint)
            canvas.drawRect(origScreenRect, innerFramePaint)
        }

        canvas.drawRect(frameScreenRect, outerFramePaint)

        if (isInteractionEnabled && prev == null) {
            drawHandles(canvas, frameScreenRect)
        }

        if (dimensionLabel.isNotBlank()) {
            drawDimensionBadge(canvas, frameScreenRect)
        }
    }

    private fun drawResult(canvas: Canvas, orig: Bitmap?, res: Bitmap) {
        val padTop = 46f * density
        val padSide = 20f * density
        val padBottom = 20f * density
        val availW = max(1f, width - padSide * 2f)
        val availH = max(1f, height - padTop - padBottom)
        val s = min(availW / res.width, availH / res.height)
        val dw = res.width * s
        val dh = res.height * s
        val lx = (width - dw) * 0.5f
        val ty = padTop + (availH - dh) * 0.5f
        frameScreenRect.set(lx, ty, lx + dw, ty + dh)

        canvas.drawBitmap(res, null, frameScreenRect, bitmapPaint)

        if (compareSplitEnabled && orig != null) {
            val splitX = lx + dw * compareSplitFraction
            // Clip left side to show original framed inside expanded box
            canvas.save()
            canvas.clipRect(lx, ty, splitX, ty + dh)
            canvas.drawColor(Color.parseColor("#0B0D10"))
            val bW = max(1f, bounds.width)
            val bH = max(1f, bounds.height)
            val os = min(dw / bW, dh / bH)
            val ox = lx - bounds.left * os
            val oy = ty - bounds.top * os
            origScreenRect.set(ox, oy, ox + orig.width * os, oy + orig.height * os)
            canvas.drawBitmap(orig, null, origScreenRect, bitmapPaint)
            canvas.restore()

            canvas.drawLine(splitX, ty, splitX, ty + dh, splitLinePaint)
            val cy = ty + dh * 0.5f
            canvas.drawCircle(splitX, cy, 14f * density, badgeBgPaint)
            canvas.drawCircle(splitX, cy, 14f * density, splitLinePaint)
            canvas.drawCircle(splitX, cy, 4f * density, handleAccentPaint)

            val lblH = 22f * density
            val lblPadX = 9f * density
            val lblTop = ty + 10f * density
            val beforeW = badgeTextPaint.measureText("До") + lblPadX * 2f
            compareLabelRect.set(lx + 10f * density, lblTop, lx + 10f * density + beforeW, lblTop + lblH)
            canvas.drawRoundRect(compareLabelRect, lblH * 0.5f, lblH * 0.5f, compareLabelBgPaint)
            val textBaseY = compareLabelRect.centerY() - (badgeTextPaint.descent() + badgeTextPaint.ascent()) * 0.5f
            canvas.drawText("До", compareLabelRect.centerX(), textBaseY, badgeTextPaint)

            val afterW = badgeTextPaint.measureText("Після") + lblPadX * 2f
            compareLabelRect.set(lx + dw - 10f * density - afterW, lblTop, lx + dw - 10f * density, lblTop + lblH)
            canvas.drawRoundRect(compareLabelRect, lblH * 0.5f, lblH * 0.5f, compareLabelBgPaint)
            canvas.drawText("Після", compareLabelRect.centerX(), textBaseY, badgeTextPaint)
        }

        canvas.drawRect(frameScreenRect, outerFramePaint)
        if (dimensionLabel.isNotBlank()) {
            drawDimensionBadge(canvas, frameScreenRect)
        }
    }

    private fun drawBackgroundGrid(canvas: Canvas) {
        val step = 28f * density
        var x = step
        while (x < width) {
            canvas.drawLine(x, 0f, x, height.toFloat(), gridPaint)
            x += step
        }
        var y = step
        while (y < height) {
            canvas.drawLine(0f, y, width.toFloat(), y, gridPaint)
            y += step
        }
    }

    private fun drawHandles(canvas: Canvas, r: RectF) {
        val arm = 18f * density
        // Corners (crisp L brackets)
        canvas.drawLine(r.left, r.top, r.left + arm, r.top, handleWhitePaint)
        canvas.drawLine(r.left, r.top, r.left, r.top + arm, handleWhitePaint)

        canvas.drawLine(r.right, r.top, r.right - arm, r.top, handleWhitePaint)
        canvas.drawLine(r.right, r.top, r.right, r.top + arm, handleWhitePaint)

        canvas.drawLine(r.left, r.bottom, r.left + arm, r.bottom, handleWhitePaint)
        canvas.drawLine(r.left, r.bottom, r.left, r.bottom - arm, handleWhitePaint)

        canvas.drawLine(r.right, r.bottom, r.right - arm, r.bottom, handleWhitePaint)
        canvas.drawLine(r.right, r.bottom, r.right, r.bottom - arm, handleWhitePaint)

        // Side mid-pills (Nothing crimson dots/bars)
        val pillHalf = 11f * density
        val pillThick = 3f * density
        val cx = r.centerX()
        val cy = r.centerY()
        canvas.drawRoundRect(cx - pillHalf, r.top - pillThick, cx + pillHalf, r.top + pillThick, pillThick, pillThick, handleAccentPaint)
        canvas.drawRoundRect(cx - pillHalf, r.bottom - pillThick, cx + pillHalf, r.bottom + pillThick, pillThick, pillThick, handleAccentPaint)
        canvas.drawRoundRect(r.left - pillThick, cy - pillHalf, r.left + pillThick, cy + pillHalf, pillThick, pillThick, handleAccentPaint)
        canvas.drawRoundRect(r.right - pillThick, cy - pillHalf, r.right + pillThick, cy + pillHalf, pillThick, pillThick, handleAccentPaint)
    }

    private fun drawDimensionBadge(canvas: Canvas, r: RectF) {
        val tw = badgeTextPaint.measureText(dimensionLabel)
        val bw = tw + 20f * density
        val bh = 24f * density
        val bx = r.centerX() - bw * 0.5f
        val by = (r.top - bh - 10f * density).coerceAtLeast(8f * density)
        badgeRect.set(bx, by, bx + bw, by + bh)
        canvas.drawRoundRect(badgeRect, bh * 0.5f, bh * 0.5f, badgeBgPaint)
        canvas.drawRoundRect(badgeRect, bh * 0.5f, bh * 0.5f, badgeStrokePaint)
        val textY = badgeRect.centerY() - (badgeTextPaint.descent() + badgeTextPaint.ascent()) * 0.5f
        canvas.drawText(dimensionLabel, badgeRect.centerX(), textY, badgeTextPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (showResultMode && resultBitmap != null) {
            if (!compareSplitEnabled || originalBitmap == null) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val f = (event.x - frameScreenRect.left) / max(1f, frameScreenRect.width())
                    compareSplitFraction = f
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            return false
        }

        val orig = originalBitmap ?: return false
        if (!isInteractionEnabled) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                computeTransform(orig.width.toFloat(), orig.height.toFloat())
                lastTouchX = event.x
                lastTouchY = event.y
                activeStartBounds = bounds
                dragMode = hitTest(event.x, event.y)
                if (dragMode != DragMode.NONE) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragMode == DragMode.NONE) return false
                val dxImg = (event.x - lastTouchX) / max(0.001f, currentScale)
                val dyImg = (event.y - lastTouchY) / max(0.001f, currentScale)
                applyDrag(orig.width, orig.height, dxImg, dyImg)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = DragMode.NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return false
    }

    private fun hitTest(x: Float, y: Float): DragMode {
        val r = frameScreenRect
        val tl = hypot(x - r.left, y - r.top) < touchSlopPx
        val tr = hypot(x - r.right, y - r.top) < touchSlopPx
        val bl = hypot(x - r.left, y - r.bottom) < touchSlopPx
        val br = hypot(x - r.right, y - r.bottom) < touchSlopPx
        if (tl) return DragMode.TL
        if (tr) return DragMode.TR
        if (bl) return DragMode.BL
        if (br) return DragMode.BR

        val nearL = abs(x - r.left) < touchSlopPx && y in (r.top - touchSlopPx)..(r.bottom + touchSlopPx)
        val nearR = abs(x - r.right) < touchSlopPx && y in (r.top - touchSlopPx)..(r.bottom + touchSlopPx)
        val nearT = abs(y - r.top) < touchSlopPx && x in (r.left - touchSlopPx)..(r.right + touchSlopPx)
        val nearB = abs(y - r.bottom) < touchSlopPx && x in (r.left - touchSlopPx)..(r.right + touchSlopPx)
        if (nearL) return DragMode.LEFT
        if (nearR) return DragMode.RIGHT
        if (nearT) return DragMode.TOP
        if (nearB) return DragMode.BOTTOM

        if (origScreenRect.contains(x, y)) return DragMode.MOVE_INNER
        return DragMode.NONE
    }

    private fun applyDrag(origW: Int, origH: Int, dxImg: Float, dyImg: Float) {
        val s = activeStartBounds
        var l = s.left
        var t = s.top
        var r = s.right
        var b = s.bottom

        when (dragMode) {
            DragMode.LEFT -> l += dxImg
            DragMode.RIGHT -> r += dxImg
            DragMode.TOP -> t += dyImg
            DragMode.BOTTOM -> b += dyImg
            DragMode.TL -> { l += dxImg; t += dyImg }
            DragMode.TR -> { r += dxImg; t += dyImg }
            DragMode.BL -> { l += dxImg; b += dyImg }
            DragMode.BR -> { r += dxImg; b += dyImg }
            DragMode.MOVE_INNER -> {
                // Shift frame opposite to drag so user moves photo inside frame
                val totalPadX = max(0f, s.width - origW)
                val totalPadY = max(0f, s.height - origH)
                val newL = (s.left - dxImg).coerceIn(-totalPadX, 0f)
                val newT = (s.top - dyImg).coerceIn(-totalPadY, 0f)
                l = newL
                r = newL + s.width
                t = newT
                b = newT + s.height
            }
            else -> return
        }

        // Enforce locked aspect ratio if preset selected
        val ratio = lockedRatio
        if (ratio != null && dragMode != DragMode.MOVE_INNER) {
            val ow = origW.toFloat()
            val oh = origH.toFloat()
            var newW = max(ow, r - l)
            var newH = max(oh, b - t)
            if (dragMode == DragMode.LEFT || dragMode == DragMode.RIGHT) {
                newH = max(oh, newW / ratio)
                newW = newH * ratio
            } else if (dragMode == DragMode.TOP || dragMode == DragMode.BOTTOM) {
                newW = max(ow, newH * ratio)
                newH = newW / ratio
            } else {
                if (newW / newH > ratio) {
                    newH = max(oh, newW / ratio)
                    newW = newH * ratio
                } else {
                    newW = max(ow, newH * ratio)
                    newH = newW / ratio
                }
            }
            val cx = (l + r) * 0.5f
            val cy = (t + b) * 0.5f
            l = (cx - newW * 0.5f).coerceAtMost(0f)
            r = (l + newW).coerceAtLeast(ow)
            l = r - newW
            t = (cy - newH * 0.5f).coerceAtMost(0f)
            b = (t + newH).coerceAtLeast(oh)
            t = b - newH
        }

        val updated = ExpandBounds(l, t, r, b).clampContaining(origW, origH, maxScale = 4.0f)
        bounds = updated
        onBoundsChanged?.invoke(updated)
    }
}
