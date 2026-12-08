package com.rccar.controller

import com.rccar.controller.TestSupport.profile
import com.rccar.controller.core.DriveModel
import com.rccar.controller.core.DriveSettings
import com.rccar.controller.core.DriveStep
import com.rccar.controller.core.GamepadSettings
import com.rccar.controller.core.GamepadState
import com.rccar.controller.core.MacroException
import com.rccar.controller.core.RawStep
import com.rccar.controller.core.RepeatBlock
import com.rccar.controller.core.SendStep
import com.rccar.controller.core.WaitStep
import com.rccar.controller.core.decodeEscapes
import com.rccar.controller.core.encodeCommand
import com.rccar.controller.core.flatten
import com.rccar.controller.core.mapGamepad
import com.rccar.controller.core.mix
import com.rccar.controller.core.parseDuration
import com.rccar.controller.core.parseMacro
import com.rccar.controller.core.totalDuration
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MacroDriveTest {
    private val example = """
# Туда и обратно
вперёд 1.5 скорость=80
тормоз
назад 1,5с скорость=60 угол=-30
пауза 500мс
повтор 2
    команда LED 0   # мигнуть
    wait 0.2
    send LED 1
конец
текст "AT\r\n"
hex AC 53 04
"""

    private val validate: (String) -> Unit = { encodeCommand(profile, it) }

    @Test
    fun exampleParses() {
        val steps = parseMacro(example, validate)
        assertEquals(DriveStep(3, "forward", 1.5, 0.8, 0.0), steps[0])
        assertEquals(DriveStep(4, "brake", 0.5), steps[1])
        assertEquals(DriveStep(5, "backward", 1.5, 0.6, -0.3), steps[2])
        assertEquals(WaitStep(6, 0.5), steps[3])
        val block = steps[4] as RepeatBlock
        assertEquals(2, block.count)
        assertEquals(3, block.body.size)
        assertEquals(SendStep(8, "LED 0"), block.body[0])
        val text = steps[5] as RawStep
        assertEquals(12, text.line)
        assertArrayEquals("AT\r\n".toByteArray(), text.data)
        assertEquals("\"AT\\r\\n\"", text.display)
        assertArrayEquals(TestSupport.bytes(0xAC, 0x53, 0x04), (steps[6] as RawStep).data)

        val flat = flatten(steps)
        assertEquals(4 + 6 + 2, flat.size)
        assertEquals(1.5 + 0.5 + 1.5 + 0.5 + 0.4, totalDuration(flat), 1e-9)
    }

    @Test
    fun defaultSpeedDirective() {
        val steps = parseMacro("скорость 30\nforward 1\nforward 1 speed=90")
        assertEquals(0.3, (steps[0] as DriveStep).speed, 1e-9)
        assertEquals(0.9, (steps[1] as DriveStep).speed, 1e-9)
    }

    @Test
    fun errorsPointAtLine() {
        val cases = listOf(
            Triple("fly 1", 1, "неизвестное действие"),
            Triple("forward", 1, "укажите длительность"),
            Triple("\nforward 1 speed=120", 2, "от 0 до 100"),
            Triple("forward 1 turbo=1", 1, "скорость=… или угол=…"),
            Triple("forward abc", 1, "не длительность"),
            Triple("repeat 2\nstop", 1, "не закрыт"),
            Triple("end", 1, "без «повтор»"),
            Triple("text \"AT", 1, "кавычка"),
            Triple("hex ZZ", 1, "hex"),
        )
        for ((text, line, fragment) in cases) {
            try {
                parseMacro(text)
                fail("no error for $text")
            } catch (e: MacroException) {
                assertEquals(text, line, e.line)
                assertTrue("${e.detail} / $fragment", e.detail.contains(fragment))
            }
        }
    }

    @Test
    fun sendIsValidated() {
        assertThrowsMessage("строка 2: неизвестная команда") { parseMacro("stop\nsend NOPE", validate) }
    }

    @Test
    fun durations() {
        assertEquals(1.5, parseDuration("1.5", 1), 0.0)
        assertEquals(1.5, parseDuration("1,5с", 1), 0.0)
        assertEquals(0.25, parseDuration("250ms", 1), 0.0)
        assertEquals(0.25, parseDuration("250мс", 1), 0.0)
        assertEquals(0.25, parseDuration("250МС", 1), 0.0)
        assertEquals(2.0, parseDuration("2сек", 1), 0.0)
    }

    @Test
    fun bundledExampleMacrosAreValid() {
        val macros = java.io.File(TestSupport.resources, "macros").listFiles()!!.filter { it.name.endsWith(".txt") }
        assertTrue(macros.isNotEmpty())
        for (file in macros) assertTrue(file.name, flatten(parseMacro(file.readText(), validate)).isNotEmpty())
    }

    @Test
    fun escapes() {
        assertArrayEquals("AT\r\n".toByteArray(), decodeEscapes("AT\\r\\n"))
        assertArrayEquals("A\n".toByteArray(), decodeEscapes("\\x41\\x0a"))
        assertArrayEquals("Привет".toByteArray(), decodeEscapes("Привет"))
    }

    @Test
    fun describeSteps() {
        assertEquals("вперёд 1.5 с, скорость 80 %, угол -30 %", DriveStep(1, "forward", 1.5, 0.8, -0.3).describe())
        assertEquals("тормоз 0.5 с", DriveStep(1, "brake", 0.5).describe())
    }

    // ------------------------------------------------------------------ drive math

    private fun run(model: DriveModel, throttle: Double, steer: Double, seconds: Double, dt: Double = 0.01) {
        repeat(Math.round(seconds / dt).toInt()) { model.update(throttle, steer, dt) }
    }

    @Test
    fun rampUpAndRelease() {
        val model = DriveModel(accel = 2.0, decel = 4.0)
        run(model, 1.0, 0.0, 0.25)
        assertEquals(0.5, model.throttle, 1e-9)
        run(model, 1.0, 0.0, 1.0)
        assertEquals(1.0, model.throttle, 0.0)
        run(model, 0.0, 0.0, 0.1)
        assertEquals(0.6, model.throttle, 1e-9)
        run(model, 0.0, 0.0, 1.0)
        assertEquals(0.0, model.throttle, 0.0)
    }

    @Test
    fun reverseBrakesThroughZero() {
        val model = DriveModel(accel = 1.0, decel = 5.0)
        model.set(1.0, 0.0)
        run(model, -1.0, 0.0, 0.2)
        assertEquals(0.0, model.throttle, 1e-9)
        run(model, -1.0, 0.0, 0.5)
        assertEquals(-0.5, model.throttle, 1e-9)
    }

    @Test
    fun steeringRecentersFaster() {
        val model = DriveModel(steerRate = 2.0, centerRate = 10.0)
        run(model, 0.0, 1.0, 0.5)
        assertEquals(1.0, model.steer, 0.0)
        run(model, 0.0, 0.0, 0.12)
        assertEquals(0.0, model.steer, 0.0)
    }

    @Test
    fun mixSpeedAngleWithLimitAndInversion() {
        val values = mix(1.0, -0.5, DriveSettings(maxSpeed = 127, maxAngle = 100), speedLimit = 0.5)
        assertEquals(64L to -50L, values.speed to values.angle)
        val inverted = mix(1.0, -0.5, DriveSettings(maxSpeed = 127, maxAngle = 100, invertSpeed = true, invertAngle = true))
        assertEquals(-127L to 50L, inverted.speed to inverted.angle)
    }

    @Test
    fun mixDifferential() {
        val settings = DriveSettings(mode = "differential", maxSpeed = 100)
        assertEquals(100L to 100L, mix(1.0, 0.0, settings).let { it.left to it.right })
        assertEquals(100L to -100L, mix(0.0, 1.0, settings).let { it.left to it.right })
        assertEquals(100L to 0L, mix(1.0, 1.0, settings).let { it.left to it.right })
        assertEquals(30L to -30L, mix(0.0, 1.0, settings, speedLimit = 0.3).let { it.left to it.right })
    }

    @Test
    fun sensitivityScalesRatesButNeverSlowsRelease() {
        val settings = DriveSettings(accel = 2.0, decel = 3.0, steerRate = 5.0, centerRate = 8.0)
        val model = DriveModel.fromSettings(settings, throttleGain = 0.5, steerGain = 2.0)
        assertEquals(listOf(1.0, 3.0, 10.0, 16.0), listOf(model.accel, model.decel, model.steerRate, model.centerRate))
        model.set(0.4, 0.2)
        model.configure(settings, throttleGain = 3.0)
        assertEquals(0.4 to 0.2, model.throttle to model.steer)
        assertEquals(6.0 to 9.0, model.accel to model.decel)
    }

    @Test
    fun gamepadAutoThrottleTakesTriggersAndStick() {
        val settings = GamepadSettings(deadzone = 0.1)
        assertEquals(1.0 to 0.0, mapGamepad(GamepadState(ly = 1.0), settings))
        assertEquals(-1.0 to -1.0, mapGamepad(GamepadState(ly = -1.0, lx = -1.0), settings))
        assertEquals(1.0 to 0.0, mapGamepad(GamepadState(rt = 1.0), settings))
        assertEquals(1.0 to 0.0, mapGamepad(GamepadState(rt = 1.0, ly = 1.0), settings))
        assertEquals(0.0 to 0.0, mapGamepad(GamepadState(ly = 1.0), GamepadSettings(throttle = "triggers", deadzone = 0.1)))
    }
}
