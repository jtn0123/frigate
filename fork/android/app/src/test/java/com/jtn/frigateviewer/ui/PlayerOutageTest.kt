package com.jtn.frigateviewer.ui

import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Virtual-clock outage notice, buffering stop, recovery, blip silence, and route-check guard
 * tests for non-Timeline recording players (Event, SavedClip, Moment).
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
@RunWith(RobolectricTestRunner::class)
class PlayerOutageTest {
    @get:Rule val temp = TemporaryFolder()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val singleCamera = """{"cameras":{"driveway":{"friendly_name":"Driveway"}},"go2rtc":{"streams":{}}}"""
    private val day = LocalDate.of(2024, 3, 8)
    private val fixedNow = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()

    @After
    fun tearDown() = scope.cancel()

    private fun reviewJson(id: String = "e1", start: Long = fixedNow - 300) =
        """[{"id":"$id","camera":"driveway","start_time":$start,"end_time":${start + 146},
            "has_been_reviewed":false,"severity":"alert","thumb_path":"/media/frigate/clips/review/$id.webp",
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

    private fun findPlayerView(root: View): PlayerView? = when (root) {
        is PlayerView -> root
        is ViewGroup -> (0 until root.childCount).firstNotNullOfOrNull { findPlayerView(root.getChildAt(it)) }
        else -> null
    }

    private fun showHarnessApp(
        harness: PlayerTestHarness,
        onRootView: (View) -> Unit = {},
        routes: (mockwebserver3.RecordedRequest) -> MockResponse?,
    ): AppViewModel = compose.showApp(
        server.server,
        temp.root,
        scope,
        content = { model ->
            onRootView(LocalView.current)
            CompositionLocalProvider(
                LocalPlayerFactory provides { harness.wrap(it.build()) },
                LocalClock provides { fixedNow * 1000 },
            ) {
                Phone(false) { App(model) }
            }
        },
        routes = routes,
    )

    private fun eventRoute(
        request: mockwebserver3.RecordedRequest,
        down: AtomicBoolean,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
        vodAttempts: AtomicInteger,
    ): MockResponse? = when {
        request.url.encodedPath == "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
        request.url.encodedPath == "/api/review" -> if (down.get()) json("{}", 503) else json(reviewJson())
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

    private fun playThenBuffer(harness: PlayerTestHarness, positionMs: Long) {
        compose.runOnIdle {
            harness.state = Player.STATE_READY
            harness.positionMs = positionMs
            harness.notifyState(Player.STATE_READY)
        }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        compose.runOnIdle {
            harness.state = null
            harness.positionMs = null
            harness.notifyState(Player.STATE_BUFFERING)
        }
        compose.awaitMain { harness.real.playbackState == Player.STATE_BUFFERING }
    }

    private fun advanceReconnect(vm: AppViewModel) {
        repeat(6) {
            if (vm.feed.connected && vm.cameraStatus.cachedAt == null) return
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
        }
    }

    @Test
    fun eventPlayerShowsCantReachPromptlyOnSharedOutageStopsBufferingAndRecoversAutomatically() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vodAttempts = AtomicInteger()
        var rootView: View? = null
        val harness = PlayerTestHarness()
        val vm = showHarnessApp(harness, onRootView = { rootView = it }) { request ->
            eventRoute(request, down, socket, wsAttempts, vodAttempts)
        }
        compose.awaitMain { vm.feed.connected && vm.reviews is Remote.Ready }
        compose.runOnIdle { vm.openEvent(vm.reviewById("e1")!!) }
        compose.awaitMain { harness.ready }
        playThenBuffer(harness, 40_000L)

        // Server goes down: shared outage confirmation stops the spinner promptly without waiting 80 s for ExoPlayer.
        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("Could not connect to the server.", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            assertNull("Stopped cleanly before ExoPlayer gave up", harness.real.playerError)
            assertEquals("Buffering stopped while notice shows", Player.STATE_IDLE, harness.real.playbackState)
            val buffering = rootView?.rootView?.findViewById<View>(androidx.media3.ui.R.id.exo_buffering)
            assertTrue("No buffering spinner under the notice", buffering == null || buffering.visibility != View.VISIBLE)
            assertNotNull(findPlayerView(checkNotNull(rootView)))
        }

        // Server returns: automatic recovery clears the notice and resumes from 40 s without tapping Retry.
        val vodBefore = vodAttempts.get()
        down.set(false)
        advanceReconnect(vm)
        compose.awaitMain(what = "Event player auto-recovers and resumes at saved position") {
            vm.feed.connected && vm.cameraStatus.cachedAt == null && vodAttempts.get() > vodBefore
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
        assertEquals(40_000L, compose.runOnIdle { harness.real.currentPosition })
    }

    @Test
    fun eventPlayerShowsInlineNoticeWhileBufferedThenMovesToOverlayAndResumesOnRetry() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vodAttempts = AtomicInteger()
        val harness = PlayerTestHarness()
        val vm = showHarnessApp(harness) { request ->
            eventRoute(request, down, socket, wsAttempts, vodAttempts)
        }
        compose.awaitMain { vm.feed.connected && vm.reviews is Remote.Ready }
        compose.runOnIdle { vm.openEvent(vm.reviewById("e1")!!) }
        compose.awaitMain { harness.ready }

        // Buffered video is playing at 73 s (STATE_READY) when the outage confirms.
        compose.runOnIdle {
            harness.state = Player.STATE_READY
            harness.positionMs = 73_000L
            harness.notifyState(Player.STATE_READY)
        }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()

        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        // When the buffer runs out and ExoPlayer starts buffering, stop the spinner and keep one notice.
        compose.runOnIdle {
            harness.state = null
            harness.positionMs = null
            harness.notifyState(Player.STATE_BUFFERING)
        }
        compose.awaitMain { harness.real.playbackState == Player.STATE_IDLE }
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        // Server returns: tapping Retry clears the notice and resumes from 73 s.
        val vodBefore = vodAttempts.get()
        down.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain(what = "Retry clears outage and restarts playback") {
            vodAttempts.get() > vodBefore && vm.cameraStatus.cachedAt == null
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        assertEquals(73_000L, compose.runOnIdle { harness.real.currentPosition })
    }

    @Test
    fun eventPlayerDoesNotShowNoticeOnBriefBlipOrSingleSlowSegment() {
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val players = mutableListOf<ExoPlayer>()
        val vm = compose.showApp(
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
        ) { request ->
            when {
                request.url.encodedPath == "/api/fork/app/config" -> json(singleCamera)
                request.url.encodedPath == "/api/review" -> json(reviewJson())
                request.url.encodedPath.startsWith("/vod/") ->
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                request.url.encodedPath == "/ws" -> {
                    wsAttempts.incrementAndGet()
                    MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> null
            }
        }
        compose.awaitMain { vm.feed.connected && vm.reviews is Remote.Ready }
        compose.runOnIdle { vm.openEvent(vm.reviewById("e1")!!) }
        compose.awaitMain { players.size == 1 && players.single().playbackState == Player.STATE_BUFFERING }

        // A single slow segment while the server is reachable must not trigger any notice.
        compose.mainClock.advanceTimeBy(4_000)
        compose.waitForIdle()
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        assertEquals(Player.STATE_BUFFERING, compose.runOnIdle { players.single().playbackState })

        // A brief 3 to 4 s disconnect that recovers on the first reconnect must also show nothing.
        val beforeDrop = wsAttempts.get()
        socket.get()?.close(1001, "brief blip")
        compose.awaitMain { !vm.feed.connected }
        compose.mainClock.advanceTimeBy(3_500)
        compose.awaitMain { wsAttempts.get() >= beforeDrop + 1 && vm.feed.connected }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        assertEquals(Player.STATE_BUFFERING, compose.runOnIdle { players.single().playbackState })
    }

    @Test
    fun eventPlayerKeepsRouteChecksOnePerOutage() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val players = mutableListOf<ExoPlayer>()
        useDefaultNetwork(networkCapabilities(metered = false))
        val route = FakeRoute(Reach.DIRECT, otherVpn = false)
        val store = testSettingsStore(File(temp.newFolder(), "event-route-guard.preferences_pb"), scope)
        val url = server.server.url("/").toString()
        runBlocking {
            store.save(ServerSettings(baseUrl = url, noLoginConfirmed = setOf(FrigateApi.normalizeBaseUrl(url))))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer").also { it.start() }
        remote.foreground()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when {
                request.url.encodedPath == "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                request.url.encodedPath == "/api/review" -> if (down.get()) json("{}", 503) else json(reviewJson())
                request.url.encodedPath == "/api/version" -> json("0.18.3")
                request.url.encodedPath.startsWith("/vod/") ->
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                request.url.encodedPath == "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> json("{}")
            }
        }
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent {
            CompositionLocalProvider(
                LocalPlayerFactory provides { it.build().also(players::add) },
                LocalClock provides { fixedNow * 1000 },
            ) {
                FrigateTheme { Phone(false) { App(vm) } }
            }
        }
        compose.awaitMain { vm.feed.connected && vm.reviews is Remote.Ready && remote.status == TunnelStatus.Home }
        compose.runOnIdle { vm.openEvent(vm.reviewById("e1")!!) }
        compose.awaitMain { players.size == 1 && players.single().playbackState == Player.STATE_BUFFERING }

        val checksBeforeOutage = route.checkedWithTunnel.size
        down.set(true)
        route.reach = Reach.NOT_DIRECT
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        compose.awaitText("Can't reach Frigate")
        compose.awaitMain { players.single().playbackState == Player.STATE_IDLE }
        assertEquals("Exactly one automatic route check per outage on EventScreen", checksBeforeOutage + 1, route.checkedWithTunnel.size)

        // Advance past recovery: at most one guarded recovery check runs and no repeat route checks follow.
        down.set(false)
        route.reach = Reach.DIRECT
        advanceReconnect(vm)
        compose.awaitMain(what = "EventScreen recovers and clears shared outage") {
            vm.feed.connected &&
                remote.status == TunnelStatus.Home &&
                !vm.hasUnreachableGridLoad &&
                players.single().playbackState == Player.STATE_BUFFERING
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        val checksAtRecovery = route.checkedWithTunnel.size
        assertTrue("At most one guarded recovery check", checksAtRecovery <= checksBeforeOutage + 2)
        compose.mainClock.advanceTimeBy(10_000)
        compose.waitForIdle()
        assertEquals("No extra route checks after EventScreen recovery", checksAtRecovery, route.checkedWithTunnel.size)
    }

    @Test
    fun savedClipPlayerShowsCantReachPromptlyOnSharedOutageAndResumesAtSavedPosition() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val mp4Attempts = AtomicInteger()
        val harness = PlayerTestHarness()
        val clipJson =
            """{"id":"clip1","camera":"driveway","name":"Porch clip","date":${fixedNow - 600}.0,
                "video_path":"/media/frigate/exports/clip1.mp4","in_progress":false}"""
        val vm = showHarnessApp(harness) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> json("[]")
                "/api/exports/clip1" -> json(clipJson)
                "/exports/clip1.mp4" -> {
                    mp4Attempts.incrementAndGet()
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                }
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> null
            }
        }
        compose.awaitMain { vm.feed.connected }
        compose.runOnIdle { vm.nav.push(Overlay.SavedClips("clip1")) }
        compose.awaitMain { harness.ready }
        playThenBuffer(harness, 28_000L)

        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.awaitMain { harness.real.playbackState == Player.STATE_IDLE }

        val mp4Before = mp4Attempts.get()
        down.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain(what = "SavedClip Retry restarts playback from 28 s") {
            mp4Attempts.get() > mp4Before && vm.cameraStatus.cachedAt == null
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        assertEquals(28_000L, compose.runOnIdle { harness.real.currentPosition })
    }

    @Test
    fun momentVideoShowsCantReachPromptlyOnSharedOutageAndRecovers() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vodAttempts = AtomicInteger()
        val momentAt = fixedNow - 600
        val players = mutableListOf<ExoPlayer>()
        val vm = compose.showApp(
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
        ) { request ->
            when {
                request.url.encodedPath == "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                request.url.encodedPath == "/api/review" -> json("[]")
                request.url.encodedPath == "/api/driveway/recordings/coverage" ->
                    json("""{"timelines":{"auto":[{"start_time":$momentAt,"end_time":${momentAt + 60},"duration":62500}]}}""")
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
        compose.runOnIdle { vm.nav.push(Overlay.Moment(momentAt, camera = "driveway")) }
        compose.awaitMain { players.size == 1 && players.single().playbackState == Player.STATE_BUFFERING }

        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.awaitMain { players.single().playbackState == Player.STATE_IDLE }

        val vodBefore = vodAttempts.get()
        down.set(false)
        repeat(6) {
            if (vm.feed.connected && vm.cameraStatus.cachedAt == null) return@repeat
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
        }
        compose.awaitMain(what = "Moment player auto-recovers at initial offset") {
            vm.feed.connected && vm.cameraStatus.cachedAt == null && vodAttempts.get() > vodBefore
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        assertEquals(2_500L, compose.runOnIdle { players.single().currentPosition })
    }

    @Test
    fun nonTimelinePlayerNetworkErrorUsesCantReachFrigate() {
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) =
                MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
        }
        val url = server.server.url("/vod/event/index.m3u8").toString()
        val session = Session(ServerSettings(baseUrl = server.server.url("/").toString()), onTokenRenewed = {})
        val harness = PlayerTestHarness()
        var playback: VodPlayback? = null
        compose.setContent {
            CompositionLocalProvider(LocalPlayerFactory provides { harness.wrap(it.build()) }) {
                val active = rememberVodPlayback(session, url)
                playback = active
                VodVideo(active)
            }
        }
        compose.waitForIdle()
        compose.runOnIdle {
            harness.notifyError(PlaybackException("timeout", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        }
        compose.onNodeWithText("Can't reach Frigate").assertIsDisplayed()
        compose.onNodeWithText("Could not connect to the server.").assertDoesNotExist()
        assertEquals("Can't reach Frigate", compose.runOnIdle { playback?.error?.english() })
    }
}

internal class PlayerTestHarness {
    lateinit var real: ExoPlayer
        private set
    val ready: Boolean get() = ::real.isInitialized
    private val listeners = mutableListOf<Player.Listener>()
    var state: Int? = null
    var positionMs: Long? = null

    fun wrap(player: ExoPlayer): ExoPlayer {
        real = player
        return Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> args?.firstOrNull() === proxy
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "PlayerTestHarness($real)"
                "addListener" -> {
                    (args?.firstOrNull() as? Player.Listener)?.let(listeners::add)
                    invokeReal(method, args)
                }
                "getPlaybackState" -> state ?: invokeReal(method, args)
                "getCurrentPosition" -> positionMs ?: invokeReal(method, args)
                else -> invokeReal(method, args)
            }
        } as ExoPlayer
    }

    fun notifyState(playbackState: Int) {
        listeners.toList().forEach { it.onPlaybackStateChanged(playbackState) }
    }

    fun notifyError(error: PlaybackException) {
        listeners.toList().forEach { it.onPlayerError(error) }
    }

    private fun invokeReal(method: java.lang.reflect.Method, args: Array<out Any?>?): Any? = try {
        if (args == null) method.invoke(real) else method.invoke(real, *args)
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }
}
