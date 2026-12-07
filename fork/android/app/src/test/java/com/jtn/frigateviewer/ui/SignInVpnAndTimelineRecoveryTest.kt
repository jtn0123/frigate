package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerConfig
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SignIn
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.tunnel.DirectRoute
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.ObservedOutage
import com.jtn.frigateviewer.tunnel.Probe
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.tunnelFile
import java.io.File
import java.net.SocketTimeoutException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * AN68 regressions:
 * 1. Sign-in VPN advice and virtual-clock timing with "Use another VPN app" on vs off.
 * 2. Settings Retry button shown only for an outage with a network present.
 * 3. Timeline outage recovery resuming at the last played position instead of skipping ahead.
 * 4. Review catch-up recovering immediately after a failed fallback poll instead of waiting 30 s.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class SignInVpnAndTimelineRecoveryTest {
    @get:Rule(order = 0)
    val temp = TemporaryFolder()

    @get:Rule(order = 1)
    val server = MockWebServerRule()

    @get:Rule(order = 2)
    val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val singleCamera = """{"cameras":{"street":{"friendly_name":"Street"}},"go2rtc":{"streams":{}}}"""
    private val day = LocalDate.of(2024, 3, 8)
    private val fixedNow = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun signInWithExternalVpnOnAndStaleHomeShowsCheckVpnAdviceNotDirectStatus() {
        verifySignInStaleStatusAdvice(otherVpn = false, staleLine = "The server answers directly, so the tunnel is off.")
    }

    @Test
    fun signInWithExternalVpnOnAndStaleOtherVpnShowsCheckVpnAdviceNotOtherVpnStatus() {
        verifySignInStaleStatusAdvice(otherVpn = true, staleLine = "The server answers through another VPN, so the tunnel is off.")
    }

    private fun verifySignInStaleStatusAdvice(otherVpn: Boolean, staleLine: String) {
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) =
                MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "signin-stale-$otherVpn.preferences_pb"), scope)
        val url = server.server.url("/").toString()
        runBlocking {
            store.save(
                ServerSettings(
                    baseUrl = url,
                    signedOut = true,
                    noLoginConfirmed = setOf(FrigateApi.normalizeBaseUrl(url)),
                ),
            )
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(Reach.DIRECT, otherVpn = otherVpn)
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        val expectedRouteStatus = if (otherVpn) TunnelStatus.OtherVpn else TunnelStatus.Home
        compose.awaitMain { vm.loaded && remote.status == expectedRouteStatus }

        // Server is unreachable while remote.status still holds the older Home/OtherVpn result.
        compose.onNodeWithText("Connect").performScrollTo().performClick()
        compose.awaitMain { vm.loginError != null && !vm.loggingIn }
        compose.awaitText("Check your VPN connection.")
        compose.onNodeWithText("Open WiFiman").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(staleLine).assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun signInWithExternalVpnOffShowsCheckVpnAdviceAndHidesItInAirplaneMode() {
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) =
                MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "signin-vpnoff.preferences_pb"), scope)
        val url = server.server.url("/").toString()
        runBlocking {
            store.save(
                ServerSettings(
                    baseUrl = url,
                    signedOut = true,
                    noLoginConfirmed = setOf(FrigateApi.normalizeBaseUrl(url)),
                ),
            )
            store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = false))
            store.tunnelPreferences.setExternalVpn(false)
        }
        val route = FakeRoute(Reach.NOT_DIRECT)
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitMain { vm.loaded && remote.status == TunnelStatus.Off }

        compose.onNodeWithText("Connect").performScrollTo().performClick()
        compose.awaitMain { vm.loginError != null && !vm.loggingIn }
        compose.awaitText("Check your VPN connection.")
        compose.onNodeWithText("Open WiFiman").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Off. The app only connects directly.").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()

        // In airplane mode (no network), hide VPN advice and WiFiman.
        route.reach = Reach.NO_NETWORK
        compose.runOnIdle { remote.check() }
        compose.awaitMain { !remote.hasNetwork }
        compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun signInTimingOnVirtualClockMatchesBetweenExternalVpnOnAndOff() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val url = "https://10.0.2.2:8971/"
        val saved = ServerSettings(baseUrl = url, signedOut = true, selfSignedCert = true, certificatePin = "AA:BB")

        suspend fun measureFailedSignInMs(externalVpn: Boolean, probeDelayMs: Long, signInDelayMs: Long): Long {
            val store = testSettingsStore(File(temp.newFolder(), "settings.preferences_pb"), backgroundScope, io = dispatcher)
            store.save(saved)
            store.tunnelPreferences.setExternalVpn(externalVpn)
            val inner = FakeRoute(Reach.NOT_DIRECT)
            val delayedRoute = object : DirectRoute by inner {
                override suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String?): Probe {
                    if (probeDelayMs > 0) delay(probeDelayMs)
                    return inner.check(baseUrl, ownTunnelUp, fingerprint)
                }
            }
            val remote =
                RemoteAccess(backgroundScope, store, FakeBackend(), delayedRoute, "test.viewer", clock = { testScheduler.currentTime })
            remote.foreground()
            remote.check(reusePending = true).join()
            assertEquals(if (externalVpn) TunnelStatus.ExternalUnavailable else TunnelStatus.NotSetUp, remote.status)
            // Exercise ViewerLogin with a SignIn that stalls for signInDelayMs on virtual time before timing out.
            val timingSignIn = SignIn(
                certificateOf = {
                    delay(signInDelayMs)
                    throw SocketTimeoutException("timeout")
                },
            )
            // Use empty saved pin so signIn invokes certificateOf on virtual time without touching sockets.
            val unpinned = saved.copy(certificatePin = "")
            val login = ViewerLogin(
                scope = this@runTest,
                signIn = timingSignIn,
                settings = { unpinned },
                route = { remote.routeDecision.value },
                remoteAccess = remote,
                connected = { _, _ -> },
            )
            val start = testScheduler.currentTime
            login.login(url, "admin", "secret", selfSignedCert = true)
            advanceUntilIdle()
            assertEquals("The server did not answer in time", login.loginError?.english())
            assertEquals(
                "External VPN mode runs the route recheck in parallel with sign-in",
                if (externalVpn) 2 else 0,
                inner.checkedWithTunnel.size,
            )
            return testScheduler.currentTime - start
        }

        val toggleOffMs = measureFailedSignInMs(externalVpn = false, probeDelayMs = 2_500L, signInDelayMs = 30_000L)
        val toggleOnParallelProbeMs = measureFailedSignInMs(externalVpn = true, probeDelayMs = 2_500L, signInDelayMs = 30_000L)
        val toggleOnSlowProbeMs = measureFailedSignInMs(externalVpn = true, probeDelayMs = 25_000L, signInDelayMs = 30_000L)

        assertEquals("Toggle OFF waits only for sign-in timeout", 30_000L, toggleOffMs)
        assertEquals(
            "Toggle ON runs route recheck alongside sign-in instead of sequentially",
            toggleOffMs,
            toggleOnParallelProbeMs,
        )
        assertEquals(
            "Even a long external route probe does not add sequentially onto sign-in timeout",
            toggleOffMs,
            toggleOnSlowProbeMs,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun slowLinkSignInWithExternalVpnOnSucceedsAndClearsExternalUnavailable() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val url = server.server.url("/").toString()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(singleCamera)
                else -> json("{}")
            }
        }
        val saved = ServerSettings(
            baseUrl = url,
            signedOut = true,
            noLoginConfirmed = setOf(FrigateApi.normalizeBaseUrl(url)),
        )
        val store = testSettingsStore(File(temp.newFolder(), "slow-link.preferences_pb"), backgroundScope, io = dispatcher)
        store.save(saved)
        store.tunnelPreferences.setExternalVpn(true)
        val inner = FakeRoute(Reach.NOT_DIRECT)
        val delayedRoute = object : DirectRoute by inner {
            override suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String?): Probe {
                delay(2_500L)
                return inner.check(baseUrl, ownTunnelUp, fingerprint)
            }
        }
        val remote = RemoteAccess(backgroundScope, store, FakeBackend(), delayedRoute, "test.viewer", clock = { testScheduler.currentTime })
        remote.foreground()
        remote.check(reusePending = true).join()
        assertEquals(TunnelStatus.ExternalUnavailable, remote.status)

        var signedInConfig: ServerConfig? = null
        val login = ViewerLogin(
            scope = this@runTest,
            signIn = SignIn(),
            settings = { saved },
            route = { remote.routeDecision.value },
            remoteAccess = remote,
            connected = { result, _ -> signedInConfig = result.config },
        )
        login.login(url, "", "", selfSignedCert = false)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while ((login.loggingIn || remote.status != TunnelStatus.Home) && System.nanoTime() < deadline) {
            testScheduler.advanceTimeBy(1_000L)
            testScheduler.runCurrent()
            yield()
            Thread.sleep(10)
        }
        advanceUntilIdle()

        assertNotNull("Slow link sign-in still succeeds even when the 2.5 s route probe timed out", signedInConfig)
        assertEquals("Parallel route recheck ran and timed out while sign-in succeeded", 2, inner.checkedWithTunnel.size)
        assertEquals("Successful sign-in clears stale ExternalUnavailable", TunnelStatus.Home, remote.status)
    }

    @Test
    fun settingsExternalVpnShowsRetryOnlyForOutageWithNetwork() {
        val route = FakeRoute(Reach.DIRECT, otherVpn = false)
        val store = testSettingsStore(File(temp.root, "settings-retry.preferences_pb"), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = "https://frigate.example/"))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer").also { it.start() }
        remote.foreground()
        compose.setContent { FrigateTheme { Column { RemoteAccessSettings(remote, onShowLog = {}) } } }

        // Healthy Home: no Retry.
        compose.awaitMain { remote.status == TunnelStatus.Home }
        compose.onNodeWithText("Retry").assertDoesNotExist()
        assertFalse(remote.canRetryExternalVpn)

        // Healthy OtherVpn: no Retry.
        route.otherVpn = true
        compose.runOnIdle { remote.check() }
        compose.awaitMain { remote.status == TunnelStatus.OtherVpn }
        compose.onNodeWithText("Retry").assertDoesNotExist()
        assertFalse(remote.canRetryExternalVpn)

        // Airplane mode (NoNetwork): no Retry.
        route.reach = Reach.NO_NETWORK
        route.otherVpn = false
        compose.runOnIdle { remote.check() }
        compose.awaitMain { remote.status == TunnelStatus.NoNetwork && !remote.hasNetwork }
        compose.onNodeWithText("Retry").assertDoesNotExist()
        assertFalse(remote.canRetryExternalVpn)

        // Outage with network (ExternalUnavailable): Retry is shown.
        route.reach = Reach.NOT_DIRECT
        compose.runOnIdle { remote.check() }
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable && remote.hasNetwork }
        compose.onNodeWithText("Retry").assertIsDisplayed()
        assertTrue(remote.canRetryExternalVpn)

        // Observed transport outage while status is Home and network is present: Retry is shown.
        route.reach = Reach.DIRECT
        compose.runOnIdle { remote.check() }
        compose.awaitMain { remote.status == TunnelStatus.Home && remote.hasNetwork }
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNREACHABLE, remote.networkGeneration) }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        compose.onNodeWithText("Retry").assertIsDisplayed()

        // Observed HTTP outage while status is Home and network is present: Retry is shown.
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNCONFIRMED, remote.networkGeneration) }
        compose.awaitText("Can't reach Frigate")
        compose.onNodeWithText("Retry").assertIsDisplayed()
    }

    @Test
    fun timelineOutageRecoveryResumesAtLastPlayedPositionInsteadOfSkipping() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val player = compose.runOnIdle { ExoPlayer.Builder(context).build() }
        try {
            val playback = VodPlayback(player, timelineErrors = true)
            compose.runOnIdle {
                // Playback was playing at 6:18:25 (85_000 ms into the window).
                playback.recordPlayedPosition(85_000L)
                // Simulate player position drifting forward (+19 s) before pausing for an outage.
                player.seekTo(104_000L)
                playback.pauseForOutage()
            }
            assertEquals(85_000L, playback.resumePositionMs)
            assertTrue(playback.outagePaused)

            // Automatic recovery seeks back to the last played position (85_000 ms), not 104_000 ms.
            compose.runOnIdle { playback.resumeFromOutage() }
            assertFalse(playback.outagePaused)
            assertEquals(85_000L, compose.runOnIdle { player.currentPosition })

            // If recovery fails again before STATE_READY (e.g. a playback error), Retry still resumes at 85_000 ms.
            compose.runOnIdle {
                player.seekTo(120_000L)
                playback.captureRecoveryPosition()
                playback.playerError = PlaybackException("timeout", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
                playback.error = uiText(com.jtn.frigateviewer.R.string.status_cant_reach)
                playback.retry()
            }
            assertEquals(85_000L, compose.runOnIdle { player.currentPosition })
        } finally {
            compose.runOnIdle { player.release() }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun reviewCatchUpRecoversImmediatelyAfterFailureWhileHealthyReconnectStillThrottles() = runTest {
        val failNext = AtomicBoolean(false)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) =
                if (failNext.get()) json("{}", 503) else json("[]")
        }
        val api = FrigateApi(buildHttpClient(null, pin = null), server.server.url("/").toString())
        val store = ReviewStore(
            backgroundScope,
            clock = { 1_000_000_000L + testScheduler.currentTime },
            elapsed = { testScheduler.currentTime },
        ) {}

        // Initial load succeeds -> a healthy catch-up still throttles by MIN_GAP_MS (30 s).
        store.refresh(api)!!.join()
        val beforeHealthyCatchUp = testScheduler.currentTime
        store.refreshRecent(api)!!.join()
        assertEquals(MIN_GAP_MS, testScheduler.currentTime - beforeHealthyCatchUp)

        // A failed catch-up leaves failedResult set; recovery catch-up must run immediately (0 ms wait), not after 30 s.
        delay(MIN_GAP_MS)
        failNext.set(true)
        store.refreshRecent(api)!!.join()
        assertNotNull(store.fetches.status.failedResult)

        failNext.set(false)
        val beforeRecovery = testScheduler.currentTime
        store.refreshRecent(api)!!.join()
        assertEquals("Recovery after a failed review fetch must not wait MIN_GAP_MS", 0L, testScheduler.currentTime - beforeRecovery)
        assertEquals(null, store.fetches.status.failedResult)
    }

    @Test
    fun timelineRecoversImmediatelyWhenFallbackReviewPollFailedDuringOutage() {
        val down = AtomicBoolean(false)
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
        ) { request -> timelineRecoveryResponse(request, down, socket, wsAttempts) }
        compose.awaitMain { vm.feed.connected && vm.reviews is Remote.Ready }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("street", fixedNow - 6000)) }
        compose.awaitMain { players.size == 1 && players.single().playbackState == Player.STATE_BUFFERING }

        // Outage starts on Timeline; fallback review poll also fails right before recovery.
        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Can't reach Frigate")
        compose.awaitMain { players.single().playbackState == Player.STATE_IDLE }
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.hasUnreachableReviewLoad }

        // Server recovers: cameras recovery triggers immediate review catch-up without waiting MIN_GAP_MS (30 s).
        down.set(false)
        compose.runOnIdle { vm.refreshCamerasSilently() }
        compose.awaitMain(what = "Timeline clears notice and resumes playback immediately after review recovery") {
            !vm.hasUnreachableCameraLoad && !vm.hasUnreachableReviewLoad && players.single().playbackState == Player.STATE_BUFFERING
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
    }

    private fun timelineRecoveryResponse(
        request: mockwebserver3.RecordedRequest,
        down: AtomicBoolean,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
    ): MockResponse? {
        val path = request.url.encodedPath
        return when {
            path == "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
            path == "/api/street/recordings/summary" -> json("""[{"day":"$day"}]""")
            path.startsWith("/api/street/recordings") -> json(coverageJson())
            path == "/api/review" -> if (down.get()) json("{}", 503) else json("[]")
            path == "/api/review/activity/motion" -> json("[]")
            path.startsWith("/vod/") -> MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
            path == "/ws" -> {
                wsAttempts.incrementAndGet()
                if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
            }
            else -> null
        }
    }

    private fun coverageJson(): String {
        val from = fixedNow - 7000
        val to = fixedNow - 5000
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
}
