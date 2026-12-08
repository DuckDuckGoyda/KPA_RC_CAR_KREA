package com.rccar.controller.core

import kotlin.math.abs

/**
 * Driving math (rc_controller/control/drive.py): ramping and mixing into command values.
 *
 * throttle and steer are normalised to -1..1 (+ = forward / right). [mix] turns them into the
 * integers the drive templates use: {speed} {angle} for servo steering, {left} {right} for
 * differential drive.
 */
private fun clamp(value: Double, lo: Double = -1.0, hi: Double = 1.0) = maxOf(lo, minOf(hi, value))

private fun approach(current: Double, target: Double, step: Double): Double =
    if (current < target) minOf(current + step, target) else maxOf(current - step, target)

/** Python's round(): halves go to the even neighbour. */
fun pyRound(x: Double): Long = Math.rint(x).toLong()

class DriveModel(
    var accel: Double = 2.0,
    var decel: Double = 3.0,
    var steerRate: Double = 5.0,
    var centerRate: Double = 8.0,
) {
    var throttle = 0.0
        private set
    var steer = 0.0
        private set

    /**
     * Take the profile's rates, scaled by the user's sensitivity; keeps the current position.
     * A higher throttle sensitivity also releases faster, but a lower one never makes letting go
     * slower than the profile says.
     */
    fun configure(settings: DriveSettings, throttleGain: Double = 1.0, steerGain: Double = 1.0) {
        accel = settings.accel * throttleGain
        decel = settings.decel * maxOf(1.0, throttleGain)
        steerRate = settings.steerRate * steerGain
        centerRate = settings.centerRate * steerGain
    }

    fun reset() {
        throttle = 0.0
        steer = 0.0
    }

    /** Jump straight to a value (analog input needs no ramp). */
    fun set(throttle: Double, steer: Double) {
        this.throttle = clamp(throttle)
        this.steer = clamp(steer)
    }

    fun update(targetThrottle: Double, targetSteer: Double, dt: Double) {
        val tt = clamp(targetThrottle)
        val ts = clamp(targetSteer)
        val t = throttle
        throttle = when {
            t * tt < 0 -> approach(t, 0.0, decel * dt) // reversing: bleed off speed first, at the braking rate
            abs(tt) > abs(t) -> approach(t, tt, accel * dt)
            else -> approach(t, tt, decel * dt)
        }
        val rate = if (ts == 0.0) centerRate else steerRate
        steer = approach(steer, ts, rate * dt)
    }

    val idle: Boolean get() = throttle == 0.0 && steer == 0.0

    companion object {
        fun fromSettings(settings: DriveSettings, throttleGain: Double = 1.0, steerGain: Double = 1.0) =
            DriveModel().also { it.configure(settings, throttleGain, steerGain) }
    }
}

data class DriveValues(
    val speed: Long = 0,
    val angle: Long = 0,
    val left: Long = 0,
    val right: Long = 0,
    val throttle: Double = 0.0,
    val steer: Double = 0.0,
) {
    val isZero: Boolean get() = speed == 0L && angle == 0L && left == 0L && right == 0L

    fun templateValues(): Map<String, Long> = linkedMapOf("speed" to speed, "angle" to angle, "left" to left, "right" to right)
}

fun mix(throttle: Double, steer: Double, settings: DriveSettings, speedLimit: Double = 1.0): DriveValues {
    val t = clamp(throttle)
    val s = clamp(steer)
    val limit = clamp(speedLimit, 0.0, 1.0)
    val speedSign = if (settings.invertSpeed) -1 else 1
    val angleSign = if (settings.invertAngle) -1 else 1

    val speed = pyRound(t * limit * settings.maxSpeed) * speedSign
    val angle = pyRound(s * settings.maxAngle) * angleSign

    // Differential: left = throttle + steer, right = throttle - steer,
    // scaled back into range so full throttle + full steer keeps its ratio.
    val leftF = t + s * angleSign
    val rightF = t - s * angleSign
    val peak = maxOf(1.0, abs(leftF), abs(rightF))
    val left = pyRound(leftF / peak * limit * settings.maxSpeed) * speedSign
    val right = pyRound(rightF / peak * limit * settings.maxSpeed) * speedSign

    return DriveValues(speed = speed, angle = angle, left = left, right = right, throttle = t, steer = s)
}

/** Gamepad axes, all -1..1 except the triggers (0..1); + = right / up. */
data class GamepadState(
    val lt: Double = 0.0,
    val rt: Double = 0.0,
    val lx: Double = 0.0,
    val ly: Double = 0.0,
    val rx: Double = 0.0,
    val ry: Double = 0.0,
)

fun applyDeadzone(value: Double, deadzone: Double): Double {
    val magnitude = abs(value)
    if (magnitude <= deadzone) return 0.0
    val scaled = (magnitude - deadzone) / (1.0 - deadzone)
    return minOf(1.0, scaled) * (if (value > 0) 1 else -1)
}

/** Gamepad state -> (throttle, steer), both -1..1 (rc_controller/runtime/gamepad.py). */
fun mapGamepad(state: GamepadState, settings: GamepadSettings): Pair<Double, Double> {
    val dz = settings.deadzone
    val throttle = when (settings.throttle) {
        // Triggers and the left stick's vertical both work, whichever the driver reaches for.
        "auto" -> applyDeadzone(state.rt, dz) - applyDeadzone(state.lt, dz) + applyDeadzone(state.ly, dz)
        "triggers" -> applyDeadzone(state.rt, dz) - applyDeadzone(state.lt, dz)
        "left_stick" -> applyDeadzone(state.ly, dz)
        else -> applyDeadzone(state.ry, dz)
    }
    val axis = if (settings.steering == "left_stick") state.lx else state.rx
    return clamp(throttle) to applyDeadzone(axis, dz)
}
