package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Route-check guard counts, automatic Timeline recovery, single-endpoint 504, and caught-up Review notice. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
@RunWith(RobolectricTestRunner::class)
class TimelineAutoRecoveryRouteTest {
    @get:Rule val temp = TemporaryFolder()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val singleCamera = """{"cameras":{"driveway":{"friendly_name":"Driveway"}},"go2rtc":{"streams":{}}}"""
    private val day = LocalDate.of(2024, 3, 8)
    private val now = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()

    @After
    fun tearDown() = scope.cancel()

    private fun coverageJson(): String {
        val from = now - 7000
        val to = now - 5000
        return """{"spans":[{"start_time":$from,"end_time":$to,"streams":["main"]}],"codecs_compatible":true,""" +
            """"timelines":{"auto":[{"start_time":$from,"end_time":$to,"duration":2000000}],"main":[],"sub":[]}}"""
    }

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

    private fun appWithRemote(
        fileName: String,
        players: MutableList<ExoPlayer>,
    ): Triple<AppViewModel, RemoteAccess, FakeRoute> {
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, fileName), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(Reach.DIRECT)
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent {
            CompositionLocalProvider(
                LocalPlayerFactory provides { it.build().also(players::add) },
                LocalClock provides { now * 1000 },
            ) {
                FrigateTheme { Phone(false) { App(vm) } }
            }
        }
        return Triple(vm, remote, route)
    }

    private fun timelineRoute(
        request: mockwebserver3.RecordedRequest,
        down: AtomicBoolean,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
        vodAttempts: AtomicInteger,
    ): MockResponse? = when {
        request.url.encodedPath == "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
        request.url.encodedPath == "/api/driveway/recordings/summary" -> json("""[{"day":"$day"}]""")
        request.url.encodedPath.startsWith("/api/driveway/recordings") -> json(coverageJson())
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

    @Test
    fun timelineRecoversAutomaticallyWithoutTapWhenServerReturns() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vodAttempts = AtomicInteger()
        val players = mutableListOf<ExoPlayer>()
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            content = { model ->
                CompositionLocalProvider(
                    LocalPlayerFactory provides { it.build().also(players::add) },
                    LocalClock provides { now * 1000 },
                ) {
                    Phone(false) { App(model) }
                }
            },
        ) { request -> timelineRoute(request, down, socket, wsAttempts, vodAttempts) }
        compose.awaitMain { vm.feed.connected }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", now - 6000)) }
        compose.awaitMain { players.size == 1 && players.single().playbackState == Player.STATE_BUFFERING }

        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Can't reach Frigate")
        compose.awaitMain { players.single().playbackState == Player.STATE_IDLE }

        // Server returns with no Retry tap: feed reconnect clears the notice and restarts VOD automatically.
        val vodBefore = vodAttempts.get()
        down.set(false)
        repeat(6) {
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
        }
        compose.awaitMain(what = "Timeline auto-recovers and restarts VOD") {
            vm.feed.connected && vm.cameraStatus.cachedAt == null && vodAttempts.get() > vodBefore
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
        assertEquals(Player.STATE_BUFFERING, players.single().playbackState)
    }

    @Test
    fun motion504WithHealthyVodDoesNotStopTimelinePlayer() {
        val players = mutableListOf<ExoPlayer>()
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            content = { model ->
                CompositionLocalProvider(
                    LocalPlayerFactory provides { it.build().also(players::add) },
                    LocalClock provides { now * 1000 },
                ) {
                    Phone(false) { App(model) }
                }
            },
        ) { request ->
            when {
                request.url.encodedPath == "/api/fork/app/config" -> json(singleCamera)
                request.url.encodedPath == "/api/driveway/recordings/summary" -> json("""[{"day":"$day"}]""")
                request.url.encodedPath.startsWith("/api/driveway/recordings") -> json(coverageJson())
                request.url.encodedPath == "/api/review" -> json("[]")
                request.url.encodedPath == "/api/review/activity/motion" -> json("{}", 504)
                request.url.encodedPath.startsWith("/vod/") ->
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", now - 6000)) }
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.runOnIdle {
            assertEquals("Single motion 504 must not stop VOD player", Player.STATE_BUFFERING, players.single().playbackState)
            assertNull(players.single().playerError)
        }
    }

    @Test
    fun routeChecksStayOnePerOutageAcrossScreensAndZeroOnAutomaticTimelineRecovery() {
        val wsDown = AtomicBoolean(false)
        val apiDown = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vodAttempts = AtomicInteger()
        val players = mutableListOf<ExoPlayer>()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when {
                request.url.encodedPath == "/api/fork/app/config" -> if (apiDown.get()) json("{}", 503) else json(singleCamera)
                request.url.encodedPath == "/api/driveway/recordings/summary" -> json("""[{"day":"$day"}]""")
                request.url.encodedPath.startsWith("/api/driveway/recordings") -> json(coverageJson())
                request.url.encodedPath == "/api/review" -> json("[]")
                request.url.encodedPath == "/api/review/activity/motion" -> json("[]")
                request.url.encodedPath == "/api/version" -> json("0.18.3")
                request.url.encodedPath.startsWith("/vod/") -> {
                    vodAttempts.incrementAndGet()
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                }
                request.url.encodedPath == "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (wsDown.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("timeline-route-guard.preferences_pb", players)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home && vm.feed.connected }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        val checksBeforeOutage = route.checkedWithTunnel.size

        // Outage starts on Review: exactly one route check runs across Review, Cameras, and Timeline.
        wsDown.set(true)
        apiDown.set(true)
        route.reach = Reach.NOT_DIRECT
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        assertEquals(checksBeforeOutage + 1, route.checkedWithTunnel.size)

        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        compose.waitForIdle()
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", now - 6000)) }
        compose.awaitText("Can't reach Frigate")
        compose.awaitMain { players.size == 1 && players.single().playbackState == Player.STATE_IDLE }
        assertEquals("No extra route check when moving Review -> Cameras -> Timeline", checksBeforeOutage + 1, route.checkedWithTunnel.size)

        // Feed reconnect while route is still down runs at most one guarded recovery check and does not reset guards on another flap.
        wsDown.set(false)
        repeat(6) {
            if (vm.feed.connected) return@repeat
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
        }
        compose.awaitMain(what = "feed reconnect and guarded recovery check") {
            vm.feed.connected && route.checkedWithTunnel.size >= checksBeforeOutage + 2
        }
        val checksAfterGuardedRecovery = route.checkedWithTunnel.size
        assertEquals("At most one guarded recovery check", checksBeforeOutage + 2, checksAfterGuardedRecovery)
        assertNull("Recovery guard must stay armed and not be reset by Timeline", remote.outage.reportReachable())

        // A second feed flap on Timeline triggers zero additional route checks.
        socket.get()?.close(1001, "flap")
        compose.awaitMain { !vm.feed.connected }
        compose.mainClock.advanceTimeBy(2_500)
        compose.awaitMain { vm.feed.connected }
        assertEquals(
            "Zero route checks on automatic Timeline reconnect after guard armed",
            checksAfterGuardedRecovery,
            route.checkedWithTunnel.size,
        )

        // Once shared state clears to Home, Timeline automatically restarts playback with zero extra route checks.
        val vodBefore = vodAttempts.get()
        apiDown.set(false)
        route.reach = Reach.DIRECT
        compose.runOnIdle { remote.check() }
        compose.awaitMain { remote.status == TunnelStatus.Home }
        val checksAfterHome = route.checkedWithTunnel.size
        compose.awaitMain(what = "Timeline auto-restarts when shared state clears") { vodAttempts.get() > vodBefore }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        assertEquals("Zero extra route checks when Timeline auto-recovers", checksAfterHome, route.checkedWithTunnel.size)
    }

    @Test
    fun caughtUpReviewShowsCantReachOnlyOnceDuringOutage() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val reviewed = """[{"id":"r1","camera":"driveway","start_time":${now - 30},"end_time":${now - 10},
            "has_been_reviewed":true,"severity":"alert","thumb_path":"/media/frigate/clips/review/r1.webp",
            "data":{"objects":["person"],"zones":[],"audio":[]}}]"""
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> if (down.get()) json("{}", 503) else json(reviewed)
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitMain { vm.feed.connected }
        compose.awaitText("Last 24 hours · All caught up")

        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate", substring = true).assertCountEquals(1)
        compose.onNodeWithText("Last 24 hours").assertIsDisplayed()
        compose.onNodeWithText("All caught up", substring = true).assertDoesNotExist()
    }
}
