package com.rccar.controller.runtime

/**
 * Replacements for Qt's event loop pieces used by the PC runtime: timers and signals.
 *
 * Everything in the runtime runs on one thread (the Android main thread, or the test thread with
 * [VirtualScheduler]); background I/O threads hand their results over through [Scheduler.post].
 */
interface Cancellable {
    fun cancel()
}

interface Scheduler {
    /** Monotonic time in milliseconds. */
    fun nowMs(): Double

    /** Wall-clock time (epoch milliseconds), for log timestamps. */
    fun wallMs(): Long

    /** Run [task] on the runtime thread after [delayMs] (0 = on the next pass of the loop). */
    fun schedule(delayMs: Long, task: () -> Unit): Cancellable

    fun post(task: () -> Unit) {
        schedule(0, task)
    }
}

/** QTimer: single-shot or repeating, restartable, can be stopped from its own callback. */
class Timer(private val scheduler: Scheduler, var intervalMs: Long = 0, var singleShot: Boolean = false, private val action: () -> Unit) {
    private var handle: Cancellable? = null
    private var dueAt = 0.0

    val isActive: Boolean get() = handle != null

    fun start(ms: Long = intervalMs) {
        stop()
        intervalMs = ms
        arm()
    }

    fun stop() {
        handle?.cancel()
        handle = null
    }

    /** Milliseconds until the timer fires; -1 if it is not running. */
    fun remainingMs(): Long = if (handle == null) -1 else maxOf(0L, (dueAt - scheduler.nowMs()).toLong())

    private fun arm() {
        dueAt = scheduler.nowMs() + intervalMs
        var mine: Cancellable? = null
        mine = scheduler.schedule(intervalMs) {
            if (handle !== mine) return@schedule // stopped or restarted meanwhile
            handle = null
            if (!singleShot) arm()
            action()
        }
        handle = mine
    }
}

/** pyqtSignal: a list of handlers called in order. */
class Signal<T> {
    private val handlers = mutableListOf<(T) -> Unit>()

    fun connect(handler: (T) -> Unit): (T) -> Unit {
        handlers.add(handler)
        return handler
    }

    fun disconnect(handler: (T) -> Unit) {
        handlers.remove(handler)
    }

    fun emit(value: T) {
        for (handler in handlers.toList()) handler(value)
    }
}

fun Signal<Unit>.emit() = emit(Unit)

/** Deterministic time for tests: tasks run only when the test advances the clock. */
class VirtualScheduler(startMs: Double = 1000.0) : Scheduler {
    private class Task(val due: Double, val seq: Long, val run: () -> Unit) : Cancellable {
        var cancelled = false
        override fun cancel() {
            cancelled = true
        }
    }

    private var now = startMs
    private var seq = 0L
    private val queue = java.util.PriorityQueue<Task>(compareBy<Task>({ it.due }, { it.seq }))

    override fun nowMs(): Double = now

    override fun wallMs(): Long = now.toLong()

    override fun schedule(delayMs: Long, task: () -> Unit): Cancellable =
        Task(now + maxOf(0L, delayMs), seq++, task).also { queue.add(it) }

    /** Run everything due within the next [ms] milliseconds, in time order. */
    fun advance(ms: Double) {
        val target = now + ms
        while (true) {
            val next = queue.peek() ?: break
            if (next.due > target) break
            queue.poll()
            if (next.cancelled) continue
            now = maxOf(now, next.due)
            next.run()
        }
        now = target
    }

    /** Run tasks that are due right now (a pass of the event loop). */
    fun runPending() = advance(0.0)

    /** Advance in small steps until [condition] holds; returns false on timeout. */
    fun advanceUntil(timeoutMs: Double = 5000.0, stepMs: Double = 1.0, condition: () -> Boolean): Boolean {
        val end = now + timeoutMs
        runPending()
        while (!condition()) {
            if (now >= end) return false
            advance(stepMs)
        }
        return true
    }
}
