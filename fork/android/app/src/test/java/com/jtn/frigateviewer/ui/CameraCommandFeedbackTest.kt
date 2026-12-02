package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.FeedCommands
import com.jtn.frigateviewer.data.FeedEvent
import com.jtn.frigateviewer.data.Ptz
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CameraCommandFeedbackTest {
    private class Feed {
        val frames = mutableListOf<Pair<String, String>>()
        var accepting = true
        val commands = FeedCommands { topic, payload ->
            if (accepting) frames.add(topic to payload)
            accepting
        }

        fun echo(camera: String, switch: String, on: Boolean) = commands.onState(FeedEvent.Switch(camera, switch, on))
    }

    @Test
    fun releaseDuringAnOutageAndRepeatedDropsReplayOnlyStops() = runTest {
        val controls = CameraControl(this)
        val first = Feed()
        controls.commands = first.commands
        controls.ptz("porch", Ptz.LEFT)
        controls.ptz("gate", Ptz.ZOOM_IN)
        controls.ptz("yard", Ptz.preset("home"))
        controls.commands = null
        assertFalse(controls.ptz("porch", Ptz.STOP))
        val closed = Feed().apply { accepting = false }
        controls.commands = closed.commands
        val back = Feed()
        controls.commands = back.commands
        val stops = listOf("porch/ptz" to Ptz.STOP, "gate/ptz" to Ptz.STOP)
        assertEquals(stops, back.frames)
        val stable = Feed()
        controls.commands = stable.commands
        assertEquals(stops, stable.frames)
        // The first replacement's late snapshot cannot clear the current connection's state.
        back.commands.onState(FeedEvent.Activity(emptyMap()))
        stable.commands.onState(FeedEvent.Activity(emptyMap()))
        controls.ptz("gate", Ptz.STOP)
        assertEquals(stops + ("gate/ptz" to Ptz.STOP), stable.frames)
        val next = Feed()
        controls.commands = next.commands
        assertTrue(next.frames.isEmpty())
    }

    @Test
    fun aReleaseQueuedOnADyingSocketIsStoppedAgainOnTheReplacement() = runTest {
        val controls = CameraControl(this)
        val socket = Feed()
        controls.commands = socket.commands
        controls.ptz("porch", Ptz.DOWN)
        assertTrue(controls.ptz("porch", Ptz.STOP))
        val next = Feed()
        controls.commands = next.commands
        assertEquals(listOf("porch/ptz" to Ptz.STOP), next.frames)
        controls.ptz("porch", Ptz.UP)
        next.commands.onState(FeedEvent.Activity(emptyMap()))
        controls.commands = socket.commands
        assertEquals("porch/ptz" to Ptz.STOP, socket.frames.last())
        controls.reset()
        val newSession = Feed()
        controls.commands = newSession.commands
        assertTrue(newSession.frames.isEmpty())
    }

    @Test
    fun exactEchoConfirmsAndTimeoutRemovesOnlyTheUnconfirmedOverride() = runTest {
        val controls = CameraControl(this)
        val feed = Feed()
        controls.commands = feed.commands
        controls.setSwitch("porch", "recordings", false)
        controls.setSwitch("porch", "audio", true)
        feed.echo("gate", "recordings", false)
        feed.echo("porch", "recordings", true)
        feed.echo("porch", "audio", true)
        assertNull(controls.switches.value("porch", "audio"))
        advanceTimeBy(3_999)
        assertEquals(false, controls.switches.value("porch", "recordings"))
        assertNull(controls.notice)
        advanceTimeBy(1)
        runCurrent()
        assertNull(controls.switches.value("porch", "recordings"))
        assertEquals(uiText(R.string.camera_switch_unconfirmed), controls.notice)
        controls.noticeShown()
        assertNull(controls.notice)
    }

    @Test
    fun confirmedRejectedAndResetCommandsNeverReportALateTimeout() = runTest {
        val controls = CameraControl(this)
        val feed = Feed()
        controls.commands = feed.commands
        controls.setSwitch("porch", "detect", true)
        feed.echo("porch", "detect", true)
        advanceTimeBy(5_000)
        assertNull(controls.notice)
        feed.accepting = false
        assertFalse(controls.setSwitch("porch", "snapshots", true))
        assertNull(controls.switches.value("porch", "snapshots"))
        feed.accepting = true
        controls.setSwitch("porch", "audio", false)
        controls.reset()
        advanceTimeBy(5_000)
        assertNull(controls.switches.value("porch", "audio"))
        assertNull(controls.notice)
    }
}
