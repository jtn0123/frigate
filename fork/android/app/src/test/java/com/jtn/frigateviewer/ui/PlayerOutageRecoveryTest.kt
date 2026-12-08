package com.jtn.frigateviewer.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import com.jtn.frigateviewer.data.Remote
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Recovery edge-case tests for non-Timeline players: HTTP 502 during an outage, paused-clip
 * recovery respecting playWhenReady, and late Moment / SavedClip lookup failures after recovery.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
@RunWith(RobolectricTestRunner::class)
class PlayerOutageRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val singleCamera = """{"cameras":{"driveway":{"friendly_name":"Driveway"}},"go2rtc":{"streams":{}}}"""
    private val day = LocalDate.of(2024, 3, 8)
    private val fixedNow = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()

    @After
    fun tearDown() = scope.cancel()

    private fun reviewJson() =
        """[{"id":"e1","camera":"driveway","start_time":${fixedNow - 300},"end_time":${fixedNow - 154},
            "has_been_reviewed":false,"severity":"alert","thumb_path":"/media/frigate/clips/review/e1.webp",
            "data":{"objects":["person"],"zones":[],"audio":[]}}]"""

    private fun openSocket(socketRef: AtomicReference<WebSocket?>) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            socketRef.set(webSocket)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }

    private fun confirmFeedOutage(
        vm: AppViewModel,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
    ) {
        val beforeDrop = wsAttempts.get()
        socket.get()?.close(1001, "paused")
        compose.awaitMain { !vm.feed.connected }
        compose.mainClock.advanceTimeBy(2_500)
        compose.awaitMain { wsAttempts.get() >= beforeDrop + 1 }
        compose.mainClock.advanceTimeBy(4_500)
        compose.awaitMain { vm.feed.outageSignal >= 1 }
    }

    private fun advanceReconnect(vm: AppViewModel) {
        repeat(6) {
            if (vm.feed.connected && vm.cameraStatus.cachedAt == null) return
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
        }
    }

    private fun showHarnessApp(
        harness: PlayerTestHarness,
        routes: (RecordedRequest) -> MockResponse?,
    ): AppViewModel = compose.showApp(
        server.server,
        temp.root,
        scope,
        content = { model ->
            CompositionLocalProvider(
                LocalPlayerFactory provides { harness.wrap(it.build()) },
                LocalClock provides { fixedNow * 1000 },
            ) {
                Phone(false) { App(model) }
            }
        },
        routes = routes,
    )

    private fun showPlayersApp(
        players: MutableList<ExoPlayer>,
        routes: (RecordedRequest) -> MockResponse?,
    ): AppViewModel = compose.showApp(
        server.server,
        temp.root,
        scope,
        content = { model ->
            CompositionLocalProvider(
                LocalPlayerFactory provides { it.build().also(players::add) },
                LocalClock provides { fixedNow * 1000 },
            ) {
                Phone(false) { App(model) }
            }
        },
        routes = routes,
    )

    @OptIn(UnstableApi::class)
    private fun http502Error(): PlaybackException = PlaybackException(
        "502",
        HttpDataSource.InvalidResponseCodeException(502, null, null, emptyMap(), DataSpec(Uri.EMPTY), ByteArray(0)),
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    )

    private fun route502(
        request: RecordedRequest,
        down: AtomicBoolean,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
        vodAttempts: AtomicInteger,
    ): MockResponse? = when {
        request.url.encodedPath == "/api/fork/app/config" -> if (down.get()) json("{}", 502) else json(singleCamera)
        request.url.encodedPath == "/api/review" -> if (down.get()) json("{}", 502) else json(reviewJson())
        request.url.encodedPath.startsWith("/vod/") -> {
            vodAttempts.incrementAndGet()
            if (down.get()) json("{}", 502) else MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
        }
        request.url.encodedPath == "/ws" -> {
            wsAttempts.incrementAndGet()
            if (down.get()) json("{}", 502) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
        }
        else -> null
    }

    @Test
    fun eventPlayer502DuringOutageAutoRecoversWithoutTap() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vodAttempts = AtomicInteger()
        val harness = PlayerTestHarness()
        val vm = showHarnessApp(harness) { route502(it, down, socket, wsAttempts, vodAttempts) }
        compose.awaitMain { vm.feed.connected && vm.reviews is Remote.Ready }
        compose.runOnIdle { vm.openEvent(vm.reviewById("e1")!!) }
        compose.awaitMain { harness.ready }

        compose.runOnIdle {
            harness.state = Player.STATE_READY
            harness.positionMs = 50_000L
            harness.notifyState(Player.STATE_READY)
        }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()

        // Frigate restarts behind nginx (502 on /vod/, /api, and /ws); player errors with 502 before shared outage confirms.
        down.set(true)
        compose.runOnIdle {
            harness.real.stop()
            harness.state = Player.STATE_IDLE
            harness.positionMs = 0L
            harness.notifyError(http502Error())
        }
        confirmFeedOutage(vm, socket, wsAttempts)
        compose.awaitText("Can't reach Frigate")

        // Frigate returns: latched outage error recovers automatically at 50 s without tapping Retry.
        val vodBefore = vodAttempts.get()
        down.set(false)
        harness.state = null
        harness.positionMs = null
        advanceReconnect(vm)
        compose.awaitMain(what = "502 outage auto-recovers without tap") {
            vm.feed.connected && vm.cameraStatus.cachedAt == null && vodAttempts.get() > vodBefore
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        assertEquals(50_000L, compose.runOnIdle { harness.real.currentPosition })
    }

    @Test
    fun pausedEventPlayerDoesNotAutoStartPlaybackOnAutomaticRecovery() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vodAttempts = AtomicInteger()
        val harness = PlayerTestHarness()
        val vm = showHarnessApp(harness) { route502(it, down, socket, wsAttempts, vodAttempts) }
        compose.awaitMain { vm.feed.connected && vm.reviews is Remote.Ready }
        compose.runOnIdle { vm.openEvent(vm.reviewById("e1")!!) }
        compose.awaitMain { harness.ready }

        // User pauses the clip at 40 s, then an outage hits and errors the player.
        compose.runOnIdle {
            harness.real.pause()
            harness.state = Player.STATE_READY
            harness.positionMs = 40_000L
            harness.notifyState(Player.STATE_READY)
        }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        down.set(true)
        compose.runOnIdle {
            harness.real.stop()
            harness.state = Player.STATE_IDLE
            harness.notifyError(http502Error())
        }
        confirmFeedOutage(vm, socket, wsAttempts)
        compose.awaitText("Can't reach Frigate")

        // Server returns: clears notice and prepares at 40 s while staying paused (playWhenReady == false).
        val vodBefore = vodAttempts.get()
        down.set(false)
        harness.state = null
        harness.positionMs = null
        advanceReconnect(vm)
        compose.awaitMain(what = "paused player auto-recovers without calling play()") {
            vm.feed.connected && vm.cameraStatus.cachedAt == null && vodAttempts.get() > vodBefore
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(40_000L, harness.real.currentPosition)
            assertFalse("Automatic recovery must not start playback when paused", harness.real.playWhenReady)
        }
    }

    @Test
    fun momentLookupFailingAfterRecoveryRetriesAutomatically() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val coverageCalls = AtomicInteger()
        val holdFirst = CountDownLatch(1)
        val firstStarted = CountDownLatch(1)
        val momentAt = fixedNow - 600
        val players = mutableListOf<ExoPlayer>()
        try {
            val vm = showPlayersApp(players) { request ->
                momentLateLookupRoute(request, down, socket, wsAttempts, coverageCalls, firstStarted, holdFirst, momentAt)
            }
            compose.awaitMain { vm.feed.connected }
            compose.runOnIdle { vm.nav.push(Overlay.Moment(momentAt, camera = "driveway")) }
            compose.awaitMain { firstStarted.count == 0L }

            down.set(true)
            confirmFeedOutage(vm, socket, wsAttempts)
            compose.awaitText("Can't reach Frigate")
            down.set(false)
            advanceReconnect(vm)
            compose.awaitMain { vm.feed.connected && vm.cameraStatus.cachedAt == null }

            holdFirst.countDown()
            compose.awaitMain(what = "Moment retries after late lookup failure and opens player") {
                coverageCalls.get() >= 2 && players.size == 1
            }
            compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        } finally {
            holdFirst.countDown()
        }
    }

    @Test
    fun savedClipLookupFailingAfterRecoveryRetriesAutomatically() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val exportCalls = AtomicInteger()
        val holdFirst = CountDownLatch(1)
        val firstStarted = CountDownLatch(1)
        val players = mutableListOf<ExoPlayer>()
        try {
            val vm = showPlayersApp(players) { request ->
                clipLateLookupRoute(request, down, socket, wsAttempts, exportCalls, firstStarted, holdFirst)
            }
            compose.awaitMain { vm.feed.connected }
            compose.runOnIdle { vm.nav.push(Overlay.SavedClips("clip1")) }
            compose.awaitMain { firstStarted.count == 0L }

            down.set(true)
            confirmFeedOutage(vm, socket, wsAttempts)
            compose.awaitText("Can't reach Frigate")
            down.set(false)
            advanceReconnect(vm)
            compose.awaitMain { vm.feed.connected && vm.cameraStatus.cachedAt == null }

            holdFirst.countDown()
            compose.awaitMain(what = "SavedClip retries after late lookup failure and opens player") {
                exportCalls.get() >= 2 && players.size == 1
            }
            compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        } finally {
            holdFirst.countDown()
        }
    }

    private fun momentLateLookupRoute(
        request: RecordedRequest,
        down: AtomicBoolean,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
        coverageCalls: AtomicInteger,
        firstStarted: CountDownLatch,
        holdFirst: CountDownLatch,
        momentAt: Long,
    ): MockResponse? = when (request.url.encodedPath) {
        "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
        "/api/review" -> json("[]")
        "/api/driveway/recordings/coverage" -> if (coverageCalls.incrementAndGet() == 1) {
            firstStarted.countDown()
            holdFirst.await(15, TimeUnit.SECONDS)
            json("{}", 503)
        } else {
            json("""{"timelines":{"auto":[{"start_time":$momentAt,"end_time":${momentAt + 60},"duration":62500}]}}""")
        }
        "/ws" -> {
            wsAttempts.incrementAndGet()
            if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
        }
        else -> if (request.url.encodedPath.startsWith("/vod/")) {
            MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
        } else {
            null
        }
    }

    private fun clipLateLookupRoute(
        request: RecordedRequest,
        down: AtomicBoolean,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
        exportCalls: AtomicInteger,
        firstStarted: CountDownLatch,
        holdFirst: CountDownLatch,
    ): MockResponse? {
        val clipJson =
            """{"id":"clip1","camera":"driveway","name":"Porch clip","date":${fixedNow - 600}.0,
                "video_path":"/media/frigate/exports/clip1.mp4","in_progress":false}"""
        return when (request.url.encodedPath) {
            "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
            "/api/review" -> json("[]")
            "/api/exports/clip1" -> if (exportCalls.incrementAndGet() == 1) {
                firstStarted.countDown()
                holdFirst.await(15, TimeUnit.SECONDS)
                json("{}", 503)
            } else {
                json(clipJson)
            }
            "/exports/clip1.mp4" -> MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
            "/ws" -> {
                wsAttempts.incrementAndGet()
                if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
            }
            else -> null
        }
    }
}
