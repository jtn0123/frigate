package com.jtn.frigateviewer.ui

import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.AndroidMediaFiles
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.waitOnMain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    private var rootView: View? = null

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

    private fun show(media: MediaFiles? = null, wrapPlayer: (ExoPlayer) -> ExoPlayer = { it }): AppViewModel = compose.showApp(
        serverRule.server,
        temp.root,
        scope,
        media = media,
        content = { vm ->
            rootView = LocalView.current
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder -> wrapPlayer(builder.build()).also(players::add) },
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

    /** Which recording the timeline plays; another one is a new playlist for the same camera's player. */
    private var recording by mutableStateOf("first")

    /** The timeline's playback, made again after a restore. */
    private var timeline: VodPlayback? = null
    private val restoration = StateRestorationTester(compose)

    /**
     * Shows a camera timeline's player on its own, as the Timeline screen does,
     * with a server that has no "first" recording and never finishes sending any other.
     */
    private fun showTimeline() {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = if (request.url.encodedPath.startsWith("/vod/first/")) {
                MockResponse.Builder().code(404).build()
            } else {
                MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
            }
        }
        val session = Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        restoration.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder -> builder.build().also(players::add) },
            ) {
                val url = serverRule.server.url("/vod/$recording/index.m3u8").toString()
                timeline = rememberVodPlayback(session, url, timelineCamera = "driveway")
            }
        }
        compose.waitForIdle()
    }

    private fun background() = compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }

    private fun foreground() = compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }

    @Test
    fun aFailedRecordingStaysFailedOnReturnButOneChosenInTheBackgroundPlays() {
        showTimeline()
        waitOnMain("the missing playlist", stepMs = 250) { players.single().playerError != null }
        compose.waitForIdle()
        val player = players.single()
        val message = compose.runOnIdle { timeline!!.error }
        assertTrue(message != null)

        // Leaving and coming back keeps the failure and its message, for Retry.
        background()
        foreground()
        compose.runOnIdle {
            assertEquals(message, timeline!!.error)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertTrue("Still meant to play, as it was when the app left", player.playWhenReady)
        }

        // Another recording chosen meanwhile is played on return, not left blank with no message.
        background()
        compose.runOnIdle { recording = "second" }
        compose.waitForIdle()
        compose.runOnIdle {
            assertNull(timeline!!.error)
            assertEquals("Not while in the background", Player.STATE_IDLE, player.playbackState)
        }
        foreground()
        compose.runOnIdle {
            assertSame(player, players.single())
            assertNull(player.playerError)
            assertTrue(player.playbackState != Player.STATE_IDLE)
            assertTrue(player.playWhenReady)
            assertTrue(player.currentMediaItem!!.localConfiguration!!.uri.toString().endsWith("/vod/second/index.m3u8"))
        }
    }

    @Test
    fun aRecordingChosenInTheBackgroundStartsFromItsBeginningOnReturn() {
        recording = "second"
        showTimeline()
        val player = compose.runOnIdle { players.single().also { it.seekTo(4_000L) } }
        background()
        compose.runOnIdle { recording = "third" }
        compose.waitForIdle()
        assertEquals(Player.STATE_IDLE, compose.runOnIdle { player.playbackState })

        foreground()
        compose.runOnIdle {
            assertSame(player, players.single())
            assertTrue(player.playbackState != Player.STATE_IDLE)
            assertTrue(player.playWhenReady)
            assertEquals(0L, player.currentPosition)
            assertTrue(player.currentMediaItem!!.localConfiguration!!.uri.toString().endsWith("/vod/third/index.m3u8"))
        }
    }

    @Test
    fun aRecordingStoppedInTheBackgroundIsRestoredThereAndPlaysOnFromItsPlaceOnReturn() {
        recording = "second"
        showTimeline()
        compose.runOnIdle { players.single().seekTo(4_000L) }
        background()
        assertEquals(Player.STATE_IDLE, compose.runOnIdle { players.single().playbackState })

        // The activity is made again while the app is away, as after a dark mode change.
        restoration.emulateSavedInstanceStateRestore()
        val again = compose.runOnIdle { players.last() }
        compose.runOnIdle {
            assertEquals("A new player", 2, players.size)
            assertEquals("It waits for the app to return", Player.STATE_IDLE, again.playbackState)
            assertFalse(again.playWhenReady)
        }

        foreground()
        compose.runOnIdle {
            assertTrue(again.playbackState != Player.STATE_IDLE)
            assertTrue("It was playing when the app left", again.playWhenReady)
            assertEquals(4_000L, again.currentPosition)
        }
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
        val vm = show(AndroidMediaFiles(ApplicationProvider.getApplicationContext())) { player ->
            object : ExoPlayer by player {
                override fun getPlaybackState() = Player.STATE_READY
                override fun getPlayWhenReady() = false
                override fun getVideoSize() = VideoSize(320, 180)
            }
        }
        compose.runOnIdle { vm.nav.openRecording("driveway", 15) }
        compose.onNodeWithContentDescription("Fullscreen").assertExists()
        compose.onNodeWithContentDescription("Zoom in").performClick()

        compose.runOnIdle { landscape = true }
        compose.onNodeWithContentDescription("Exit fullscreen").assertExists()
        val back = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot
        val zoom = compose.onNodeWithContentDescription("Reset zoom").fetchSemanticsNode().boundsInRoot
        val exit = compose.onNodeWithContentDescription("Exit fullscreen").fetchSemanticsNode().boundsInRoot
        val frame = compose.onNodeWithText("Save this frame").fetchSemanticsNode().boundsInRoot
        assertTrue("Zoom clears the fullscreen header", zoom.top >= back.bottom)
        assertTrue("Save frame clears the fullscreen header", frame.top >= back.bottom)
        assertEquals("Save frame aligns with Back", back.left, frame.left, 1f)
        assertEquals("Zoom aligns with Exit", exit.right, zoom.right, 1f)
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

    @Test
    fun regularRecordingKeepsPlaylistTimeCounterVisible() {
        playlist = { MockResponse.Builder().onResponseStart(SocketEffect.Stall).build() }
        openRecording()
        compose.runOnIdle {
            val timeView = checkNotNull(rootView?.rootView?.findViewById<View>(androidx.media3.ui.R.id.exo_time))
            assertEquals(View.VISIBLE, timeView.visibility)
        }
    }

    @OptIn(UnstableApi::class)
    @Test
    fun saveFrameClearsPortraitPlayerControlsAndCanBeDismissed() {
        playlist = { MockResponse.Builder().onResponseStart(SocketEffect.Stall).build() }
        val vm = show(AndroidMediaFiles(ApplicationProvider.getApplicationContext())) { player ->
            object : ExoPlayer by player {
                override fun getPlaybackState() = Player.STATE_READY
                override fun getPlayWhenReady() = false
                override fun getVideoSize() = VideoSize(320, 180)
            }
        }
        compose.runOnIdle { vm.nav.openRecording("driveway", 15) }
        val playerView = compose.runOnIdle {
            checkNotNull(findPlayerView(checkNotNull(rootView))).apply {
                setControllerAnimationEnabled(false)
                controllerShowTimeoutMs = 0
                showController()
            }
        }
        compose.waitForIdle()
        val frame = compose.onNodeWithText("Save this frame").fetchSemanticsNode().boundsInRoot
        val buttonsTop = compose.runOnIdle {
            val rootPos = IntArray(2).also { checkNotNull(rootView).getLocationInWindow(it) }
            listOf(
                androidx.media3.ui.R.id.exo_prev,
                androidx.media3.ui.R.id.exo_rew_with_amount,
                androidx.media3.ui.R.id.exo_play_pause,
            ).mapNotNull { id ->
                playerView.findViewById<View>(id)?.takeIf { it.height > 0 }?.let { button ->
                    val pos = IntArray(2).also { button.getLocationInWindow(it) }
                    (pos[1] - rootPos[1]).toFloat()
                }
            }.also { assertTrue("Player control buttons laid out", it.isNotEmpty()) }.min()
        }
        assertTrue("Save frame (${frame.bottom}) stays above player buttons ($buttonsTop)", frame.bottom <= buttonsTop)
        compose.onNodeWithContentDescription("Hide Save this frame").performClick()
        compose.onNodeWithText("Save this frame").assertDoesNotExist()
    }

    @OptIn(UnstableApi::class)
    @Test
    fun saveFrameHidesWhileControlsOverlapACompactViewport() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val real = ExoPlayer.Builder(context).build()
        val paused = object : ExoPlayer by real {
            override fun getPlaybackState() = Player.STATE_READY
            override fun getPlayWhenReady() = false
            override fun getVideoSize() = VideoSize(320, 180)
        }
        val session = Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        val playback = VodPlayback(paused, api = session.api)
        try {
            compose.setContent {
                rootView = LocalView.current
                VodVideo(playback, Modifier.size(360.dp, 100.dp), media = AndroidMediaFiles(context))
            }
            val playerView = compose.runOnIdle {
                checkNotNull(findPlayerView(checkNotNull(rootView))).apply {
                    setControllerAnimationEnabled(false)
                    controllerShowTimeoutMs = 0
                    showController()
                }
            }
            compose.waitForIdle()
            compose.onNodeWithText("Save this frame").assertDoesNotExist()
            compose.runOnIdle { playerView.hideController() }
            compose.waitForIdle()
            compose.onNodeWithText("Save this frame").assertExists()
        } finally {
            compose.runOnIdle { real.release() }
        }
    }

    @Test
    fun positionLoopPausesInTheBackgroundAndResumesInForeground() {
        val url = serverRule.server.url("/vod/loop/index.m3u8").toString()
        val session = Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        val positions = mutableListOf<Long>()
        var fakePosition = 1_000L
        compose.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder ->
                    val real = builder.build()
                    object : ExoPlayer by real {
                        override fun getPlaybackState() = Player.STATE_READY
                        override fun getPlayWhenReady() = true
                        override fun getCurrentPosition() = fakePosition
                    }.also(players::add)
                },
            ) {
                rememberVodPlayback(session, url, onPosition = { positions += it })
            }
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertTrue("Position loop ticks while STARTED: $positions", positions.size >= 2)

        background()
        val countBeforeBackground = positions.size
        fakePosition = 5_000L
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        assertEquals("Position loop must pause while stopped in background", countBeforeBackground, positions.size)

        foreground()
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertTrue("Position loop resumes on STARTED", positions.size > countBeforeBackground)
        assertEquals(5_000L, positions.last())
    }

    @Test
    fun endedCallbackFiresOncePerEndedTransitionAcrossRealisticBackgroundRoundTripAndRewind() {
        val url = serverRule.server.url("/vod/ended/index.m3u8").toString()
        val session = Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        var endedCount = 0
        lateinit var harness: FakeEndedPlayer
        compose.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder ->
                    FakeEndedPlayer(builder.build()).also {
                        harness = it
                        players.add(it.player)
                    }.player
                },
            ) {
                rememberVodPlayback(session, url, onEnded = { endedCount++ })
            }
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        assertEquals(0, endedCount)

        // Reaching STATE_ENDED fires onEnded exactly once across multiple 250 ms ticks.
        compose.runOnIdle { harness.transitionTo(Player.STATE_ENDED) }
        compose.mainClock.advanceTimeBy(1_500)
        compose.waitForIdle()
        assertEquals("onEnded must fire once per ended transition", 1, endedCount)

        // Realistic background round trip: ON_STOP stops player to IDLE, ON_START seeks/prepares
        // through BUFFERING (with at least one 250 ms tick during BUFFERING) and settles back at ENDED.
        background()
        assertEquals(Player.STATE_IDLE, harness.state)
        assertFalse(harness.playWhenReady)

        foreground()
        assertEquals(Player.STATE_BUFFERING, harness.state)
        assertTrue(harness.playWhenReady)
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        compose.runOnIdle { harness.transitionTo(Player.STATE_ENDED) }
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertEquals("Returning on an already-ended clip must not re-fire onEnded", 1, endedCount)

        // Rewinding back to READY and ending again fires onEnded a second time.
        compose.runOnIdle { harness.transitionTo(Player.STATE_READY) }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        compose.runOnIdle { harness.transitionTo(Player.STATE_ENDED) }
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertEquals("Reaching the end again after rewind fires onEnded once more", 2, endedCount)
    }

    @Test
    fun seekLandingOnEndedWithoutPassingThroughReadyRearmsEndedCallback() {
        val url = serverRule.server.url("/vod/seek-end/index.m3u8").toString()
        val session = Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        var endedCount = 0
        lateinit var harness: FakeEndedPlayer
        compose.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder ->
                    FakeEndedPlayer(builder.build()).also {
                        harness = it
                        players.add(it.player)
                    }.player
                },
            ) {
                rememberVodPlayback(session, url, onEnded = { endedCount++ })
            }
        }
        compose.waitForIdle()

        compose.runOnIdle { harness.transitionTo(Player.STATE_ENDED) }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        assertEquals(1, endedCount)

        // User seek from ENDED goes ENDED -> BUFFERING -> ENDED synchronously (never passing through READY).
        compose.runOnIdle {
            harness.notifySeek(30_000L)
            harness.transitionTo(Player.STATE_BUFFERING)
            harness.transitionTo(Player.STATE_ENDED)
        }
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertEquals("Seek landing at end without READY must re-arm onEnded once", 2, endedCount)
    }

    private class FakeEndedPlayer(private val real: ExoPlayer) {
        private val listeners = mutableListOf<Player.Listener>()
        var state: Int = Player.STATE_READY
            private set
        var playWhenReady: Boolean = true
            private set

        val player: ExoPlayer = object : ExoPlayer by real {
            override fun addListener(listener: Player.Listener) {
                listeners += listener
                real.addListener(listener)
            }

            override fun removeListener(listener: Player.Listener) {
                listeners -= listener
                real.removeListener(listener)
            }

            override fun getPlaybackState(): Int = this@FakeEndedPlayer.state

            override fun getPlayWhenReady(): Boolean = this@FakeEndedPlayer.playWhenReady

            override fun hasNextMediaItem() = false

            override fun setPlayWhenReady(playWhenReady: Boolean) {
                val changed = this@FakeEndedPlayer.playWhenReady != playWhenReady
                this@FakeEndedPlayer.playWhenReady = playWhenReady
                if (changed) {
                    listeners.toList().forEach {
                        it.onPlayWhenReadyChanged(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                    }
                }
            }

            override fun play() {
                setPlayWhenReady(true)
            }

            override fun stop() {
                transitionTo(Player.STATE_IDLE)
            }

            override fun prepare() {
                transitionTo(Player.STATE_BUFFERING)
            }

            override fun seekTo(positionMs: Long) {
                notifySeek(positionMs)
            }
        }

        fun transitionTo(nextState: Int) {
            state = nextState
            listeners.toList().forEach { it.onPlaybackStateChanged(nextState) }
        }

        fun notifySeek(positionMs: Long) {
            val info = Player.PositionInfo(null, 0, null, null, 0, positionMs, positionMs, -1, -1)
            listeners.toList().forEach { it.onPositionDiscontinuity(info, info, Player.DISCONTINUITY_REASON_SEEK) }
        }
    }

    private fun findPlayerView(root: View): PlayerView? = when (root) {
        is PlayerView -> root
        is ViewGroup -> (0 until root.childCount).firstNotNullOfOrNull { findPlayerView(root.getChildAt(it)) }
        else -> null
    }
}
