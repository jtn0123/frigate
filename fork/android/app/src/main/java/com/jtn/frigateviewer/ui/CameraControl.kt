package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.FeedCommands
import com.jtn.frigateviewer.data.FeedEvent
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Ptz
import com.jtn.frigateviewer.data.Remote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Changing cameras, for admins: turning detection, recording and snapshots
 * on or off, and moving PTZ cameras. Commands go over the live feed, as in
 * Frigate's web UI, so they need it open.
 */
class CameraControl(private val scope: CoroutineScope) {
    var adminRole by mutableStateOf<Boolean?>(null)
        private set
    val isAdmin: Boolean get() = adminRole == true

    var allowedCameras by mutableStateOf<Set<String>?>(null)
        private set

    internal val switches = SwitchConfirmations(scope) { notice = uiText(R.string.camera_switch_unconfirmed) }
    private val needsStop = mutableSetOf<String>()
    private val replayedStops = mutableSetOf<String>()

    private var sender by mutableStateOf<FeedCommands?>(null)
    var commands: FeedCommands?
        get() = sender
        internal set(value) {
            sender?.onState = {}
            sender = value
            replayedStops.clear()
            if (value != null) {
                value.onState = ::received
                for (camera in needsStop) {
                    if (send("$camera/ptz", Ptz.STOP)) replayedStops.add(camera)
                }
            }
        }

    private fun received(event: FeedEvent) {
        when (event) {
            is FeedEvent.Switch -> switches.received(event)
            is FeedEvent.Activity -> {
                // The replacement socket has returned its snapshot after the safety STOPs.
                needsStop.removeAll(replayedStops)
                replayedStops.clear()
            }
            else -> Unit
        }
    }

    /** A one-time message, such as a command that could not be sent; cleared with [noticeShown]. */
    var notice by mutableStateOf<UiText?>(null)
        private set

    /**
     * Takes the role from [profile], which the session reads once and shares;
     * a profile that could not be read leaves the controls hidden.
     */
    fun loadRole(profile: Deferred<Remote<Profile>>): Job = scope.launch {
        val read = (profile.await() as? Remote.Ready)?.value
        adminRole = read?.takeIf { it.role != null }?.isAdmin
        if (read != null) allowedCameras = read.allowedCameras?.toSet()
    }

    /** Turns [switch] (such as `detect` or `recordings`) of [camera] on or off. */
    fun setSwitch(camera: String, switch: String, on: Boolean): Boolean {
        val sent = send("$camera/$switch/set", if (on) "ON" else "OFF")
        if (sent) switches.expect(camera, switch, on)
        return sent
    }

    /** Sends a [com.jtn.frigateviewer.data.Ptz] command to [camera]. */
    fun ptz(camera: String, command: String): Boolean {
        val sent = send("$camera/ptz", command)
        if (!command.startsWith("preset_") && (command != Ptz.STOP || !sent)) {
            // Even a queued release may be the last frame lost on this socket.
            needsStop.add(camera)
            replayedStops.remove(camera)
        }
        return sent
    }

    private fun send(topic: String, payload: String): Boolean {
        val sent = commands?.send(topic, payload) == true
        if (!sent) notice = uiText(R.string.control_not_connected)
        return sent
    }

    fun noticeShown() {
        notice = null
    }

    fun reset() {
        adminRole = null
        allowedCameras = null
        commands = null
        needsStop.clear()
        switches.reset()
        notice = null
    }
}
