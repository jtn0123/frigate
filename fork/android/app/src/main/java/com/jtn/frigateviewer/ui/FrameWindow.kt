package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.recordingFrame
import com.jtn.frigateviewer.data.recordingSpans
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Use the active media item, including its fixed end for an ongoing event and any timeline seeks. */
internal data class FrameWindow(val camera: String, val start: Long, val end: Long) {
    suspend fun serverFrame(api: FrigateApi, position: Long, playlistMs: Long): ByteArray? {
        val clock = TimelineClock(start, end, api.recordingSpans(camera, start, end))
        // Retention can remove leading segments while an already loaded playlist is paused.
        // If the server now describes a different length, use the displayed pixels.
        if (!clock.matchesDuration(playlistMs)) return null
        return clock.frameTimeAt(position)?.let { api.recordingFrame(camera, it) }
    }

    companion object {
        fun fromPlaylist(url: String?): FrameWindow? {
            val path = url?.toHttpUrlOrNull()?.pathSegments?.takeLast(7) ?: return null
            val markers = path.filterIndexed { index, _ -> index % 2 == 0 }
            if (markers != listOf("vod", "start", "end", "index.m3u8")) return null
            val start = path[3].toLongOrNull()
            val end = path[5].toLongOrNull()
            return if (start != null && end != null && start < end) FrameWindow(path[1], start, end) else null
        }
    }
}
