package com.jtn.frigateviewer.ui

import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Called on the UI thread. Keep only the latest unsaved frame per camera between writes. */
internal class PreviewWrites(
    private val scope: CoroutineScope,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val save: suspend (String, Bitmap, Long, Boolean) -> Unit,
) {
    private data class Frame(val bitmap: Bitmap, val time: Long, val offline: Boolean)
    private class CameraWrites {
        var pending: Frame? = null
        var lastWrite: Long? = null
        var writer: Job? = null
        var flushAfterWrite = false
    }

    private val cameras = mutableMapOf<String, CameraWrites>()

    fun offer(camera: String, bitmap: Bitmap, time: Long, offline: Boolean) {
        val state = cameras.getOrPut(camera, ::CameraWrites)
        state.pending = Frame(bitmap, time, offline)
        val previous = state.lastWrite
        if (previous == null || clock() - previous >= MINUTE_MS) write(camera, state)
    }

    fun flush() {
        for ((camera, state) in cameras) {
            if (state.pending == null) continue
            if (state.writer?.isActive == true) state.flushAfterWrite = true else write(camera, state)
        }
    }

    fun forget(camera: String) {
        cameras.remove(camera)?.writer?.cancel()
    }

    fun clear() {
        cameras.values.forEach { it.writer?.cancel() }
        cameras.clear()
    }

    private fun write(camera: String, state: CameraWrites) {
        if (state.writer?.isActive == true) return
        val first = state.pending ?: return
        state.pending = null
        state.writer = scope.launch {
            var frame: Frame? = first
            while (frame != null) {
                save(camera, frame.bitmap, frame.time, frame.offline)
                state.lastWrite = clock()
                frame = if (state.flushAfterWrite) state.pending.also { state.pending = null } else null
                state.flushAfterWrite = false
            }
        }
    }

    private companion object {
        const val MINUTE_MS = 60_000L
    }
}
