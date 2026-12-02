package com.jtn.frigateviewer.ui

import androidx.compose.runtime.mutableStateMapOf
import com.jtn.frigateviewer.data.FeedEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** An optimistic value overlays the last server state until this exact switch echoes it or its deadline expires. */
internal class SwitchConfirmations(private val scope: CoroutineScope, private val onTimeout: () -> Unit) {
    private class Pending(val on: Boolean, val timer: Job)

    private val pending = mutableStateMapOf<Pair<String, String>, Pending>()

    fun value(camera: String, switch: String): Boolean? = pending[camera to switch]?.on

    fun expect(camera: String, switch: String, on: Boolean) {
        val key = camera to switch
        pending.remove(key)?.timer?.cancel()
        val timer = scope.launch {
            delay(CONFIRMATION_MS)
            pending.remove(key)
            onTimeout()
        }
        pending[key] = Pending(on, timer)
    }

    fun received(echo: FeedEvent.Switch) {
        val key = echo.camera to echo.switch
        if (pending[key]?.on == echo.on) pending.remove(key)?.timer?.cancel()
    }

    fun reset() {
        pending.values.forEach { it.timer.cancel() }
        pending.clear()
    }

    private companion object {
        const val CONFIRMATION_MS = 4_000L
    }
}
