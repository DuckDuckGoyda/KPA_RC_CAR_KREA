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
    var onStickModeChanged: (Boolean) -> Unit = {}

    private var mode = "speed_angle"
    private var accel = 2.0
    private var steerRate = 5.0
    private var landscape = false
    var oneStick = false
        private set
    private var touchThrottle = 0.0
    private var touchSteer = 0.0

    private val indicator = DriveIndicator(context)
    private val valuesLabel = context.label("", 16f).apply { gravity = Gravity.CENTER }
    private val sourceLabel = context.hint("").apply { gravity = Gravity.CENTER }
    private val keysLabel = context.hint("").apply { gravity = Gravity.CENTER }
    private val gamepadLabel = context.hint("").apply { gravity = Gravity.CENTER }
    private val throttleStick = StickView(context, StickView.VERTICAL, "газ")
    private val steerStick = StickView(context, StickView.HORIZONTAL, "руль")
    private val bothStick = StickView(context, StickView.BOTH, "газ и руль")
    private val stopButton: Button
    private val speedLimit = PercentSetting(context, "Ограничение скорости", 5, 100, 5)
    private val throttleSens = PercentSetting(context, "Чувствительность газа", SENSITIVITY_MIN, SENSITIVITY_MAX, 10)
    private val steerSens = PercentSetting(context, "Чувствительность руля", SENSITIVITY_MIN, SENSITIVITY_MAX, 10)
    private val stickModeButton: Button
    private val moreButton: Button
    private val moreBox: LinearLayout
    private var keyNames = mapOf("forward" to "W", "backward" to "S", "left" to "A", "right" to "D")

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
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onStop()
            }
        }
        throttleStick.onMove = { t, _ -> touchThrottle = t; onTouch(touchThrottle, touchSteer) }
        steerStick.onMove = { _, s -> touchSteer = s; onTouch(touchThrottle, touchSteer) }
        bothStick.onMove = { t, s -> touchThrottle = t; touchSteer = s; onTouch(touchThrottle, touchSteer) }

        speedLimit.onChange = { onSpeedLimit(it / 100.0) }
        throttleSens.onChange = { sensitivityChanged() }
        steerSens.onChange = { sensitivityChanged() }
        stickModeButton = context.button("") { setStickMode(!oneStick); onStickModeChanged(oneStick) }
        moreBox = context.vertical().apply {
            add(throttleSens)
            add(steerSens)
            add(stickModeButton, WRAP)
            visibility = View.GONE
        }
        moreButton = context.button("Ещё настройки ▾") {
            val show = moreBox.visibility != View.VISIBLE
            moreBox.visibility = if (show) View.VISIBLE else View.GONE
            updateMoreButton()
        }
        setStickMode(false)
        setSpeedLimit(100)
        setSensitivity(100, 100)
        setOutput(DriveOutput(com.rccar.controller.core.DriveValues(), "idle"))
        setGamepadStatus(false, "")
        setKeys(emptySet())
    }

    // ------------------------------------------------------------------ layout

    fun setLandscape(landscape: Boolean) {
        if (landscape != this.landscape || childCount == 0) {
            this.landscape = landscape
            arrange()
        }
    }

    fun setStickMode(one: Boolean) {
        oneStick = one
        stickModeButton.text = if (one) "Два джойстика: газ слева, руль справа" else "Один джойстик: газ и руль вместе"
        releaseSticks()
        arrange()
    }

    private fun updateMoreButton() {
        moreButton.text = if (moreBox.visibility == View.VISIBLE) "Ещё настройки ▴" else "Ещё настройки ▾"
    }

    private fun arrange() {
        val ctx = context
        for (v in listOf(indicator, valuesLabel, sourceLabel, keysLabel, gamepadLabel, throttleStick, steerStick, bothStick,
            stopButton, speedLimit, moreButton, moreBox)) v.detach()
        removeAllViews()
        val pad = ctx.dp(8)
        val stopHeight = ctx.dp(64)

        val settings = ctx.vertical().apply {
            add(speedLimit)
            add(moreButton, WRAP)
            add(moreBox)
        }
        val status = ctx.vertical().apply {
            add(valuesLabel)
            add(sourceLabel)
            add(keysLabel)
            add(gamepadLabel)
        }
        if (landscape) {
            val root = ctx.horizontal(pad)
            root.gravity = Gravity.FILL
            val center = ctx.vertical()
            center.add(indicator, MATCH, 0, 1f)
            center.add(status)
            center.add(stopButton, MATCH, stopHeight, margin = ctx.dp(4))
            val scroll = android.widget.ScrollView(ctx).apply { addView(settings) }
            center.add(scroll, MATCH, WRAP)
            if (oneStick) {
                root.add(bothStick, 0, MATCH, 1f)
                root.add(center, 0, MATCH, 1f)
            } else {
                root.add(throttleStick, 0, MATCH, 0.8f)
                root.add(center, 0, MATCH, 1.2f)
                root.add(steerStick, 0, MATCH, 1f)
            }
            addView(root, LayoutParams(MATCH, MATCH))
        } else {
            val root = ctx.vertical(pad)
            val top = ctx.horizontal()
            top.add(indicator, 0, ctx.dp(140), 1f)
            top.add(status, 0, WRAP, 1.2f)
            root.add(top)
            root.add(stopButton, MATCH, stopHeight, margin = ctx.dp(4))
            val sticks = ctx.horizontal()
            if (oneStick) {
                sticks.add(bothStick, 0, MATCH, 1f)
            } else {
                sticks.add(throttleStick, 0, MATCH, 0.8f)
                sticks.add(steerStick, 0, MATCH, 1.2f)
            }
            root.add(sticks, MATCH, 0, 1f)
            root.add(settings)
            addView(root, LayoutParams(MATCH, MATCH))
        }
    }

    // ------------------------------------------------------------------ updates

    fun setProfile(profile: Profile) {
        mode = profile.drive.mode
        accel = profile.drive.accel
        steerRate = profile.drive.steerRate
        keyNames = profile.keys.asMap()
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

    /** Held keyboard keys (a hardware keyboard or a remote). */
    fun setKeys(held: Set<String>) {
        if (held.isEmpty()) {
            keysLabel.text = "⌨ ${keyNames["forward"]} ${keyNames["left"]} ${keyNames["backward"]} ${keyNames["right"]} — с клавиатуры"
            keysLabel.setTextColor(Palette.GREY)
        } else {
            keysLabel.text = "⌨ " + listOf("forward", "left", "backward", "right").filter { it in held }.joinToString(" ") { keyNames[it] ?: it }
            keysLabel.setTextColor(Palette.BLUE)
        }
    }

    fun setGamepadStatus(connected: Boolean, text: String) {
        gamepadLabel.text = "🎮 Геймпад: ${text.ifEmpty { "не найден" }}"
        gamepadLabel.setTextColor(if (connected) Palette.GREEN else Palette.GREY)
    }

    fun releaseSticks() {
        throttleStick.reset()
        steerStick.reset()
        bothStick.reset()
        touchThrottle = 0.0
        touchSteer = 0.0
    }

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
