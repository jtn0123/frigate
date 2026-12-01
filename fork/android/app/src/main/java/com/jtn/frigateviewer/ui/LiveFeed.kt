package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.CameraActivity
import com.jtn.frigateviewer.data.FeedCommands
import com.jtn.frigateviewer.data.FeedEvent
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.ResourceRefused
import com.jtn.frigateviewer.data.ReviewItem
import java.io.IOException
import kotlinx.coroutines.delay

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

    /**
     * Follows the feed until cancelled, reconnecting after a drop with a growing pause.
     * With [returning], as when the app comes back to the screen, the feed was closed
     * meanwhile, so the first connection also runs [onReconnect] for what it missed.
     */
    suspend fun follow(returning: Boolean = false) {
        var pause = RETRY_MIN_MS
        var first = !returning
        while (true) {
            val api = api() ?: return
            try {
                api.feed().collect { event ->
                    if (event is FeedEvent.Connected) {
                        connected = true
                        onCommands(event.commands)
                        pause = RETRY_MIN_MS
                        if (!first) onReconnect()
                        first = false
                    }
                    apply(event)
                }
            } catch (_: AuthException) {
                // Only a close from the current feed can request a profile check.
                if (api() === api) {
                    if (!retryClosure()) return
                }
                continue
            } catch (_: ResourceRefused) {
                return
            } catch (_: IOException) {
                // Dropped; polling covers the gap until it reconnects.
            } finally {
                activity = emptyMap()
                connected = false
                onCommands(null)
            }
            delay(pause)
            pause = (pause * 2).coerceAtMost(RETRY_MAX_MS)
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

    private companion object {
        const val RETRY_MIN_MS = 2_000L
        const val RETRY_MAX_MS = 60_000L
    }
}
