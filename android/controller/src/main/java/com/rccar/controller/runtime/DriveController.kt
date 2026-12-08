package com.rccar.controller.runtime

import com.rccar.controller.core.CommandException
import com.rccar.controller.core.DriveModel
import com.rccar.controller.core.DriveValues
import com.rccar.controller.core.Profile
import com.rccar.controller.core.mix
import com.rccar.controller.core.renderTemplate
import kotlin.math.abs

/**
 * Turns keyboard / touch / gamepad / macro input into drive commands on the link
 * (rc_controller/runtime/drive_controller.py).
 *
 * Priority: a running macro > held keyboard keys > on-screen sticks > gamepad. Any human input
 * while a macro runs raises [userInput] so the macro can abort itself.
 *
 * Send policy: a drive command goes out when its rendered text changes, but no more often than
 * every min_interval_ms (a ramp changes the values on every tick; only the latest one is sent).
 * A stop (all zeros) is never held back. While the car is moving the command is repeated every
 * resend_ms (so a firmware watchdog keeps getting fed). When idle nothing is sent.
 *
 * Every input goes through the ramp; the user's sensitivity setting scales the profile's ramp
 * rates for throttle and steering separately.
 */
val DRIVE_ACTIONS = listOf("forward", "backward", "left", "right")
const val DRIVE_TICK_MS = 20L
const val ANALOG_ACTIVE = 0.02

/** source: "idle" | "keyboard" | "touch" | "gamepad" | "macro" */
data class DriveOutput(val values: DriveValues, val source: String)

private class MacroCommand(val mode: String, val throttle: Double = 0.0, val steer: Double = 0.0, val lines: List<String> = emptyList())

/** An analog input (sticks): its position, and whether it is ignored until it returns to neutral. */
private class Analog {
    var throttle = 0.0
    var steer = 0.0
    var latched = false

    val deflected: Boolean get() = maxOf(abs(throttle), abs(steer)) > ANALOG_ACTIVE
    val active: Boolean get() = !latched && deflected
}

class DriveController(private val link: LinkManager, profile: Profile, private val scheduler: Scheduler) {
    val outputChanged = Signal<DriveOutput>()
    val keysChanged = Signal<Set<String>>()
    val userInput = Signal<Unit>() // a human touched the controls
    val emergency = Signal<Unit>() // emergency stop was triggered

    private var profile = profile
    private var throttleGain = 1.0
    private var steerGain = 1.0
    private var model = DriveModel.fromSettings(profile.drive)
    private val held = linkedSetOf<String>()
    private val analog = linkedMapOf("touch" to Analog(), "gamepad" to Analog()) // in priority order
    private var macro: MacroCommand? = null
    var speedLimit = 1.0
        private set
    var output = DriveOutput(DriveValues(), "idle")
        private set
    private var lastSource = "idle"
    private var lastLines: List<String>? = zeroLines()
    private var lastSend = -1e12
    private var lastTick = scheduler.nowMs()

    private val timer = Timer(scheduler, intervalMs = DRIVE_TICK_MS) { tick() }

    init {
        timer.start()
        link.stateChanged.connect { state ->
            // A new session starts from "stopped"; nothing is sent until there is input.
            if (state == LinkState.OPEN) lastLines = zeroLines()
        }
    }

    val heldKeys: Set<String> get() = held.toSet()

    // ------------------------------------------------------------------ inputs

    fun setProfile(profile: Profile) {
        this.profile = profile
        model = DriveModel.fromSettings(profile.drive, throttleGain, steerGain)
        lastLines = zeroLines()
    }

    fun press(action: String) {
        if (action == "stop") {
            emergencyStop()
            return
        }
        if (action in DRIVE_ACTIONS && action !in held) {
            held.add(action)
            keysChanged.emit(heldKeys)
            userInput.emit(Unit)
        }
    }

    fun release(action: String) {
        if (held.remove(action)) keysChanged.emit(heldKeys)
    }

    fun releaseAll() {
        if (held.isNotEmpty()) {
            held.clear()
            keysChanged.emit(heldKeys)
        }
    }

    fun setGamepad(throttle: Double, steer: Double) = setAnalog("gamepad", throttle, steer)

    /** The on-screen sticks. */
    fun setTouch(throttle: Double, steer: Double) = setAnalog("touch", throttle, steer)

    private fun setAnalog(name: String, throttle: Double, steer: Double) {
        val input = analog.getValue(name)
        val wasDeflected = input.deflected
        input.throttle = throttle
        input.steer = steer
        if (input.latched) {
            if (!input.deflected) input.latched = false // back at neutral: accept input again
            return
        }
        if (input.deflected && !wasDeflected) userInput.emit(Unit)
    }

