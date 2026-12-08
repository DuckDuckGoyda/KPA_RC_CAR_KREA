package com.rccar.controller.platform

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.rccar.controller.runtime.Cancellable
import com.rccar.controller.runtime.Scheduler

/** The runtime's event loop on Android: the main thread's Handler. */
class HandlerScheduler(private val handler: Handler = Handler(Looper.getMainLooper())) : Scheduler {
    override fun nowMs(): Double = SystemClock.elapsedRealtimeNanos() / 1_000_000.0

    override fun wallMs(): Long = System.currentTimeMillis()

    override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
        val runnable = Runnable { task() }
        handler.postDelayed(runnable, maxOf(0L, delayMs))
        return object : Cancellable {
            override fun cancel() = handler.removeCallbacks(runnable)
        }
    }

    override fun post(task: () -> Unit) {
        handler.post { task() }
    }
}
