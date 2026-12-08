package com.rccar.controller.ui

import android.content.Context
import android.graphics.Typeface
import android.text.Html
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import com.rccar.controller.core.Profile
import com.rccar.controller.runtime.DriveOutput

const val SENSITIVITY_MIN = 10 // percent of the profile's ramp rates
const val SENSITIVITY_MAX = 300

private val SOURCE_NAMES = mapOf(
    "idle" to "—", "keyboard" to "клавиатура", "touch" to "экран", "gamepad" to "геймпад", "macro" to "макрос",
)
private val SOURCE_COLORS = mapOf(
    "keyboard" to Palette.BLUE, "touch" to Palette.TEAL, "gamepad" to Palette.GREEN, "macro" to Palette.PURPLE,
)

/** Title, value and a slider in [step]s (PercentSetting in drive_panel.py). */
class PercentSetting(context: Context, title: String, private val lo: Int, private val hi: Int, private val step: Int) :
    LinearLayout(context) {
    var onChange: (Int) -> Unit = {}
    private val valueLabel = context.label("", 14f, bold = true)
    private val detail = context.hint("")
    private val seek = SeekBar(context)

    init {
        orientation = VERTICAL
        val header = context.horizontal()
        header.add(context.label(title), 0, WRAP, 1f)
        header.add(valueLabel)
        add(header)
        add(seek)
        add(detail)
        detail.visibility = View.GONE
        seek.max = (hi - lo) / step
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                valueLabel.text = "${value} %"
                if (fromUser) onChange(value)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
    }

    val value: Int get() = lo + seek.progress * step

    /** Set without calling [onChange]. */
    fun setValue(percent: Int) {
        seek.progress = ((percent.coerceIn(lo, hi) - lo + step / 2) / step)
        valueLabel.text = "${value} %"
    }

    fun setDetail(text: String) {
        detail.text = text
        detail.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }
}

class DrivePanel(context: Context) : FrameLayout(context) {
    var onStop: () -> Unit = {}
    var onSpeedLimit: (Double) -> Unit = {}
    var onSensitivity: (Double, Double) -> Unit = { _, _ -> }
    var onTouch: (Double, Double) -> Unit = { _, _ -> }

    private var mode = "speed_angle"
    private var accel = 2.0
    private var steerRate = 5.0
    private var landscape = false

    private val indicator = DriveIndicator(context)
    private val valuesLabel = context.label("", 16f).apply { gravity = Gravity.CENTER }
    private val sourceLabel = context.hint("").apply { gravity = Gravity.CENTER }
    private val stick = StickView(context)
    private val stopButton: Button
    private val speedLimit = PercentSetting(context, "Ограничение скорости", 5, 100, 5)
    private val throttleSens = PercentSetting(context, "Чувствительность газа", SENSITIVITY_MIN, SENSITIVITY_MAX, 10)
    private val steerSens = PercentSetting(context, "Чувствительность руля", SENSITIVITY_MIN, SENSITIVITY_MAX, 10)
    private val moreButton: Button
    private val moreBox: LinearLayout

