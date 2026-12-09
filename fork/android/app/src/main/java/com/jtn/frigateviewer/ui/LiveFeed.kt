package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.CameraActivity
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FeedCommands
import com.jtn.frigateviewer.data.FeedEvent
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.ResourceRefused
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.failureOf
import java.io.IOException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Snapshot of the live feed's connection state and generation for session-scoped collectors. */
internal data class FeedConnection(val connected: Boolean, val generation: Int)

/**
 * The server's live feed: what each camera sees right now, new and changed
 * review items, and the channel camera commands go out on.
 *
 * [api] is read again before each connection, so signing out ends the loop.
 * [onReconnect] runs when the feed comes back after a drop or a time away, to
 * fetch anything missed meanwhile. [onSessionLost] runs when the server refuses the session.
 */
class LiveFeed(
    private val api: () -> FrigateApi?,
    private val onReview: (ReviewItem) -> Unit,
    private val onCommands: (FeedCommands?) -> Unit,
    private val onReconnect: () -> Unit,
    private val onSessionLost: () -> Unit = {},
    private val verifyClosure: (suspend () -> Boolean)? = null,
    private val onRefused: () -> Unit = {},
) {
    private var retriedClosure = false

    fun newVisit() {
        retriedClosure = false
    }

    /** What each camera sees right now; empty until the feed connects. */
    var activity by mutableStateOf<Map<String, CameraActivity>>(emptyMap())
        private set

    /** Whether the feed is open, so polling can wait. */
    var connected by mutableStateOf(false)
        private set

    /** Increments each time the live feed connects in the current session. */
    var connectGeneration by mutableIntStateOf(0)
        private set

    /** [connectGeneration] when the latest camera outage began; 0 before any outage. */
    internal var outageConnectGeneration = 0

    /** True when the feed established a connection after the current outage began. */
    internal val reconnectedSinceOutage: Boolean get() = connected && connectGeneration > outageConnectGeneration

    /**
     * Increments once per outage when the live feed confirms the server is unreachable
     * (a ping/read timeout on a previously open feed, or two consecutive unreachable failures).
     * A single brief non-timeout drop that recovers on retry does not increment it.
     */
    var outageSignal by mutableIntStateOf(0)
        private set

    /** Whether the current disconnect confirmed an outage; resets when the feed connects again or switches session. */
    var outageConfirmed by mutableStateOf(false)
        private set

    /** Current [outageSignal] while [outageConfirmed] is true, or 0 otherwise. */
    internal val confirmedOutageSignal: Int get() = if (outageConfirmed) outageSignal else 0

    /** True when [signal] was recorded during the currently confirmed outage. */
    internal fun matchesConfirmedOutage(signal: Int): Boolean = outageConfirmed && signal == outageSignal

    private val confirmedOutageState = MutableStateFlow(0)
    internal val confirmedOutageFlow: StateFlow<Int> get() = confirmedOutageState

    private val connectionState = MutableStateFlow(FeedConnection(connected = false, generation = 0))
    internal val connectionFlow: StateFlow<FeedConnection> get() = connectionState

    private var consecutiveUnreachable = 0
    private var handledOutageSignal = 0
    private var connectionCount = 0
    private var sessionApi: FrigateApi? = null
    private var inAttempt = false
    private var wokeDuringAttempt = false
    private val retryWake = Channel<Unit>(Channel.CONFLATED)

    /**
     * Another live request just proved the server is reachable while the feed may still be
     * sleeping in reconnect backoff: clear the previous outage confirmation and reconnect now.
     */
    fun onServerReachable() {
        if (connected) return
        consecutiveUnreachable = 0
        outageConfirmed = false
        confirmedOutageState.value = 0
        if (inAttempt) {
            wokeDuringAttempt = true
        } else {
            retryWake.trySend(Unit)
        }
    }

    /** Returns true once for each new [outageSignal] while disconnected, so re-entering Cameras does not re-trigger. */
    internal fun consumeOutageSignal(): Boolean {
        if (outageSignal == handledOutageSignal || connected) return false
        handledOutageSignal = outageSignal
        return true
    }

    /**
     * Follows the feed until cancelled, reconnecting after a drop with a growing pause.
     * With [returning], as when the app comes back to the screen, the feed was closed
     * meanwhile, so the first connection also runs [onReconnect] for what it missed.
     */
    suspend fun follow(returning: Boolean = false) {
        var pause = RETRY_MIN_MS
        var first = !returning
        consecutiveUnreachable = 0
        while (true) {
            val api = api() ?: return
            syncSession(api)
            var failedUnreachable: Failure? = null
            var wasConnected = false
            retryWake.tryReceive()
            wokeDuringAttempt = false
            inAttempt = true
            try {
                api.feed().collect { event ->
                    if (event is FeedEvent.Connected) {
                        wasConnected = true
                        connected = true
                        connectGeneration++
                        connectionCount++
                        consecutiveUnreachable = 0
                        outageConfirmed = false
                        confirmedOutageState.value = 0
                        connectionState.value = FeedConnection(connected = true, generation = connectionCount)
                        handledOutageSignal = outageSignal
                        wokeDuringAttempt = false
                        retryWake.tryReceive()
                        onCommands(event.commands)
                        pause = RETRY_MIN_MS
                        if (!first) onReconnect()
                        first = false
                    }
                    apply(event)
                }
            } catch (_: AuthException) {
                // Only a close from the current feed can request a profile check.
                if (api() === api && !retryClosure()) return
                continue
            } catch (_: ResourceRefused) {
                return
            } catch (error: IOException) {
                // Dropped; polling covers the gap until it reconnects.
                failedUnreachable = failureOf(error).takeIf { it.isUnreachable }
            } finally {
                inAttempt = false
                activity = emptyMap()
                connected = false
                connectionState.value = FeedConnection(connected = false, generation = connectionCount)
                onCommands(null)
            }
            recordDisconnect(wasConnected, failedUnreachable)
            if (wokeDuringAttempt) {
                wokeDuringAttempt = false
                pause = RETRY_MIN_MS
            }
            val woke = withTimeoutOrNull(pause) { retryWake.receive() } != null
            pause = if (woke) RETRY_MIN_MS else (pause * 2).coerceAtMost(RETRY_MAX_MS)
        }
    }

    private fun syncSession(current: FrigateApi) {
        if (sessionApi === current) return
        sessionApi = current
        connectGeneration = 0
        outageConnectGeneration = 0
        outageConfirmed = false
        confirmedOutageState.value = 0
        connectionState.value = FeedConnection(connected = false, generation = connectionCount)
        handledOutageSignal = outageSignal
    }

    private fun recordDisconnect(wasConnected: Boolean, failure: Failure?) {
        if (failure == null) {
            consecutiveUnreachable = 0
            return
        }
        consecutiveUnreachable++
        val confirmed = (wasConnected && failure == Failure.Timeout) || consecutiveUnreachable >= OUTAGE_FAILURES
        if (confirmed && !outageConfirmed) {
            outageConfirmed = true
            outageSignal++
            confirmedOutageState.value = outageSignal
        }
    }

    private suspend fun retryClosure(): Boolean {
        val verify = verifyClosure
        if (verify == null) {
            onSessionLost()
            return false
        }
        if (retriedClosure) {
            onRefused()
            return false
        }
        retriedClosure = true
        return verify()
    }

    private fun apply(event: FeedEvent) {
        when (event) {
            is FeedEvent.Connected -> Unit
            is FeedEvent.Review -> onReview(event.item)
            is FeedEvent.Activity -> activity = event.cameras
            is FeedEvent.Motion -> updateActivity(event.camera) {
                it.copy(motion = event.active, objects = if (event.active) it.objects else emptyList())
            }
            is FeedEvent.Switch -> updateActivity(event.camera) { it.copy(switches = it.switches + (event.switch to event.on)) }
        }
    }

    private fun updateActivity(camera: String, change: (CameraActivity) -> CameraActivity) {
        activity = activity + (camera to change(activity[camera] ?: CameraActivity()))
    }

    internal companion object {
        const val RETRY_MIN_MS = 2_000L
        const val RETRY_MAX_MS = 60_000L
        const val OUTAGE_FAILURES = 2
    }
}
