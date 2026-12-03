package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.jtn.frigateviewer.waitOnMain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** A recording's player: paused in the background and kept through changes of layout. */
// Real text layout, so a long title takes the width it would on a phone.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
class VodPlaybackTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** Every player the screens made, in order. */
    private val players = mutableListOf<ExoPlayer>()

    private val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    /** Whether the phone is held sideways, as the screens see it. */
    private var landscape by mutableStateOf(false)
    private var playlist: (() -> MockResponse)? = null

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** The camera's name as the server gives it. */
    @Volatile private var label = "Driveway"

    /** The one alert the server lists, in progress until [ended]. */
    @Volatile private var ended = false

    private fun review(): String {
        val end = if (ended) "1700000060.0" else "null"
        return """[{"id": "r1", "camera": "driveway", "start_time": 1700000000.0, "end_time": $end,
            "has_been_reviewed": false, "severity": "alert", "thumb_path": "/t/r1.webp",
            "data": {"objects": ["person"], "zones": [], "audio": []}}]"""
    }

    private fun show(): AppViewModel = compose.showApp(
        serverRule.server,
        temp.root,
        scope,
        content = { vm ->
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder -> builder.build().also(players::add) },
            ) { Phone(landscape) { App(vm) } }
        },
    ) { request ->
        when (request.url.encodedPath) {
            "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "$label"}}}""")
            "/api/review" -> json(review())
            else -> if (request.url.encodedPath.endsWith(".m3u8")) playlist?.invoke() else null
        }
    }

    private fun openRecording(): AppViewModel {
        val vm = show()
        compose.runOnIdle { vm.nav.openRecording("driveway", 15) }
        compose.waitForIdle()
        return vm
    }

    @Test
    fun aRecordingPausesInTheBackgroundAndPlaysOnWhenTheAppReturns() {
        playlist = { MockResponse.Builder().onResponseStart(SocketEffect.Stall).build() }
        openRecording()
        val player = compose.runOnIdle { players.single() }
        compose.runOnIdle { player.seekTo(4_000L) }
        assertTrue(compose.runOnIdle { player.playWhenReady && player.playbackState != Player.STATE_IDLE })

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        assertFalse(compose.runOnIdle { player.playWhenReady })
        assertEquals(Player.STATE_IDLE, compose.runOnIdle { player.playbackState })

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        assertTrue(compose.runOnIdle { player.playWhenReady })
        assertTrue(compose.runOnIdle { player.playbackState != Player.STATE_IDLE })
        assertEquals(4_000L, compose.runOnIdle { player.currentPosition })
    }

    @Test
    fun aRecordingPausedBeforeLeavingStaysPausedOnReturn() {
        playlist = { MockResponse.Builder().onResponseStart(SocketEffect.Stall).build() }
        openRecording()
        val player = compose.runOnIdle { players.single() }
        compose.runOnIdle {
            player.pause()
            player.seekTo(7_000L)
        }
        assertTrue(compose.runOnIdle { player.playbackState != Player.STATE_IDLE })

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        assertEquals(Player.STATE_IDLE, compose.runOnIdle { player.playbackState })

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        assertFalse(compose.runOnIdle { player.playWhenReady })
        assertTrue(compose.runOnIdle { player.playbackState != Player.STATE_IDLE })
        assertEquals(7_000L, compose.runOnIdle { player.currentPosition })
    }

    @Test
    fun aRecordingOpenedWhileBackgroundedWaitsForStartToPrepare() {
        playlist = { MockResponse.Builder().onResponseStart(SocketEffect.Stall).build() }
        owner.registry.currentState = Lifecycle.State.CREATED
        openRecording()
        val player = compose.runOnIdle { players.single() }
        assertFalse(compose.runOnIdle { player.playWhenReady })
        assertEquals(Player.STATE_IDLE, compose.runOnIdle { player.playbackState })

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        assertTrue(compose.runOnIdle { player.playWhenReady })
        assertTrue(compose.runOnIdle { player.playbackState != Player.STATE_IDLE })
    }

    @Test
    fun updatingPreferencesKeepsThePausedRecordingAtItsPosition() {
        val vm = openRecording()
        val original = compose.runOnIdle {
            players.single().apply {
                pause()
                seekTo(4_000L)
            }
            requireNotNull(vm.session)
        }
        val columns = compose.runOnIdle { original.settings.gridColumns.also { vm.toggleGridColumns() } }
        compose.awaitMain(what = "stored preference reaches playback") { original.settings.gridColumns != columns }
        compose.runOnIdle {
            assertTrue(original === vm.session)
            assertEquals(1, players.size)
            assertFalse(players.single().playWhenReady)
            assertEquals(4_000L, players.single().currentPosition)
        }
    }

    @Test
    fun missingPlaylistCanRetryWhileTheEventIsOngoingAndUsesItsStillOnceExpired() {
        playlist = { MockResponse.Builder().code(404).build() }
        val vm = show()
        compose.runOnIdle { vm.openEvent(vm.reviewById("r1")!!) }
        compose.awaitMain { players.isNotEmpty() }
        waitOnMain("the missing playlist", stepMs = 250) { players.single().playerError != null }
        compose.awaitText("Retry")
        compose.onNodeWithText("Video no longer kept").assertDoesNotExist()
        ended = true
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitText("Video no longer kept")
        // The thumbnail can independently offer Retry if the image server fails.
        compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
    }

    @Test
    fun turningThePhoneKeepsTheSamePlayer() {
        // Leave the player available to inspect. The default stub body is an invalid playlist.
        playlist = { MockResponse.Builder().onResponseStart(SocketEffect.Stall).build() }
        openRecording()
        compose.onNodeWithContentDescription("Fullscreen").assertExists()
        compose.onNodeWithContentDescription("Zoom in").performClick()

        compose.runOnIdle { landscape = true }
        compose.onNodeWithContentDescription("Exit fullscreen").assertExists()
        compose.onNodeWithContentDescription("Reset zoom").performClick()
        compose.runOnIdle { landscape = false }
        compose.onNodeWithContentDescription("Zoom in").assertExists()
        compose.onNodeWithContentDescription("Fullscreen").assertExists()

        assertEquals(1, compose.runOnIdle { players.size })
    }

    @Test
    fun anAlertEndingWhileItPlaysKeepsItsPlayer() {
        val vm = show()
        compose.runOnIdle { vm.openEvent(vm.reviewById("r1")!!) }
        compose.waitForIdle()
        assertEquals(1, compose.runOnIdle { players.size })

        ended = true
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewById("r1")?.endTime != null }

        assertEquals(1, compose.runOnIdle { players.size })
    }

    @Test
    fun aLongTitleInFullscreenStopsShortOfTheExitButton() {
        label = "The camera over the side gate by the garden shed, looking down the drive"
        landscape = true
        openRecording()

        val title = compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot
        val exit = compose.onNodeWithContentDescription("Exit fullscreen").fetchSemanticsNode().boundsInRoot
        assertTrue("The title ends before the button", title.right <= exit.left)
    }
}
