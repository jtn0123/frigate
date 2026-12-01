package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.PlaybackException
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.HttpException
import java.net.HttpURLConnection.HTTP_FORBIDDEN

/** Where the live video is: [LiveVideo] reports each change. */
enum class LiveState(val label: Int) {
    CONNECTING(R.string.cam_status_connecting),
    PLAYING(R.string.cam_status_live),
    BUFFERING(R.string.status_stream_buffering),
    FAILED(R.string.cam_status_snapshot),
    ENDED(R.string.status_stream_ended),
    STALLED(R.string.status_stream_stalled),
    DENIED(R.string.status_stream_denied),
    UNSUPPORTED(R.string.status_stream_unsupported),
    ;

    val showsVideo get() = this == PLAYING || this == BUFFERING
    val fallback get() = !showsVideo && this != CONNECTING
}

internal fun liveFailure(error: PlaybackException): LiveState = when {
    generateSequence<Throwable>(error) { it.cause }.take(8).any { it is HttpException && it.code == HTTP_FORBIDDEN } -> LiveState.DENIED
    error.errorCode in setOf(
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    ) -> LiveState.UNSUPPORTED
    else -> LiveState.FAILED
}

/**
 * When the live video reconnects and when it gives up. Each attempt gets a
 * new player, keyed on [playerGeneration]. Only failures since video
 * last played steadily count, so blips during a long viewing session do not use up
 * the retries.
 */
class LiveRetry(private val maxRetries: Int = MAX_RETRIES) {
    var state by mutableStateOf(LiveState.CONNECTING)
        private set

    /** Automatic attempts still waiting for a rendered frame. */
    var attempt by mutableIntStateOf(0)
        private set

    /** A new player for every automatic reconnect, manual retry, route change or foreground return. */
    var playerGeneration by mutableIntStateOf(0)
        private set

    /** A reconnect is due after [RETRY_DELAY_MS]; see [retry]. */
    var pendingRetry by mutableStateOf(false)
        private set

    private var failures = 0

    fun played() {
        if (pendingRetry || state.fallback) return
        attempt = 0
        state = LiveState.PLAYING
    }

    fun playedSteadily() {
        if (state == LiveState.PLAYING) failures = 0
    }

    fun buffering() {
        if (state == LiveState.PLAYING) state = LiveState.BUFFERING
    }

    fun waiting() {
        if (state.showsVideo) state = LiveState.CONNECTING
    }

    fun failed(reason: LiveState = LiveState.FAILED) {
        if (pendingRetry || state.fallback) return
        if (reason != LiveState.DENIED && reason != LiveState.UNSUPPORTED && failures < maxRetries) {
            failures++
            state = LiveState.CONNECTING
            pendingRetry = true
        } else {
            state = reason
        }
    }

    /** Starts the pending reconnect, once the network has had a moment. */
    fun retry() {
        if (!pendingRetry) return
        pendingRetry = false
        attempt++
        playerGeneration++
    }

    /** Back from the background: start again with every retry available. */
    fun resumed() {
        failures = 0
        pendingRetry = false
        state = LiveState.CONNECTING
        attempt = 0
        playerGeneration++
    }

    companion object {
        const val REFILL_GRACE_MS = 1_000L
        const val STEADY_PLAYBACK_MS = 10_000L
        const val STALL_TIMEOUT_MS = 8_000L
        const val MAX_RETRIES = 2
        const val RETRY_DELAY_MS = 1_500L
    }
}
