package com.jtn.frigateviewer.ui

import android.content.pm.PackageManager
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.jtn.frigateviewer.data.HttpException
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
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
import org.robolectric.Shadows.shadowOf

/** Live video in the floating window: only the picture, and a ratio Android accepts. */
@RunWith(RobolectricTestRunner::class)
class PipTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val players = mutableListOf<StreamPlayer>()

    private fun show(): Pair<AppViewModel, PipController> {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "Driveway"}}}""")
                "/api/review" -> json("[]")
                else -> json("{}")
            }
        }
        val store = testSettingsStore(File(temp.root, "server.preferences_pb"), scope)
        runBlocking { store.save(ServerSettings(baseUrl = serverRule.server.url("/").toString())) }
        val vm = AppViewModel(SavedStateHandle(), store)
        shadowOf(compose.activity.packageManager).setSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE, true)
        val pip = PipController(compose.activity)
        compose.setContent {
            CompositionLocalProvider(
                LocalPip provides pip,
                LocalPlayerFactory provides { StreamPlayer(it.build()).also(players::add) },
            ) { App(vm) }
        }
        compose.awaitMain { vm.cameras is Remote.Ready }
        compose.runOnIdle { vm.nav.openCamera("driveway") }
        compose.waitForIdle()
        return vm to pip
    }

    @Test
    fun theFloatingWindowShowsOnlyTheVideo() {
        val (_, pip) = show()
        compose.onNodeWithContentDescription("Back").assertExists()
        compose.onNodeWithContentDescription("Fullscreen").assertExists()

        compose.runOnIdle { pip.inPip = true }

        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        compose.onNodeWithContentDescription("Fullscreen").assertDoesNotExist()
        compose.onNodeWithContentDescription("Unmute").assertDoesNotExist()
    }

    @Test
    fun homeFollowsRenderedPlaybackThroughEndStallAndRecovery() {
        val (_, pip) = show()
        fun mayFloat() = compose.runOnIdle { pip.params().isAutoEnterEnabled }
        val first = compose.runOnIdle { players.single() }
        assertFalse(mayFloat())
        compose.runOnIdle { first.frame() }
        compose.onNodeWithText("LIVE").assertExists()
        assertTrue(mayFloat())
        compose.runOnIdle {
            pip.inPip = true
            first.state(Player.STATE_ENDED)
        }
        compose.onNodeWithText("LIVE").assertDoesNotExist()
        compose.onNodeWithText("CONNECTING").assertExists()
        assertFalse(mayFloat())

        compose.mainClock.advanceTimeBy(LiveRetry.RETRY_DELAY_MS + 50)
        val second = compose.runOnIdle { players.last() }
        assertTrue(first !== second)
        compose.runOnIdle {
            second.frame()
            pip.inPip = false
        }
        assertTrue(mayFloat())
        compose.runOnIdle { second.state(Player.STATE_BUFFERING) }
        compose.waitForIdle()
        assertTrue(mayFloat())
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("LIVE").assertExists()
        assertEquals(1f, compose.runOnIdle { second.surface!!.alpha })
        compose.runOnIdle { second.state(Player.STATE_READY) }
        assertEquals(2, compose.runOnIdle { players.size })
        assertTrue(mayFloat())
        compose.runOnIdle { second.state(Player.STATE_BUFFERING) }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(LiveRetry.REFILL_GRACE_MS + 50)
        compose.onNodeWithText("BUFFERING").assertExists()
        compose.onNodeWithContentDescription("Buffering video from Driveway").assertExists()
        compose.onNodeWithContentDescription("Snapshot of Driveway").assertDoesNotExist()
        compose.onNodeWithText("LIVE").assertDoesNotExist()
        assertTrue(mayFloat())
        checkBufferingInPip(pip, second)
        compose.mainClock.advanceTimeBy(LiveRetry.STALL_TIMEOUT_MS - BUFFERING_ANNOUNCEMENT_MS + 50)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(LiveRetry.RETRY_DELAY_MS + 50)
        assertEquals(3, compose.runOnIdle { players.size })
        assertFalse(mayFloat())
        compose.runOnIdle {
            pip.inPip = false
            players.last().denied()
        }
        compose.onNodeWithText("Snapshot · Live access denied").assertExists()
        compose.mainClock.advanceTimeBy(LiveRetry.RETRY_DELAY_MS * 2)
        assertEquals("No automatic retry for a 403", 3, compose.runOnIdle { players.size })

        compose.onNodeWithText("Snapshot · Live access denied").performClick()
        compose.awaitMain { players.size == 4 }
        assertFalse(mayFloat())
        compose.runOnIdle { players.last().frame() }
        compose.onNodeWithText("LIVE").assertExists()
        assertTrue(mayFloat())
    }

    private fun checkBufferingInPip(pip: PipController, player: StreamPlayer) {
        compose.onNodeWithContentDescription("Picture in picture").assertExists()
        fun bufferingRegion() = compose.onNodeWithText("BUFFERING").fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion)
        assertEquals(null, bufferingRegion())
        compose.mainClock.advanceTimeBy(BUFFERING_ANNOUNCEMENT_MS - LiveRetry.REFILL_GRACE_MS + 50)
        assertEquals(LiveRegionMode.Polite, bufferingRegion())
        compose.runOnIdle { pip.inPip = true }
        compose.onNodeWithText("BUFFERING").assertExists()
        assertEquals(1f, compose.runOnIdle { player.surface!!.alpha })
    }

    @Test
    fun aShortRefillKeepsTheRenderedSurfaceAndHomeOfferWithoutRequestingASnapshot() {
        val (vm, pip) = show()
        val player = compose.runOnIdle { players.single().also { it.frame() } }
        compose.onNodeWithText("LIVE").assertExists()
        val snapshot = compose.runOnIdle { vm.snapshots["driveway"] }
        compose.runOnIdle { player.state(Player.STATE_BUFFERING) }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(LiveRetry.REFILL_GRACE_MS / 2)
        assertTrue(compose.runOnIdle { pip.params().isAutoEnterEnabled })
        assertEquals(1f, compose.runOnIdle { player.surface!!.alpha })
        compose.onNodeWithText("BUFFERING").assertDoesNotExist()
        compose.onNodeWithText("Last available image").assertDoesNotExist()
        compose.runOnIdle { player.state(Player.STATE_READY) }
        compose.mainClock.advanceTimeBy(LiveRetry.STALL_TIMEOUT_MS + 50)
        compose.onNodeWithText("LIVE").assertExists()
        assertEquals(snapshot, compose.runOnIdle { vm.snapshots["driveway"] })
        assertEquals(1, compose.runOnIdle { players.size })
    }

    @Test
    fun repeatedlyEndedStreamsReachEndedFallback() = exhaustRetries(Player.STATE_ENDED, "Snapshot · Stream ended")

    @Test
    fun repeatedlyStalledStreamsReachStalledFallback() = exhaustRetries(Player.STATE_BUFFERING, "Snapshot · Stream stalled")

    private fun exhaustRetries(stop: Int, label: String) {
        val (_, pip) = show()
        repeat(LiveRetry.MAX_RETRIES + 1) { index ->
            val player = compose.runOnIdle { players[index].also { it.frame() } }
            compose.onNodeWithText("LIVE").assertExists()
            compose.runOnIdle { player.state(stop) }
            compose.waitForIdle()
            if (stop == Player.STATE_BUFFERING) compose.mainClock.advanceTimeBy(LiveRetry.STALL_TIMEOUT_MS + 50)
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(LiveRetry.RETRY_DELAY_MS + 50)
        }
        compose.onNodeWithText(label).assertExists()
        compose.onNodeWithText("LIVE").assertDoesNotExist()
        assertFalse(compose.runOnIdle { pip.params().isAutoEnterEnabled })
        compose.mainClock.advanceTimeBy(LiveRetry.STALL_TIMEOUT_MS)
        assertEquals(LiveRetry.MAX_RETRIES + 1, compose.runOnIdle { players.size })
        compose.onNodeWithText(label).performClick()
        compose.awaitMain { players.size == LiveRetry.MAX_RETRIES + 2 }
        // A manual retry is a fresh connection and may take longer to deliver its first frame.
        compose.mainClock.advanceTimeBy(LiveRetry.STALL_TIMEOUT_MS + LiveRetry.RETRY_DELAY_MS + 150)
        compose.waitForIdle()
        assertEquals(LiveRetry.MAX_RETRIES + 2, compose.runOnIdle { players.size })
        compose.onNodeWithText("CONNECTING").assertExists()
        compose.runOnIdle { players.last().frame() }
        assertTrue(compose.runOnIdle { pip.params().isAutoEnterEnabled })
    }

    @Test
    fun reconnectsThatNeverRenderAfterAStallReachFallback() {
        val (_, pip) = show()
        compose.runOnIdle { players.single().frame() }
        compose.onNodeWithText("LIVE").assertExists()
        compose.runOnIdle { players.single().state(Player.STATE_BUFFERING) }
        repeat(LiveRetry.MAX_RETRIES + 1) {
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(LiveRetry.STALL_TIMEOUT_MS + 50)
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(LiveRetry.RETRY_DELAY_MS + 50)
        }
        compose.onNodeWithText("Snapshot · Stream stalled").assertExists()
        assertEquals(LiveRetry.MAX_RETRIES + 1, compose.runOnIdle { players.size })
        assertFalse(compose.runOnIdle { pip.params().isAutoEnterEnabled })
    }

    /** Delivers Media3 callbacks in order without relying on a host codec or a remote stream. */
    private class StreamPlayer(player: ExoPlayer) : ExoPlayer by player {
        var surface: TextureView? = null
        override fun setVideoTextureView(textureView: TextureView?) {
            surface = textureView
        }
        private val listeners = mutableSetOf<Player.Listener>()
        private var playback = Player.STATE_BUFFERING
        override fun prepare() = Unit
        override fun addListener(listener: Player.Listener) {
            listeners += listener
        }
        override fun removeListener(listener: Player.Listener) {
            listeners -= listener
        }
        override fun getPlaybackState() = playback
        override fun isPlaying() = playback == Player.STATE_READY

        fun state(value: Int) {
            playback = value
            listeners.forEach {
                it.onPlaybackStateChanged(value)
                it.onIsPlayingChanged(isPlaying)
            }
        }

        fun frame() {
            state(Player.STATE_READY)
            listeners.forEach { it.onRenderedFirstFrame() }
        }

        fun unsupported() {
            val error = PlaybackException("codec", null, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)
            listeners.forEach { it.onPlayerError(error) }
        }

        fun denied() {
            val error = PlaybackException("denied", HttpException(403, "forbidden"), PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
            listeners.forEach { it.onPlayerError(error) }
        }
    }

    @Test
    fun unsupportedVideoGoesStraightToAReasonWithRetry() {
        val (_, pip) = show()
        compose.runOnIdle { players.single().unsupported() }
        compose.onNodeWithText("Snapshot · Unsupported video").assertExists()
        compose.mainClock.advanceTimeBy(LiveRetry.RETRY_DELAY_MS * 2)
        assertEquals(1, compose.runOnIdle { players.size })
        assertFalse(compose.runOnIdle { pip.params().isAutoEnterEnabled })
    }

    @Test
    fun tappingTheVideoShowsItLargerUntilClosed() {
        show()
        val video = SemanticsMatcher("opens larger") {
            SemanticsActions.OnClick in it.config &&
                it.config[SemanticsActions.OnClick].label == "Show larger"
        }
        compose.onNode(video).performClick()

        // Alone and zoomable: the header and the camera's activity are gone, the stream plays on.
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        compose.onNodeWithText("Activity · last 24 hours").assertDoesNotExist()
        compose.onNode(video).assertDoesNotExist()
        compose.onNodeWithContentDescription("Unmute").assertExists()

        compose.onNodeWithContentDescription("Close").performClick()
        compose.onNodeWithContentDescription("Back").assertExists()
        compose.onNode(video).assertExists()
    }

    @Test
    fun ratiosAreKeptWithinWhatAndroidAllows() {
        assertEquals(16f / 9f, rational(16f / 9f).toFloat(), 0.001f)
        assertEquals(2.39f, rational(4f).toFloat(), 0.001f)
        assertEquals(1 / 2.39f, rational(0.2f).toFloat(), 0.001f)
    }
}
