package com.taplus.enhance.xposed

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

/** Tracks the host workers together so a reload cannot retire only some of them. */
internal object HostWorkers {
    private val lock = Any()
    private val workers = mutableListOf<java.util.concurrent.ExecutorService>()
    private var running = 0
    private var retired = false

    class Worker {
        private val executor = Executors.newSingleThreadExecutor().also {
            synchronized(lock) {
                if (retired) it.shutdown() else workers.add(it)
            }
        }

        fun execute(action: () -> Unit) { submit(action) }

        fun submit(action: () -> Unit): FutureTask<Unit> = synchronized(lock) {
            val task = FutureTask(Callable {
                synchronized(lock) {
                    if (retired) return@Callable
                    running++
                }
                try { action() } finally { synchronized(lock) { running-- } }
            })
            if (retired) task.cancel(false) else executor.execute(task)
            task
        }
    }

    fun retireIfIdle(): Boolean = synchronized(lock) {
        if (running != 0) return false
        retired = true
        workers.forEach { worker ->
            worker.shutdownNow().forEach { (it as? FutureTask<*>)?.cancel(false) }
        }
        workers.clear()
        true
    }
}
