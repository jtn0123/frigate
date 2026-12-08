package com.jtn.frigateviewer.ui

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.buildHttpClient
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Virtual-clock outage speed, single-timeout suppression, and buffering pause on Review and Timeline. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
@RunWith(RobolectricTestRunner::class)
class TimelineReviewOutageTest {
    @get:Rule val temp = TemporaryFolder()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val singleCamera = """{"cameras":{"driveway":{"friendly_name":"Driveway"}},"go2rtc":{"streams":{}}}"""

    @After
    fun tearDown() = scope.cancel()

    private fun reviewJson(id: String, start: Long) =
        """{"id":"$id","camera":"driveway","start_time":$start,"end_time":${start + 15},
            "has_been_reviewed":false,"severity":"alert","thumb_path":"/media/frigate/clips/review/$id.webp",
            "data":{"objects":["person"],"zones":[],"audio":[]}}"""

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
        expectedSignal: Int,
    ) {
        val beforeDrop = wsAttempts.get()
        socket.get()?.close(1001, "paused")
        compose.awaitMain { !vm.feed.connected }
        compose.mainClock.advanceTimeBy(2_500)
        compose.awaitMain { wsAttempts.get() >= beforeDrop + 1 }
        compose.mainClock.advanceTimeBy(4_500)
        compose.awaitMain { vm.feed.outageSignal >= expectedSignal }
    }

    @Test
    fun reviewNoticeAppearsPromptlyOnSharedOutageAndRecoversAutomatically() {
        val now = System.currentTimeMillis() / 1000
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> if (down.get()) json("{}", 503) else json("[${reviewJson("a1", now - 30)}]")
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitMain { vm.feed.connected }
        compose.awaitText("Last 24 hours · 1 to review")
        compose.onNodeWithText("Alerts 1").assertExists()

        // Server goes down while user stays on Review (no 60 s poll wait and no manual refresh).
        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("Last 24 hours · 1 to review").assertIsDisplayed()
        compose.onNodeWithText("Alerts 1").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse("Silent outage check must not spin Review", vm.refreshingReviews)
            assertFalse("Silent outage check must not spin Cameras", vm.cameraStatus.refreshing)
        }

        // Server returns: live feed reconnects on the virtual clock and clears the notice automatically.
        down.set(false)
        repeat(6) {
            if (vm.feed.connected && vm.cameraStatus.cachedAt == null) return@repeat
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
        }
        compose.awaitMain { vm.feed.connected && vm.cameraStatus.cachedAt == null }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onNodeWithText("Alerts 1").assertIsDisplayed()
    }

    @Test
    fun reviewDoesNotShowNoticeOnSingleSlowRequestOrWsOnlyDrop() {
        val now = System.currentTimeMillis() / 1000
        val wsDown = AtomicBoolean(false)
        val configCalls = AtomicInteger()
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configCalls.incrementAndGet()
                    json(singleCamera)
                }
                "/api/review" -> json("[${reviewJson("a1", now - 30)}]")
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (wsDown.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitMain { vm.feed.connected }
        compose.awaitText("Alerts 1")

        // A single slow Review request (Failure.Timeout) without a confirmed outage must not flash the notice.
        compose.runOnIdle { vm.reviewStore.fetches.status.finish(vm.reviews, Remote.Failed(Failure.Timeout)) }
        compose.waitForIdle()
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Alerts 1").assertIsDisplayed()

        // If only /ws fails while HTTP still answers 200 OK, the confirming config read runs and clears without a false alarm.
        val configsBeforeDrop = configCalls.get()
        wsDown.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitMain(what = "silent confirming config read finishes") {
            configCalls.get() > configsBeforeDrop && !vm.startup.reading && vm.cameraStatus.cachedAt == null
        }
        assertEquals("Confirming read must actually run on WS-only outage", configsBeforeDrop + 1, configCalls.get())
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()

        // Two consecutive Review timeouts while cameras are reachable show Review's own notice, not "Can't reach Frigate".
        compose.runOnIdle { vm.reviewStore.fetches.status.finish(vm.reviews, Remote.Failed(Failure.Timeout)) }
        compose.awaitText("Couldn't update", substring = true)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
    }

    private fun coverageJson(now: Long): String {
        val from = now - 7000
        val to = now - 5000
        return """{"spans":[{"start_time":$from,"end_time":$to,"streams":["main"]}],"codecs_compatible":true,""" +
            """"timelines":{"auto":[{"start_time":$from,"end_time":$to,"duration":2000000}],"main":[],"sub":[]}}"""
    }

    private fun showTimelineApp(
        now: Long,
        players: MutableList<ExoPlayer>,
        onRootView: (View) -> Unit = {},
        routes: (mockwebserver3.RecordedRequest) -> MockResponse?,
    ): AppViewModel = compose.showApp(
        server.server,
        temp.root,
        scope,
        content = { model ->
            onRootView(LocalView.current)
            CompositionLocalProvider(
                LocalPlayerFactory provides { it.build().also(players::add) },
                LocalClock provides { now * 1000 },
            ) {
                Phone(false) { App(model) }
            }
        },
        routes = routes,
    )

    @Test
    fun timelineNoticeAppearsPromptlyOnSharedOutageStopsBufferingAndRecoversOnRetry() {
        val day = LocalDate.of(2024, 3, 8)
        val now = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vodAttempts = AtomicInteger()
        var rootView: View? = null
        val players = mutableListOf<ExoPlayer>()
        val vm = showTimelineApp(now, players, onRootView = { rootView = it }) { request ->
            when {
                request.url.encodedPath == "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                request.url.encodedPath == "/api/driveway/recordings/summary" -> json("""[{"day":"$day"}]""")
                request.url.encodedPath.startsWith("/api/driveway/recordings") -> json(coverageJson(now))
                request.url.encodedPath == "/api/review" -> json("[]")
                request.url.encodedPath == "/api/review/activity/motion" -> json("[]")
                request.url.encodedPath.startsWith("/vod/") -> {
                    vodAttempts.incrementAndGet()
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                }
                request.url.encodedPath == "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> null
            }
        }
        compose.awaitMain { vm.feed.connected }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", now - 6000)) }
        compose.awaitMain(what = "player buffering on Timeline") {
            players.size == 1 && players.single().playbackState == Player.STATE_BUFFERING
        }

        // Server goes down: shared outage confirmation fires on the virtual clock without waiting for VOD to time out.
        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.runOnIdle {
            assertNull("Stopped cleanly before ExoPlayer gave up", players.single().playerError)
            assertEquals("Buffering stopped while notice shows", Player.STATE_IDLE, players.single().playbackState)
            val buffering = rootView?.rootView?.findViewById<View>(androidx.media3.ui.R.id.exo_buffering)
            assertTrue("No buffering spinner under the notice", buffering == null || buffering.visibility != View.VISIBLE)
        }
        compose.onNodeWithContentDescription("Checking for recordings").assertDoesNotExist()

        // Server returns: one Retry restarts playback and clears the notice.
        val vodBefore = vodAttempts.get()
        down.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain(what = "Retry restarts player and clears shared outage") {
            vodAttempts.get() > vodBefore && vm.cameraStatus.cachedAt == null
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
    }

    @Test
    fun timelineDoesNotShowNoticeOnSingleSlowRequest() {
        val day = LocalDate.of(2024, 3, 8)
        val zone = ZoneId.systemDefault()
        val now = day.atTime(12, 0).atZone(zone).toEpochSecond()
        val players = mutableListOf<ExoPlayer>()
        val vm = showTimelineApp(now, players) { request ->
            when {
                request.url.encodedPath == "/api/fork/app/config" -> json(singleCamera)
                request.url.encodedPath == "/api/driveway/recordings/summary" -> json("""[{"day":"$day"}]""")
                request.url.encodedPath.startsWith("/api/driveway/recordings") -> json(coverageJson(now))
                request.url.encodedPath == "/api/review" -> json("[]")
                request.url.encodedPath == "/api/review/activity/motion" -> json("[]")
                request.url.encodedPath.startsWith("/vod/") ->
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                else -> null
            }
        }
        val dayWindow = TimelineDay.containing(now - 6000, now, zone)
        val range = MotionRange("driveway", dayWindow.from, dayWindow.end, 60)
        // Record a single Timeout failure on motion while the rest of Timeline is healthy.
        compose.runOnIdle {
            vm.motion.reset()
            vm.nav.push(Overlay.Timeline("driveway", now - 6000))
        }
        compose.awaitMain { players.size == 1 && vm.motion[range] is Remote.Ready }
        val timeoutApi = FrigateApi(
            buildHttpClient(null, pin = null).newBuilder().addInterceptor {
                throw java.net.SocketTimeoutException("single slow motion request")
            }.build(),
            server.server.url("/").toString(),
        )
        compose.runOnIdle { vm.motion.retry(timeoutApi, range) }
        compose.awaitMain { (vm.motion[range] as? Remote.Failed)?.failure == Failure.Timeout }

        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onNodeWithText("Motion unavailable").assertIsDisplayed()
        assertEquals("Player keeps loading on a single slow API request", Player.STATE_BUFFERING, players.single().playbackState)
    }

    @Test
    fun reviewHeaderOtherCamerasFitsWithoutEllipsisAtS24Width() {
        val status = "Last 24 hours · 33 alerts on other cameras"
        val store = ReviewStore(scope) {}
        val api = FrigateApi(buildHttpClient(null, pin = null), "http://nvr.lan:5000/")
        val today = LocalDate.of(2024, 3, 8)
        val zone = ZoneId.systemDefault()
        compose.setContent {
            FrigateTheme {
                ReviewDayPicker(store, api, today, zone, status)
            }
        }
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(status, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        val layout = results.single()
        assertFalse("Header has visual overflow at 411dp", layout.hasVisualOverflow)
        assertFalse("Header overflows height at 411dp", layout.didOverflowHeight)
        (0 until layout.lineCount).forEach { line ->
            assertFalse("Line $line ellipsized at 411dp", layout.isLineEllipsized(line))
        }
        assertTrue("Fits within two lines at 411dp", layout.lineCount <= 2)
    }
}