    init {
        stopButton = Button(context).apply {
            text = "СТОП"
            isAllCaps = false
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), rounded(Palette.RED_DARK, context.dp(10).toFloat()))
                addState(intArrayOf(), rounded(Palette.RED, context.dp(10).toFloat()))
            }
            onPress {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onStop()
            }
        }
        stick.onMove = { throttle, steer -> onTouch(throttle, steer) }
        speedLimit.onChange = { onSpeedLimit(it / 100.0) }
        throttleSens.onChange = { sensitivityChanged() }
        steerSens.onChange = { sensitivityChanged() }
        moreBox = context.vertical().apply {
            add(throttleSens)
            add(steerSens)
            visibility = View.GONE
        }
        moreButton = context.button("Чувствительность ▾") {
            val show = moreBox.visibility != View.VISIBLE
            moreBox.visibility = if (show) View.VISIBLE else View.GONE
            moreButton.text = if (show) "Чувствительность ▴" else "Чувствительность ▾"
        }
        arrange()
        setSpeedLimit(100)
        setSensitivity(100, 100)
        setOutput(DriveOutput(com.rccar.controller.core.DriveValues(), "idle"))
    }

    // ------------------------------------------------------------------ layout

    fun setLandscape(landscape: Boolean) {
        if (landscape != this.landscape) {
            this.landscape = landscape
            arrange()
        }
    }

    private fun arrange() {
        val ctx = context
        for (v in listOf(indicator, valuesLabel, sourceLabel, stick, stopButton, speedLimit, moreButton, moreBox)) v.detach()
        removeAllViews()
        val pad = ctx.dp(8)
        val stopHeight = ctx.dp(60)
        val settings = ctx.vertical().apply {
            add(speedLimit)
            add(moreButton, WRAP)
            add(moreBox)
        }
        val status = ctx.vertical().apply {
            gravity = Gravity.CENTER
            add(valuesLabel)
            add(sourceLabel)
        }
        if (landscape) {
            // Pad on the left for the thumb, everything else on the right.
            val root = ctx.horizontal(pad)
            root.gravity = Gravity.FILL
            val side = ctx.vertical()
            // The indicator and the settings share what the status and STOP leave; on a short
            // screen the settings scroll instead of squeezing the indicator away.
            indicator.minimumHeight = ctx.dp(70)
            side.add(indicator, MATCH, 0, 1f)
            side.add(status)
            side.add(stopButton, MATCH, stopHeight, margin = ctx.dp(4))
            side.add(android.widget.ScrollView(ctx).apply { addView(settings) }, MATCH, 0, 1f)
            root.add(stick, 0, MATCH, 1.4f, margin = ctx.dp(4))
            keepOffScreenEdge(stick, left = true, right = false)
            root.add(side, 0, MATCH, 1f)
            addView(root, LayoutParams(MATCH, MATCH))
        } else {
            val root = ctx.vertical(pad)
            val top = ctx.horizontal()
            indicator.minimumHeight = 0
            top.add(indicator, 0, ctx.dp(110), 1f)
            top.add(status, 0, WRAP, 1.3f)
            root.add(top)
            root.add(stick, MATCH, 0, 1f, margin = ctx.dp(4))
            keepOffScreenEdge(stick, left = true, right = true)
            root.add(stopButton, MATCH, stopHeight, margin = ctx.dp(4))
            root.add(settings)
            addView(root, LayoutParams(MATCH, MATCH))
        }
    }

    /** A touch that lands in the system's edge strip is a back gesture, not driving: keep the pad clear of it. */
    private fun keepOffScreenEdge(view: View, left: Boolean, right: Boolean) {
        val params = view.layoutParams as android.view.ViewGroup.MarginLayoutParams
        val edge = context.dp(16)
        if (left) params.leftMargin = edge
        if (right) params.rightMargin = edge
        view.layoutParams = params
    }

    // ------------------------------------------------------------------ updates

    fun setProfile(profile: Profile) {
        mode = profile.drive.mode
        accel = profile.drive.accel
        steerRate = profile.drive.steerRate
        updateSensitivityLabels()
    }

    fun setOutput(output: DriveOutput) {
        val values = output.values
        indicator.setValues(values.throttle, values.steer, SOURCE_COLORS[output.source] ?: Palette.GREY)
        val html = if (mode == "differential") {
            "Левый борт: <b>${values.left}</b> &nbsp; Правый: <b>${values.right}</b>"
        } else {
            "Скорость: <b>${values.speed}</b> &nbsp; Угол: <b>${values.angle}</b>"
        }
        valuesLabel.text = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY)
        sourceLabel.text = "Источник: ${SOURCE_NAMES[output.source] ?: output.source}"
    }

    /** Let go of the pad (app paused, emergency stop): the finger has to lift and touch again. */
    fun releaseStick() = stick.reset()

    fun setSpeedLimit(percent: Int) {
        speedLimit.setValue(percent)
        onSpeedLimit(speedLimit.value / 100.0)
    }

    val speedLimitPercent: Int get() = speedLimit.value
    val throttlePercent: Int get() = throttleSens.value
    val steerPercent: Int get() = steerSens.value

    fun setSensitivity(throttlePercent: Int, steerPercent: Int) {
        throttleSens.setValue(throttlePercent)
        steerSens.setValue(steerPercent)
        sensitivityChanged()
    }

    private fun sensitivityChanged() {
        updateSensitivityLabels()
        onSensitivity(throttleSens.value / 100.0, steerSens.value / 100.0)
    }

    private fun updateSensitivityLabels() {
        val toFull = 1 / (accel * throttleSens.value / 100)
        val toLock = 1 / (steerRate * steerSens.value / 100)
        throttleSens.setDetail("до максимума за ${"%.2f".format(java.util.Locale.US, toFull).replace(".", ",")} с")
        steerSens.setDetail("до упора за ${"%.2f".format(java.util.Locale.US, toLock).replace(".", ",")} с")
    }
}
