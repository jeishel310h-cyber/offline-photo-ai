package com.offlinephoto.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/** Shows the photo, lets the finger paint a mask, and shows a before/after split. */
class EditorView(context: Context) : View(context) {
    var image: Bitmap? = null
        private set
    private var before: Bitmap? = null
    var mask: Bitmap? = null
        private set
    private val strokes = ArrayList<Pair<Path, Float>>()
    private var current: Path? = null
    private val area = RectF()
    private var split = 0.5f
    var busy = false
    var compare = false
        set(value) {
            field = value
            invalidate()
        }
    var brush = 40f

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val overlay = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 140 }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.RED
    }
    private val line = Paint().apply {
        color = Color.WHITE
        strokeWidth = 6f
        textSize = 42f
    }

    fun show(after: Bitmap, original: Bitmap) {
        image = after
        before = original
        mask = Bitmap.createBitmap(after.width, after.height, Bitmap.Config.ARGB_8888)
        strokes.clear()
        current = null
        invalidate()
    }

    fun hasMask() = strokes.isNotEmpty()

    fun undoStroke() {
        if (strokes.isEmpty()) return
        strokes.removeAt(strokes.lastIndex)
        redraw()
    }

    private fun redraw() {
        val target = mask ?: return
        target.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(target)
        for ((path, width) in strokes) {
            stroke.strokeWidth = width
            canvas.drawPath(path, stroke)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val img = image ?: return
        val scale = min(width.toFloat() / img.width, height.toFloat() / img.height)
        val w = img.width * scale
        val h = img.height * scale
        area.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        canvas.drawBitmap(img, null, area, bitmapPaint)
        val old = before
        if (compare && old != null) {
            val x = area.left + area.width() * split
            canvas.save()
            canvas.clipRect(x, area.top, area.right, area.bottom)
            canvas.drawColor(Color.BLACK, PorterDuff.Mode.SRC)
            canvas.drawBitmap(old, null, area, bitmapPaint)
            canvas.restore()
            canvas.drawLine(x, area.top, x, area.bottom, line)
            canvas.drawText("بعد", area.left + 20, area.top + 50, line)
            canvas.drawText("قبل", area.right - 90, area.top + 50, line)
        } else {
            mask?.let { canvas.drawBitmap(it, null, area, overlay) }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val img = image ?: return false
        if (area.width() <= 0) return false
        if (compare) {
            split = ((event.x - area.left) / area.width()).coerceIn(0f, 1f)
            invalidate()
            return true
        }
        if (busy) return false
        val x = (event.x - area.left) * img.width / area.width()
        val y = (event.y - area.top) * img.height / area.height()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val path = Path()
                path.moveTo(x, y)
                path.lineTo(x + 0.1f, y)
                current = path
                strokes.add(path to brush * img.width / area.width())
                redraw()
            }
            MotionEvent.ACTION_MOVE -> current?.let {
                it.lineTo(x, y)
                redraw()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> current = null
        }
        return true
    }
}
