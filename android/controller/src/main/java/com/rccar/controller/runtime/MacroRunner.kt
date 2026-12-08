package com.rccar.controller.runtime

import com.rccar.controller.core.DriveStep
import com.rccar.controller.core.FlatStep
import com.rccar.controller.core.RawStep
import com.rccar.controller.core.SendStep
import com.rccar.controller.core.WaitStep
import com.rccar.controller.core.totalDuration

/**
 * Executes a flattened macro against the drive controller and the link
 * (rc_controller/runtime/macro_runner.py).
 *
 * Any manual input, an emergency stop, a closed connection or a lost link aborts the run;
 * whichever way a run ends, the car is told to stop.
 */
class MacroRunner(private val link: LinkManager, private val drive: DriveController, private val scheduler: Scheduler) {
    val started = Signal<String>() // macro name
    val stepStarted = Signal<Pair<Int, FlatStep>>() // index, step
    val progress = Signal<Pair<Double, Double>>() // elapsed s, total s
    val finished = Signal<Pair<Boolean, String>>() // completed normally, message

    private var steps: List<FlatStep> = emptyList()
    private var index = -1
    private var stepEnd = 0.0
    private var startedAt = 0.0
    private var total = 0.0
    var running = false
        private set
    var name = ""
        private set

    private val timer = Timer(scheduler, intervalMs = 10) { tick() }

    init {
        drive.userInput.connect { abort("прерван вручную") }
        drive.emergency.connect { abort("аварийная остановка") }
        link.stateChanged.connect { state ->
            if (state == LinkState.CLOSED) abort("соединение закрыто")
            else if (state == LinkState.LOST) abort("связь потеряна")
        }
    }

    fun run(steps: List<FlatStep>, name: String = "") {
        check(!running) { "макрос уже выполняется" }
        if (!link.isOpen) throw NotConnectedException()
        this.steps = steps.toList()
        index = -1
        this.name = name
        total = totalDuration(this.steps)
        startedAt = scheduler.nowMs()
        running = true
        started.emit(name)
        timer.start()
        advance()
    }

    fun abort(reason: String = "остановлен") {
        if (running) finish(false, reason)
    }

    private fun advance() {
        val settings = link.profile.drive
        while (running) {
            index += 1
            if (index >= steps.size) {
                finish(true, "выполнен")
                return
            }
            val step = steps[index]
            stepStarted.emit(index to step)
            val now = scheduler.nowMs()
            when (step) {
                is DriveStep -> {
                    when (step.action) {
                        "forward" -> drive.macroDrive(step.speed, step.angle)
                        "backward" -> drive.macroDrive(-step.speed, step.angle)
                        "stop" -> drive.macroDrive(0.0, 0.0)
                        else -> drive.macroFixed(settings.brake)
                    }
                    stepEnd = now + step.duration * 1000
                    if (step.duration > 0) return
                }
                is WaitStep -> {
                    drive.macroIdle()
                    stepEnd = now + step.duration * 1000
                    if (step.duration > 0) return
                }
                is SendStep -> {
                    drive.macroIdle()
                    try {
                        link.sendCommand(step.command, "macro")
                    } catch (e: IllegalArgumentException) {
                        finish(false, "строка ${step.line}: ${e.message}")
                        return
                    } catch (e: NotConnectedException) {
                        finish(false, "строка ${step.line}: ${e.message}")
                        return
                    }
                }
                is RawStep -> {
                    drive.macroIdle()
                    try {
                        link.sendRaw(step.data, "macro")
                    } catch (e: NotConnectedException) {
                        finish(false, e.message ?: "")
                        return
                    }
                }
            }
        }
    }

    private fun tick() {
        if (!running) return
        val now = scheduler.nowMs()
        progress.emit(minOf((now - startedAt) / 1000, total) to total)
        if (now >= stepEnd) advance()
    }

    private fun finish(ok: Boolean, message: String) {
        running = false
        timer.stop()
        drive.macroRelease()
        finished.emit(ok to message)
    }
}
