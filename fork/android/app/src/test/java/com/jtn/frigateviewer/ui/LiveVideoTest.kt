package com.jtn.frigateviewer.ui

import android.content.Context
import android.media.AudioManager
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.waitOnMain
import java.time.Duration
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Live video reconnects after a failure only while the app is on screen. */
@RunWith(RobolectricTestRunner::class)
class LiveVideoTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    /** Every player the video made, in order. */
    private val players = mutableListOf<ExoPlayer>()

    private val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun aFailureJustBeforeLeavingWaitsForTheAppToReturn() {
        // The stream is refused, so the first player fails and a reconnect is due.
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(404).build()
        }
        val session =
            Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        // Time stands still unless the test moves it, so the reconnect's wait cannot pass unseen.
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder -> builder.build().also(players::add) },
            ) { LiveVideo(session, "driveway", "driveway", muted = true) }
        }
        compose.mainClock.advanceTimeByFrame()
        awaitFailure()

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.mainClock.advanceTimeBy(LiveRetry.RETRY_DELAY_MS * 2)
        assertEquals("No new player in the background", 1, compose.runOnIdle { players.size })

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.mainClock.advanceTimeByFrame()
        assertEquals("A fresh one on return", 2, compose.runOnIdle { players.size })
    }

    @Test
    fun aNewWayToTheServerStartsTheStreamAgain() {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(404).build()
        }
        val session =
            Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        var route by mutableIntStateOf(0)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder -> builder.build().also(players::add) },
            ) { LiveVideo(session, "driveway", "driveway", muted = true, route = route) }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(1)
        assertEquals(1, compose.runOnIdle { players.size })

        // Another VPN came up, or the tunnel answered: the stream is on the old way.
        compose.runOnIdle { route = 1 }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        assertEquals(2, compose.runOnIdle { players.size })
    }

    @Test
    fun composedWhileStoppedDoesNotCreatePlayerUntilStarted() {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(404).build()
        }
        val session =
            Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        owner.registry.currentState = Lifecycle.State.CREATED
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder -> builder.build().also(players::add) },
            ) { LiveVideo(session, "driveway", "driveway", muted = false) }
        }
        compose.mainClock.advanceTimeBy(LiveRetry.RETRY_DELAY_MS * 2)
        compose.runOnIdle {
            assertEquals("No player while CREATED", 0, players.size)
            assertEquals("No server requests while CREATED", 0, serverRule.server.requestCount)
        }

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            assertEquals("Player starts once STARTED", 1, players.size)
            assertTrue(players.single().playWhenReady)
        }
    }

    @Test
    fun unmutedLiveVideoPlayerTakesAudioFocusOnlyWhileStartedAndAbandonsOnStop() {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(404).build()
        }
        val session =
            Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        owner.registry.currentState = Lifecycle.State.CREATED
        val audio = shadowOf(
            ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.AUDIO_SERVICE) as AudioManager,
        )
        val retry = LiveRetry()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder -> builder.build().also(players::add) },
            ) {
                // Compose LiveVideoPlayer directly so a player exists while CREATED, exercising its own lifecycle gate.
                LiveVideoPlayer(
                    session = session,
                    stream = "driveway",
                    muted = false,
                    silenced = false,
                    onSilenced = {},
                    route = 0,
                    covered = false,
                    retry = retry,
                    lifecycle = owner.lifecycle,
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            val player = players.single()
            player.awaitPlaybackThread()
            assertNull("No audio focus while CREATED even with an existing player", audio.lastAudioFocusRequest)
        }

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            players.single().awaitPlaybackThread()
            assertTrue("Unmuted playback takes audio focus once STARTED", audio.lastAudioFocusRequest != null)
        }

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            players.single().awaitPlaybackThread()
            assertTrue("Stopping abandons audio focus", audio.lastAbandonedAudioFocusRequest != null)
        }
    }

    @Test
    fun composedBehindALockedLockGateDoesNotStartVideoUntilUnlocked() {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(404).build()
        }
        val session =
            Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        val audio = shadowOf(
            ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.AUDIO_SERVICE) as AudioManager,
        )
        var locked by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder -> builder.build().also(players::add) },
            ) {
                LockGate(isLocked = { locked }, lock = { Text("Locked") }) {
                    LiveVideo(session, "driveway", "driveway", muted = false)
                }
            }
        }
        compose.mainClock.advanceTimeBy(LiveRetry.RETRY_DELAY_MS * 2)
        assertEquals("No player behind lock screen", 0, compose.runOnIdle { players.size })

        compose.runOnIdle { locked = false }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            assertEquals("Player starts on unlock", 1, players.size)
            players.single().awaitPlaybackThread()
            assertTrue("Unlocked unmuted stream takes audio focus", audio.lastAudioFocusRequest != null)
        }

        compose.runOnIdle { locked = true }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            assertTrue("Player released when locked again", players.single().isReleased)
            assertTrue("Locking abandons audio focus", audio.lastAbandonedAudioFocusRequest != null)
        }
    }

    @Test
    fun routeChangeWhileStoppedOrCoveredDefersReconnectUntilVisible() {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(404).build()
        }
        val session =
            Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        owner.registry.currentState = Lifecycle.State.CREATED
        var route by mutableIntStateOf(0)
        var covered by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder -> builder.build().also(players::add) },
            ) { LiveVideo(session, "driveway", "driveway", muted = true, route = route, covered = covered) }
        }
        compose.mainClock.advanceTimeByFrame()

        // Route changes while stopped before first start must not build a player.
        compose.runOnIdle { route = 1 }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(0, compose.runOnIdle { players.size })

        // First start builds exactly one player on the latest route.
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, compose.runOnIdle { players.size })

        // Route change while stopped after starting builds no player until resumed, then exactly one.
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { route = 2 }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, compose.runOnIdle { players.size })

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        assertEquals(2, compose.runOnIdle { players.size })

        // Route change while covered defers reconnect until uncovered.
        compose.runOnIdle { covered = true }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { route = 3 }
        compose.mainClock.advanceTimeByFrame()
        assertEquals("Deferred while covered", 2, compose.runOnIdle { players.size })

        compose.runOnIdle { covered = false }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        assertEquals("Reconnects once uncovered", 3, compose.runOnIdle { players.size })
    }

    @OptIn(UnstableApi::class)
    @Test
    fun catchUpLoopRunsOnlyWhileStartedAndShowingVideo() {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = if (request.url.encodedPath == "/live/mse/api/ws") {
                MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {}).build()
            } else {
                MockResponse.Builder().code(404).build()
            }
        }
        val session =
            Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()), onTokenRenewed = {})
        var wrapped: CatchUpProbePlayer? = null
        val retry = LiveRetry()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalPlayerFactory provides { builder -> CatchUpProbePlayer(builder.build()).also { wrapped = it } },
            ) {
                // Compose LiveVideoPlayer directly so it stays composed across ON_STOP, directly exercising repeatOnLifecycle.
                LiveVideoPlayer(
                    session = session,
                    stream = "driveway",
                    muted = true,
                    silenced = false,
                    onSilenced = {},
                    route = 0,
                    covered = false,
                    retry = retry,
                    lifecycle = owner.lifecycle,
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        val player = requireNotNull(wrapped)

        // Still CONNECTING (showing snapshot, not video): catch-up loop must not run.
        advanceAllClocks(5_000)
        assertEquals("No catch-up polling before video shows", 0, compose.runOnIdle { player.bufferedReads })

        // Video renders and plays with a 4 s backlog: catch-up speeds up to 1.5x.
        compose.runOnIdle {
            player.lagMs = 4_000L
            player.markPlaying()
        }
        compose.waitForIdle()
        advanceAllClocks(1_500)
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue("Catch-up polled while playing", player.bufferedReads > 0)
            assertEquals(1.5f, player.playbackParameters.speed, 0.01f)
        }

        // Stopped while still composed: repeatOnLifecycle(STARTED) stops the catch-up loop.
        compose.runOnIdle {
            owner.registry.currentState = Lifecycle.State.CREATED
            player.bufferedReads = 0
        }
        advanceAllClocks(5_000)
        assertEquals("No catch-up polling while stopped", 0, compose.runOnIdle { player.bufferedReads })

        // Resumed again: repeatOnLifecycle(STARTED) resumes the catch-up loop.
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        advanceAllClocks(1_500)
        assertTrue("Catch-up resumes when started again", compose.runOnIdle { player.bufferedReads > 0 })
    }

    /** Advances both Compose's test clock and Android's main looper (used by repeatOnLifecycle). */
    private fun advanceAllClocks(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    /** Waits until the player's playback thread has handled audio focus changes sent to it so far. */
    private fun ExoPlayer.awaitPlaybackThread() {
        createMessage { _, _ -> }.send().blockUntilDelivered(5_000)
    }

    /** Wraps [ExoPlayer] to observe catch-up buffer reads and drive first-frame playback in tests. */
    @OptIn(UnstableApi::class)
    private class CatchUpProbePlayer(private val base: ExoPlayer) : ExoPlayer by base {
        private val listeners = mutableListOf<Player.Listener>()
        private var playing = false
        var lagMs = 0L
        var bufferedReads = 0

        override fun addListener(listener: Player.Listener) {
            listeners += listener
            base.addListener(listener)
        }

        override fun removeListener(listener: Player.Listener) {
            listeners -= listener
            base.removeListener(listener)
        }

        override fun getPlaybackState(): Int = if (playing) Player.STATE_READY else base.playbackState

        override fun isPlaying(): Boolean = playing || base.isPlaying

        override fun getCurrentPosition(): Long = 1_000L

        override fun getBufferedPosition(): Long {
            bufferedReads++
            return 1_000L + lagMs
        }

        fun markPlaying() {
            playing = true
            listeners.toList().forEach {
                it.onPlaybackStateChanged(Player.STATE_READY)
                it.onIsPlayingChanged(true)
                it.onRenderedFirstFrame()
            }
        }
    }

    /** Runs the main looper, without moving the screen's clock, until the first player has failed. */
    private fun awaitFailure() {
        // The player's own retries wait on this looper's clock.
        waitOnMain("the player to fail", stepMs = 100) { players.firstOrNull()?.playerError != null }
    }
}
