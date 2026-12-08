package com.rccar.controller.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.TypedValue
import android.view.HapticFeedbackConstants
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
 * The drive pad: put a finger anywhere on it and that point becomes the centre; dragging up/down
 * is throttle, left/right is steering, both at once. Letting go returns to zero.
 */
class StickView(context: Context) : View(context) {
    /** throttle (+ = forward), steer (+ = right), both -1..1. */
    var onMove: ((Double, Double) -> Unit)? = null
    var accent = Palette.TEAL

    private var pointerId = -1
    private var originX = 0f
    private var originY = 0f
    private var x = 0.0
    private var y = 0.0
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
        color = Palette.GREY
    }

    val active: Boolean get() = pointerId != -1

    /** Finger travel for full speed or full lock. */
    private fun travel(): Float = (min(width, height) * 0.3f).coerceIn(48 * density, 110 * density)

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // A drag that starts near the screen's side must steer, not trigger the system's back gesture.
        if (Build.VERSION.SDK_INT >= 29) systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
    }

    /** Let go programmatically (app paused, emergency stop): the finger must lift and touch again. */
    fun reset() {
        pointerId = -1
        set(0.0, 0.0)
        invalidate()
    }

    private fun set(nx: Double, ny: Double) {
        if (nx == x && ny == y) return
        x = nx
        y = ny
        invalidate()
        onMove?.invoke(y, x)
    }

    private fun follow(px: Float, py: Float) {
        val r = travel()
        var nx = ((px - originX) / r).toDouble()
        var ny = ((originY - py) / r).toDouble()
        val length = hypot(nx, ny)
        if (length > 1) {
            nx /= length
            ny /= length
        }
        set(nx, ny)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (pointerId == -1) {
                    val index = event.actionIndex
                    pointerId = event.getPointerId(index)
                    originX = event.getX(index)
                    originY = event.getY(index)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    invalidate()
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
        val corner = 16 * density
        fill.color = Palette.PANEL
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), corner, corner, fill)
        stroke.color = Palette.MID
        stroke.strokeWidth = density
        canvas.drawRoundRect(density, density, width - density, height - density, corner, corner, stroke)

        if (!active) {
            val cy = height / 2f
            canvas.drawText("Коснитесь и ведите пальцем", width / 2f, cy - text.descent(), text)
            canvas.drawText("вверх — вперёд, в стороны — руль", width / 2f, cy - text.ascent() + 4 * density, text)
            return
        }
        val r = travel()
        stroke.color = Palette.MID
        stroke.strokeWidth = 2 * density
        canvas.drawCircle(originX, originY, r, stroke)
        val kx = originX + (x * r).toFloat()
        val ky = originY - (y * r).toFloat()
        stroke.color = accent
        stroke.strokeWidth = 3 * density
        canvas.drawLine(originX, originY, kx, ky, stroke)
        fill.color = accent
        canvas.drawCircle(kx, ky, 22 * density, fill)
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
