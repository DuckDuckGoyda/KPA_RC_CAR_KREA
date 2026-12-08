package com.rccar.controller.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/** Crosshair with a dot: vertical = throttle, horizontal = steering (DriveIndicator in drive_panel.py). */
class DriveIndicator(context: Context) : View(context) {
    private var throttle = 0.0
    private var steer = 0.0
    private var color = Palette.GREY
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        color = Palette.TEXT
    }
    private val dash = DashPathEffect(floatArrayOf(4 * density, 4 * density), 0f)

    fun setValues(throttle: Double, steer: Double, color: Int) {
        if (throttle == this.throttle && steer == this.steer && color == this.color) return
        this.throttle = throttle
        this.steer = steer
        this.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val side = min(width, height) - 8 * density
        if (side <= 0) return
        val rect = RectF((width - side) / 2, (height - side) / 2, (width + side) / 2, (height + side) / 2)
        val cx = rect.centerX()
        val cy = rect.centerY()

        fill.color = 0xFFFFFFFF.toInt()
        canvas.drawRoundRect(rect, 10 * density, 10 * density, fill)
        stroke.color = Palette.MID
        stroke.strokeWidth = density
        stroke.pathEffect = null
        canvas.drawRoundRect(rect, 10 * density, 10 * density, stroke)
        stroke.pathEffect = dash
        canvas.drawLine(rect.left, cy, rect.right, cy, stroke)
        canvas.drawLine(cx, rect.top, cx, rect.bottom, stroke)
        stroke.pathEffect = null

        canvas.drawText("вперёд", cx, rect.top + 4 * density - text.ascent(), text)
        canvas.drawText("назад", cx, rect.bottom - 4 * density - text.descent(), text)

        val radius = side / 2 - 12 * density
        val dx = (cx + steer * radius).toFloat()
        val dy = (cy - throttle * radius).toFloat()
        stroke.color = color
        stroke.strokeWidth = 3 * density
        canvas.drawLine(cx, cy, dx, dy, stroke)
        fill.color = color
        canvas.drawCircle(dx, dy, 9 * density, fill)
    }
}

/**
 * On-screen stick. [axis]: VERTICAL (throttle only), HORIZONTAL (steering only) or BOTH.
 * Springs back to the middle when released; each stick follows its own finger, so two can be used at once.
 */
class StickView(context: Context, var axis: Int, var title: String) : View(context) {
    /** throttle (+ = forward), steer (+ = right), both -1..1. */
    var onMove: ((Double, Double) -> Unit)? = null
    var accent = Palette.TEAL

    private var pointerId = -1
    private var x = 0.0
    private var y = 0.0
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
        color = Palette.GREY
    }

    val active: Boolean get() = pointerId != -1

    /** Let go programmatically (app paused, emergency stop). */
    fun reset() {
        pointerId = -1
        set(0.0, 0.0)
    }

    private fun set(nx: Double, ny: Double) {
        if (nx == x && ny == y) return
        x = nx
        y = ny
        invalidate()
        onMove?.invoke(y, x)
    }

    private fun knobRadius() = min(width, height) * 0.16f

    private fun track(): RectF {
        val k = knobRadius()
        val w = width.toFloat()
        val h = height.toFloat()
        return when (axis) {
            VERTICAL -> RectF(w / 2 - k * 1.2f, k * 0.4f, w / 2 + k * 1.2f, h - k * 0.4f)
            HORIZONTAL -> RectF(k * 0.4f, h / 2 - k * 1.2f, w - k * 0.4f, h / 2 + k * 1.2f)
            else -> {
                val side = min(w, h) - k * 0.8f
                RectF((w - side) / 2, (h - side) / 2, (w + side) / 2, (h + side) / 2)
            }
        }
    }

    private fun follow(px: Float, py: Float) {
        val t = track()
        val k = knobRadius()
        val rx = (t.width() / 2 - k).coerceAtLeast(1f)
        val ry = (t.height() / 2 - k).coerceAtLeast(1f)
        var nx = if (axis == VERTICAL) 0.0 else ((px - t.centerX()) / rx).toDouble()
        var ny = if (axis == HORIZONTAL) 0.0 else (-(py - t.centerY()) / ry).toDouble()
        if (axis == BOTH) {
            val r = hypot(nx, ny)
            if (r > 1) {
                nx /= r
                ny /= r
            }
        }
        set(nx.coerceIn(-1.0, 1.0), ny.coerceIn(-1.0, 1.0))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (pointerId == -1) {
                    val index = event.actionIndex
                    pointerId = event.getPointerId(index)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    follow(event.getX(index), event.getY(index))
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointerId)
                if (index >= 0) follow(event.getX(index), event.getY(index))
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == pointerId) reset()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> reset()
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (width == 0 || height == 0) return
        val t = track()
        val k = knobRadius()
        val radius = min(t.width(), t.height()) / 2
        fill.color = Palette.PANEL
        canvas.drawRoundRect(t, radius, radius, fill)
        stroke.color = Palette.MID
        stroke.strokeWidth = density
        canvas.drawRoundRect(t, radius, radius, stroke)
        if (axis != HORIZONTAL) canvas.drawLine(t.left + radius * 0.3f, t.centerY(), t.right - radius * 0.3f, t.centerY(), stroke)
        if (axis != VERTICAL) canvas.drawLine(t.centerX(), t.top + radius * 0.3f, t.centerX(), t.bottom - radius * 0.3f, stroke)

        when (axis) {
            VERTICAL -> {
                canvas.drawText("▲", t.centerX(), t.top + k * 0.9f, text)
                canvas.drawText("▼", t.centerX(), t.bottom - k * 0.5f, text)
            }
            HORIZONTAL -> {
                canvas.drawText("◀", t.left + k * 0.7f, t.centerY() - (text.ascent() + text.descent()) / 2, text)
                canvas.drawText("▶", t.right - k * 0.7f, t.centerY() - (text.ascent() + text.descent()) / 2, text)
            }
        }
        if (!active) canvas.drawText(title, width / 2f, if (axis == HORIZONTAL) t.top - 6 * density else height - 2 * density - text.descent(), text)

        val rx = t.width() / 2 - k
        val ry = t.height() / 2 - k
        val kx = t.centerX() + (x * rx).toFloat()
        val ky = t.centerY() - (y * ry).toFloat()
        fill.color = if (active) accent else Palette.GREY
        canvas.drawCircle(kx, ky, k, fill)
        stroke.color = 0x33000000
        canvas.drawCircle(kx, ky, k, stroke)
    }

    companion object {
        const val VERTICAL = 0
        const val HORIZONTAL = 1
        const val BOTH = 2
    }
}

class StatusLed(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var color = Palette.GREY

    fun setColor(color: Int) {
        if (color != this.color) {
            this.color = color
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val r = min(width, height) / 2f - 1
        paint.style = Paint.Style.FILL
        paint.color = color
        canvas.drawCircle(width / 2f, height / 2f, r, paint)
        paint.style = Paint.Style.STROKE
        paint.color = 0x40000000
        canvas.drawCircle(width / 2f, height / 2f, r, paint)
    }
}
