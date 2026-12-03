package com.mrjackychung.nofancyretouch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import java.util.concurrent.Executors
import android.view.View
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Free-form liquify canvas.
 *
 * The photo is drawn through a mesh. Dragging a finger pushes the mesh vertices
 * around the finger along the drag direction, with a smooth falloff. The mesh
 * lives in bitmap pixel coordinates, so exporting just draws the same mesh onto
 * a bitmap of the original size. Brightness is a color filter on the same paint.
 */
class LiquifyView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bitmap: Bitmap? = null
    private var cols = 0
    private var rows = 0
    private var verts = FloatArray(0)
    private var origVerts = FloatArray(0)
    private val undoStack = ArrayDeque<FloatArray>()

    private val viewMatrix = Matrix()
    private val inverse = Matrix()
    private var scale = 1f
    private var fitScale = 1f
    private val maxZoom = 8f

    private var gesturing = false
    private var lastFocusX = 0f
    private var lastFocusY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val cur = scale
                val target = (cur * detector.scaleFactor).coerceIn(fitScale, fitScale * maxZoom)
                val f = target / cur
                viewMatrix.postScale(f, f, detector.focusX, detector.focusY)
                clampMatrix()
                invalidate()
                return true
            }
        }
    )

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
        color = Color.WHITE
    }
    private val ringShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * resources.displayMetrics.density
        color = 0x66000000
    }
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
        color = 0xB3FFFFFF.toInt()
    }
    private val innerShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
        color = 0x40000000
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private var previewVisible = false
    private var previewPinned = false
    private val hidePreview = Runnable {
        previewVisible = false
        invalidate()
    }

    /** Shows the brush circle in the middle of the view (used while adjusting the size slider). */
    fun showBrushPreview() {
        previewVisible = true
        removeCallbacks(hidePreview)
        if (!previewPinned) postDelayed(hidePreview, 1000)
        invalidate()
    }

    /** Keeps the preview visible until [releaseBrushPreview] (finger is on the slider). */
    fun pinBrushPreview() {
        previewPinned = true
        showBrushPreview()
    }

    fun releaseBrushPreview() {
        previewPinned = false
        showBrushPreview()
    }

    /** Brush radius in dp. */
    var brushRadiusDp = 48f

    /** 0..1, how much of the finger movement is transferred to the pixels. */
    var strength = 0.2f

    // Brightness is a midtone curve applied through a lookup table on the CPU:
    // out = x * (1 + b * (1 - x)), b = value / 100. Black and white never move.
    private var basePixels: IntArray? = null
    private var pw = 0
    private var ph = 0
    private var displayBitmap: Bitmap? = null

    @Volatile
    private var version = 0
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r).apply { isDaemon = true }
    }

    /** -100..100 (0 = unchanged). */
    var brightness = 0f
        set(value) {
            field = value
            refreshDisplay()
        }

    private fun refreshDisplay() {
        val full = bitmap
        val base = basePixels
        val v = ++version
        if (full == null || base == null || brightness == 0f) {
            displayBitmap = full
            invalidate()
            return
        }
        val b = brightness / 100f
        val w = pw
        val h = ph
        worker.execute {
            if (v != version) return@execute
            val lut = buildLut(b)
            val out = IntArray(base.size)
            applyLut(base, out, base.size, lut)
            if (v != version) return@execute
            val bmp = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
            post {
                if (v == version) {
                    displayBitmap = bmp
                    invalidate()
                }
            }
        }
    }

    var showOriginal = false
        set(value) {
            field = value
            invalidate()
        }

    var onHistoryChanged: (() -> Unit)? = null

    private var touching = false
    private var touchX = 0f
    private var touchY = 0f
    private var lastBx = 0f
    private var lastBy = 0f

    val hasImage get() = bitmap != null
    val canUndo get() = undoStack.isNotEmpty()

    fun setImage(bm: Bitmap) {
        bitmap = bm
        val longSide = max(bm.width, bm.height).toFloat()
        val sc = min(1f, PREVIEW_SIDE / longSide)
        pw = (bm.width * sc).toInt().coerceAtLeast(1)
        ph = (bm.height * sc).toInt().coerceAtLeast(1)
        val small = if (pw == bm.width && ph == bm.height) bm
        else Bitmap.createScaledBitmap(bm, pw, ph, true)
        basePixels = IntArray(pw * ph).also { small.getPixels(it, 0, pw, 0, 0, pw, ph) }
        if (small !== bm) small.recycle()
        displayBitmap = bm
        val w = bm.width.toFloat()
        val h = bm.height.toFloat()
        val cell = max(w, h) / 120f
        cols = ceil(w / cell).toInt().coerceAtLeast(2)
        rows = ceil(h / cell).toInt().coerceAtLeast(2)
        verts = FloatArray((cols + 1) * (rows + 1) * 2)
        var i = 0
        for (y in 0..rows) {
            for (x in 0..cols) {
                verts[i++] = w * x / cols
                verts[i++] = h * y / rows
            }
        }
        origVerts = verts.clone()
        undoStack.clear()
        updateMatrix()
        brightness = 0f
        onHistoryChanged?.invoke()
        invalidate()
    }

    fun undo() {
        if (undoStack.isEmpty()) return
        verts = undoStack.removeLast()
        onHistoryChanged?.invoke()
        invalidate()
    }

    fun reset() {
        if (!hasImage) return
        if (!verts.contentEquals(origVerts)) {
            pushUndo()
            verts = origVerts.clone()
            onHistoryChanged?.invoke()
            invalidate()
        }
    }

    /** Renders the liquified image (with brightness) at the bitmap's own resolution. */
    fun renderResult(): Bitmap? {
        val src = bitmap ?: return null
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmapMesh(src, cols, rows, verts, 0, null, 0, bitmapPaint)
        if (brightness != 0f) {
            val lut = buildLut(brightness / 100f)
            val w = out.width
            val h = out.height
            val strip = IntArray(w * 256)
            var y = 0
            while (y < h) {
                val n = min(256, h - y)
                out.getPixels(strip, 0, w, 0, y, w, n)
                applyLut(strip, strip, w * n, lut)
                out.setPixels(strip, 0, w, 0, y, w, n)
                y += n
            }
        }
        return out
    }

    private fun pushUndo() {
        undoStack.addLast(verts.clone())
        if (undoStack.size > 30) undoStack.removeFirst()
    }

    /** Resets zoom/pan so the whole image fits the view. */
    private fun updateMatrix() {
        val bm = bitmap ?: return
        if (width == 0 || height == 0) return
        val src = RectF(0f, 0f, bm.width.toFloat(), bm.height.toFloat())
        val dst = RectF(0f, 0f, width.toFloat(), height.toFloat())
        viewMatrix.setRectToRect(src, dst, Matrix.ScaleToFit.CENTER)
        refreshMatrix()
        fitScale = scale
    }

    private fun refreshMatrix() {
        viewMatrix.invert(inverse)
        val v = FloatArray(9)
        viewMatrix.getValues(v)
        scale = v[Matrix.MSCALE_X]
    }

    /** Keeps the image from being dragged out of view (centers it when smaller than the view). */
    private fun clampMatrix() {
        val bm = bitmap ?: return
        val r = RectF(0f, 0f, bm.width.toFloat(), bm.height.toFloat())
        viewMatrix.mapRect(r)
        var dx = 0f
        var dy = 0f
        if (r.width() <= width) dx = (width - r.width()) / 2f - r.left
        else if (r.left > 0f) dx = -r.left
        else if (r.right < width) dx = width - r.right
        if (r.height() <= height) dy = (height - r.height()) / 2f - r.top
        else if (r.top > 0f) dy = -r.top
        else if (r.bottom < height) dy = height - r.bottom
        viewMatrix.postTranslate(dx, dy)
        refreshMatrix()
    }

    private fun focusOf(e: MotionEvent, skip: Int = -1): FloatArray {
        var sx = 0f
        var sy = 0f
        var n = 0
        for (i in 0 until e.pointerCount) {
            if (i == skip) continue
            sx += e.getX(i); sy += e.getY(i); n++
        }
        return if (n == 0) floatArrayOf(lastFocusX, lastFocusY) else floatArrayOf(sx / n, sy / n)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateMatrix()
    }

    override fun onDraw(canvas: Canvas) {
        val bm = bitmap
        if (bm != null) {
            canvas.save()
            canvas.concat(viewMatrix)
            val tex = if (showOriginal) bm else (displayBitmap ?: bm)
            canvas.drawBitmapMesh(
                tex, cols, rows,
                if (showOriginal) origVerts else verts,
                0, null, 0, bitmapPaint
            )
            canvas.restore()
        }

        val r = brushRadiusDp * resources.displayMetrics.density
        if (touching) {
            drawBrush(canvas, touchX, touchY, r)
        } else if (previewVisible) {
            drawBrush(canvas, width / 2f, height / 2f, r)
        }
    }

    private fun buildLut(b: Float): IntArray = IntArray(256) { i ->
        val x = i / 255f
        val y = x * (1f + b * (1f - x))
        (y * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    private fun applyLut(src: IntArray, dst: IntArray, n: Int, lut: IntArray) {
        for (i in 0 until n) {
            val c = src[i]
            dst[i] = (c and -0x1000000) or
                (lut[(c shr 16) and 0xFF] shl 16) or
                (lut[(c shr 8) and 0xFF] shl 8) or
                lut[c and 0xFF]
        }
    }

    /** Outer ring = brush edge, faint inner ring = area that moves at full strength. */
    private fun drawBrush(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        canvas.drawCircle(cx, cy, r, ringShadow)
        canvas.drawCircle(cx, cy, r, ringPaint)
        canvas.drawCircle(cx, cy, r * INNER, innerShadow)
        canvas.drawCircle(cx, cy, r * INNER, innerPaint)
        canvas.drawCircle(cx, cy, 2.5f * resources.displayMetrics.density, dotPaint)
    }

    private fun toBitmap(x: Float, y: Float): FloatArray {
        val p = floatArrayOf(x, y)
        inverse.mapPoints(p)
        return p
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null) return false
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gesturing = false
                parent?.requestDisallowInterceptTouchEvent(true)
                pushUndo()
                touching = true
                touchX = event.x
                touchY = event.y
                val p = toBitmap(event.x, event.y)
                lastBx = p[0]; lastBy = p[1]
                invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!gesturing) {
                    gesturing = true
                    if (touching) {
                        // A second finger means zoom/pan, not a brush stroke: drop the stroke.
                        if (undoStack.isNotEmpty()) verts = undoStack.removeLast()
                        touching = false
                        onHistoryChanged?.invoke()
                    }
                }
                val f = focusOf(event)
                lastFocusX = f[0]; lastFocusY = f[1]
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (gesturing) {
                    if (event.pointerCount >= 2) {
                        val f = focusOf(event)
                        viewMatrix.postTranslate(f[0] - lastFocusX, f[1] - lastFocusY)
                        lastFocusX = f[0]; lastFocusY = f[1]
                        clampMatrix()
                        invalidate()
                    }
                } else {
                    for (i in 0 until event.historySize) {
                        val p = toBitmap(event.getHistoricalX(i), event.getHistoricalY(i))
                        push(p[0], p[1])
                    }
                    val p = toBitmap(event.x, event.y)
                    push(p[0], p[1])
                    touchX = event.x
                    touchY = event.y
                    invalidate()
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // Recompute the focus without the lifted finger so the view doesn't jump.
                val f = focusOf(event, skip = event.actionIndex)
                lastFocusX = f[0]; lastFocusY = f[1]
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (touching) {
                    touching = false
                    onHistoryChanged?.invoke()
                }
                gesturing = false
                invalidate()
            }
        }
        return true
    }

    /**
     * Pushes the brush area from the last point to (tx, ty), in bitmap coordinates.
     * Long moves are split into small steps so the mesh never folds over itself.
     */
    private fun push(tx: Float, ty: Float) {
        val dx = tx - lastBx
        val dy = ty - lastBy
        val len = sqrt(dx * dx + dy * dy)
        if (len == 0f) return
        val radius = brushRadiusDp * resources.displayMetrics.density / scale
        val steps = ceil(len / (radius * 0.15f)).toInt().coerceIn(1, 40)
        val sx = dx / steps
        val sy = dy / steps
        repeat(steps) { applyStep(sx, sy, radius) }
        lastBx = tx
        lastBy = ty
    }

    /**
     * One small push centred on (lastBx, lastBy). Falloff is a feathered "flat top":
     * full strength inside [INNER] * radius, then a smoothstep down to 0 at the rim,
     * so the whole brush area moves as one soft block (no pointy peak in the middle).
     */
    private fun applyStep(sx: Float, sy: Float, radius: Float) {
        val bm = bitmap ?: return
        val r2 = radius * radius
        val maxX = bm.width.toFloat()
        val maxY = bm.height.toFloat()

        val cellW = maxX / cols
        val cellH = maxY / rows
        val x0 = ((lastBx - radius) / cellW).toInt().coerceIn(0, cols)
        val x1 = ceil((lastBx + radius) / cellW).toInt().coerceIn(0, cols)
        val y0 = ((lastBy - radius) / cellH).toInt().coerceIn(0, rows)
        val y1 = ceil((lastBy + radius) / cellH).toInt().coerceIn(0, rows)

        for (y in y0..y1) {
            for (x in x0..x1) {
                val idx = (y * (cols + 1) + x) * 2
                val vx = verts[idx] - lastBx
                val vy = verts[idx + 1] - lastBy
                val d2 = vx * vx + vy * vy
                if (d2 >= r2) continue
                val u = (sqrt(d2) / radius - INNER) / (1f - INNER)
                val t = u.coerceIn(0f, 1f)
                val w = (1f - t * t * (3f - 2f * t)) * strength
                verts[idx] = min(maxX, max(0f, verts[idx] + sx * w))
                verts[idx + 1] = min(maxY, max(0f, verts[idx + 1] + sy * w))
            }
        }
        lastBx += sx
        lastBy += sy
    }

    private companion object {
        /** Fraction of the brush radius that moves at full strength. */
        const val INNER = 0.5f

        /** Long side of the downscaled copy used for the live brightness preview. */
        const val PREVIEW_SIDE = 1600f
    }
}
