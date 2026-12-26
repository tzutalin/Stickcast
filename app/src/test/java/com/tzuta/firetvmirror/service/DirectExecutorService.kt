package com.tzuta.firetvmirror.service

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

/** Runs tasks inline on the caller's thread (tests only). */
class DirectExecutorService : AbstractExecutorService() {
    private var shut = false
    override fun execute(command: Runnable) {
        if (shut) throw java.util.concurrent.RejectedExecutionException("shut down")
        command.run()
    }
    override fun shutdown() { shut = true }
    override fun shutdownNow(): MutableList<Runnable> { shut = true; return mutableListOf() }
    override fun isShutdown() = shut
    override fun isTerminated() = shut
    override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
}