    fun setSpeedLimit(fraction: Double) {
        speedLimit = fraction.coerceIn(0.0, 1.0)
    }

    /** Multipliers for the profile's ramp rates (1.0 = as in the profile). */
    fun setSensitivity(throttle: Double, steer: Double) {
        throttleGain = maxOf(0.01, throttle)
        steerGain = maxOf(0.01, steer)
        model.configure(profile.drive, throttleGain, steerGain)
    }

    fun emergencyStop() {
        releaseAll()
        model.reset()
        macro = null
        // Keep ignoring a stick that is still deflected until it is released.
        for (input in analog.values) input.latched = input.deflected
        lastLines = zeroLines()
        link.emergencyStop()
        setOutput(DriveOutput(DriveValues(), "idle"))
        emergency.emit(Unit)
    }

    // ------------------------------------------------------------------ macro API

    fun macroDrive(throttle: Double, steer: Double) {
        macro = MacroCommand("drive", throttle, steer)
    }

    fun macroFixed(lines: List<String>) {
        macro = MacroCommand("fixed", lines = lines)
    }

    fun macroIdle() {
        macro = MacroCommand("idle")
    }

    /** End of macro: return control to the user and make sure the car stops. */
    fun macroRelease() {
        if (macro == null) return
        macro = null
        model.reset()
        lastLines = null // forces the zero command out on the next tick
    }

    // ------------------------------------------------------------------ loop

    private fun tick() {
        val now = scheduler.nowMs()
        val dt = minOf((now - lastTick) / 1000.0, 0.1)
        lastTick = now
        val settings = profile.drive

        val values: DriveValues
        val lines: List<String>?
        val active: Boolean
        val source: String
        val m = macro
        if (m != null) {
            when (m.mode) {
                "drive" -> {
                    model.set(m.throttle, m.steer)
                    values = mix(model.throttle, model.steer, settings, speedLimit)
                    lines = render(values)
                    active = !values.isZero
                }
                "fixed" -> {
                    values = DriveValues()
                    lines = m.lines
                    active = true
                }
                else -> {
                    values = DriveValues()
                    lines = null
                    active = false
                }
            }
            source = "macro"
        } else {
            val activeAnalog = analog.entries.firstOrNull { it.value.active }
            if (held.isNotEmpty()) {
                val targetT = (if ("forward" in held) 1.0 else 0.0) - (if ("backward" in held) 1.0 else 0.0)
                val targetS = (if ("right" in held) 1.0 else 0.0) - (if ("left" in held) 1.0 else 0.0)
                model.update(targetT, targetS, dt)
                source = "keyboard"
            } else if (activeAnalog != null || lastSource in analog.keys) {
                // Ramp toward the stick, and back to neutral once it is released.
                val name = activeAnalog?.key ?: lastSource
                val input = activeAnalog?.value
                model.update(input?.throttle ?: 0.0, input?.steer ?: 0.0, dt)
                source = if (!model.idle) name else "idle"
            } else {
                model.update(0.0, 0.0, dt) // keyboard released: ramp down
                source = if (!model.idle) "keyboard" else "idle"
            }
            values = mix(model.throttle, model.steer, settings, speedLimit)
            lines = render(values)
            active = !values.isZero
        }

        lastSource = source
        setOutput(DriveOutput(values, if (!values.isZero || source == "macro") source else "idle"))
        if (lines != null) maybeSend(lines, active, values.isZero, now, if (macro != null) "macro" else "drive")
    }

    private fun maybeSend(lines: List<String>, active: Boolean, stopping: Boolean, now: Double, source: String) {
        if (!link.isOpen || link.paused) return
        val settings = profile.drive
        val elapsedMs = now - lastSend
        val ready = if (lines != lastLines) stopping || elapsedMs >= settings.minIntervalMs else active && elapsedMs >= settings.resendMs
        if (!ready) return
        for ((i, line) in lines.withIndex()) {
            try {
                link.sendCommand(line, source, coalesce = "drive$i", retries = 0)
            } catch (e: CommandException) {
                return
            } catch (e: NotConnectedException) {
                return
            }
        }
        lastLines = lines
        lastSend = now
    }

    private fun render(values: DriveValues): List<String> = profile.drive.command.map { renderTemplate(it, values.templateValues()) }

    private fun zeroLines(): List<String> = render(DriveValues())

    private fun setOutput(output: DriveOutput) {
        if (output != this.output) {
            this.output = output
            outputChanged.emit(output)
        }
    }

    fun dispose() {
        timer.stop()
    }
}
