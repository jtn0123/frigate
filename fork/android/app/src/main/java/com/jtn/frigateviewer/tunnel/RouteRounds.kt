package com.jtn.frigateviewer.tunnel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** A tap shares the active round, but can replace a sleeping recovery or network debounce immediately. */
internal class RouteRounds(private val scope: CoroutineScope) {
    var active: Job? = null
        private set
    private var timer: Job? = null

    fun cancel() {
        active?.cancel()
        timer?.cancel()
    }

    fun start(waitMs: Long, attempt: Int = 0, check: suspend (recovery: Boolean) -> Boolean): Job {
        val round = scope.launch(start = CoroutineStart.LAZY) {
            delay(waitMs)
            timer = null
            active = currentCoroutineContext().job
            if (check(attempt > 0) && attempt < RECOVERY_DELAYS_MS.size) {
                start(RECOVERY_DELAYS_MS[attempt], attempt + 1, check)
            }
        }
        if (waitMs == 0L) active = round else timer = round
        round.start()
        return round
    }
}

private val RECOVERY_DELAYS_MS = longArrayOf(5_000, 10_000, 20_000, 40_000, 40_000)
