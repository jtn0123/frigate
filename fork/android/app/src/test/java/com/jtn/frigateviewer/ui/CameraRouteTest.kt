package com.jtn.frigateviewer.ui

import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.awaitIo
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.tunnel.DirectRoute
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.OriginAnswer
import com.jtn.frigateviewer.tunnel.Probe
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelLog
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.tunnelFile
import com.jtn.frigateviewer.widget.widgetKey
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.setMain
import mockwebserver3.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRouteTest : ViewerSessionFixture() {
    private fun tunnel(backend: FakeBackend, route: DirectRoute, handshakeMs: Long = 15_000): RemoteAccess {
        runBlocking {
            store.save(ServerSettings(baseUrl = url(), username = "admin", token = "saved"))
            store.saveTunnel(TunnelSettings(tunnelFile(), "test", true))
        }
        return RemoteAccess(storeScope, store, backend, route, "test", handshakeMs = handshakeMs).also { it.foreground() }
    }

    private fun assertCameraRetry(remote: RemoteAccess) {
        failing["/api/fork/app/config"] = 503
        val vm = viewModel(remoteAccess = remote)
        await("camera failure instead of an endless skeleton") { vm.cameras is Remote.Failed }
        val retryReceived = CountDownLatch(1)
        val finish = CountDownLatch(1)
        hooks["/api/fork/app/config"] = {
            retryReceived.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            MockResponse.Builder().body("""{"cameras":{"front":{}}}""").build()
        }
        try {
            runOnMain { vm.refreshCameras() }
            assertTrue("The retry asked the server again", retryReceived.await(5, TimeUnit.SECONDS))
            assertTrue("The retry shows as loading", runOnMain { vm.cameraStatus.refreshing && vm.cameras == Remote.Loading })
        } finally {
            finish.countDown()
        }
        await("retried camera list") { vm.cameraByName("front") != null && !vm.cameraStatus.refreshing }
    }

    @Test
    fun aRouteChangeDuringSignInReadsFreshConfigBeforeShowingCameras() {
        val remote = tunnel(FakeBackend(), FakeRoute(Reach.DIRECT))
        await("first settled route") { remote.routeDecision.value.routeReady }
        runBlocking { store.clearSession() }
        val vm = viewModel(remoteAccess = remote)
        val verified = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val first = AtomicBoolean(true)
        hooks["/api/fork/app/config"] = {
            if (first.getAndSet(false)) {
                verified.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                json("""{"cameras":{"prior":{}}}""")
            } else {
                json("""{"cameras":{"current":{}}}""")
            }
        }
        val original = remote.routeDecision.value
        try {
            runOnMain { vm.login(url(), "admin", "secret", selfSignedCert = false, consentKey = com.jtn.frigateviewer.data.OWN_TUNNEL) }
            assertTrue(verified.await(5, TimeUnit.SECONDS))
            runOnMain { remote.check() }
            await("new settled route") { remote.routeDecision.value.settledGeneration > original.settledGeneration }
        } finally {
            finish.countDown()
        }
        await("config for the new route") { vm.cameraByName("current") != null }
        assertEquals(null, runOnMain { vm.cameraByName("prior") })
    }

    @Test
    fun cameraReadWaitsForANewDecisionEvenWhileStatusStillShowsHome() {
        val prior = FakeRoute(Reach.DIRECT)
        val release = CompletableDeferred<Unit>()
        val route = object : DirectRoute by prior {
            override suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String?): Probe {
                if (prior.checkedWithTunnel.isNotEmpty()) release.await()
                return prior.check(baseUrl, ownTunnelUp, fingerprint)
            }
        }
        val remote = tunnel(FakeBackend(), route)
        await("first home decision") { remote.routeDecision.value.isSettled }
        val vm = viewModel(remoteAccess = remote)
        await("initial cameras") { vm.cameras is Remote.Ready }
        val count = paths.count { it == "/api/fork/app/config" }
        val previous = remote.routeDecision.value
        try {
            runOnMain {
                remote.check()
                assertEquals(TunnelStatus.Home, remote.status)
                assertFalse(remote.routeDecision.value.isSettled)
                assertEquals(null, vm.refreshCameras())
            }
            assertEquals(count, paths.count { it == "/api/fork/app/config" })
        } finally {
            release.complete(Unit)
        }
        await("cameras after recheck") {
            remote.routeDecision.value.settledGeneration > previous.settledGeneration &&
                paths.count { it == "/api/fork/app/config" } > count && !vm.cameraStatus.refreshing
        }
    }

    @Test
    fun aVisibleTileRestartsOnceWhenAnUnavailableRouteBecomesReadyAfterSigningInAgain() = runBlocking {
        val route = FakeRoute(Reach.NO_NETWORK)
        val remote = tunnel(FakeBackend(), route)
        await("no network") { remote.status == TunnelStatus.NoNetwork }
        val vm = viewModel(remoteAccess = remote)
        runOnMain { vm.logout() }
        await("sign-out") { vm.session == null }
        signIn(vm)
        val reads = AtomicInteger()
        val tile = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
            vm.snapshots.follow("front", 60_000) {
                reads.incrementAndGet()
                awaitCancellation()
            }
        }
        try {
            await("tile started") { reads.get() == 1 }
            runOnMain { remote.check() }.join()
            runOnMain {
                assertEquals(TunnelStatus.NoNetwork, remote.status)
                assertEquals(1, reads.get())
            }
            route.reach = Reach.DIRECT
            runOnMain { remote.check() }.join()
            await("one new read on the ready route") { remote.routeReady && reads.get() >= 2 }
            assertEquals(2, reads.get())
        } finally {
            tile.cancel()
        }
    }

    @Test
    fun backgroundDoesNotStartACameraConfigRead() {
        val remote = tunnel(FakeBackend(), FakeRoute(Reach.DIRECT))
        await("home decision") { remote.routeDecision.value.routeReady }
        val vm = viewModel(remoteAccess = remote)
        await("initial cameras") { vm.cameras is Remote.Ready }
        val reads = paths.count { it == "/api/fork/app/config" }
        runOnMain {
            remote.background()
            Snapshot.sendApplyNotifications()
        }
        // Drain the route collector and verify the background gate also covers a stale read's retry.
        runOnMain {
            assertFalse(vm.cameraStatus.refreshing)
            assertEquals(null, vm.refreshCameras())
        }
        assertEquals(reads, paths.count { it == "/api/fork/app/config" })
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun authBackoffLeavesTheRunningTunnelUpAcrossThreeRetries() {
        // The view model, the tunnel and their settings share one virtual clock, so
        // the 1, 2 and 4 s backoffs and the tunnel's own retry take no real time.
        // Only the requests to the fake server are real, and each wait is for one.
        val testMain = StandardTestDispatcher()
        val scheduler = testMain.scheduler
        val timed = CoroutineScope(testMain + SupervisorJob())
        val clock = { scheduler.currentTime }
        val settings = testSettingsStore(File(temp.newFolder(), "server.preferences_pb"), timed, testMain)
        val backend = FakeBackend().apply { answers = false }
        val route = FakeRoute(Reach.DIRECT).apply { packet = { OriginAnswer.UNREACHED } }
        Dispatchers.setMain(testMain)
        try {
            val saved = timed.launch {
                settings.save(ServerSettings(baseUrl = url(), username = "admin", token = "saved"))
                settings.saveTunnel(TunnelSettings(tunnelFile(), "test", true))
            }
            scheduler.awaitIo("saved settings") { saved.isCompleted }
            val log = TunnelLog(clock = clock)
            val remote = RemoteAccess(timed, settings, backend, route, "test", handshakeMs = 10, log = log, clock = clock)
            remote.foreground()
            scheduler.awaitIo("home route") { remote.routeDecision.value.routeReady }
            val vm = AppViewModel(
                SavedStateHandle(),
                settings,
                remoteAccess = remote,
                elapsed = clock,
                isMainThread = { false },
            )
            viewModels += vm
            scheduler.awaitIo("initial cameras") { vm.cameras is Remote.Ready }
            hooks["/api/fork/app/config"] = { MockResponse.Builder().code(401).build() }
            hooks["/api/profile"] = { MockResponse.Builder().code(503).build() }
            vm.foreground(true)
            vm.refreshCameras()
            scheduler.awaitIo("401 with an unreachable verification probe") { vm.authState == AuthState.RECONNECT }
            route.reach = Reach.NOT_DIRECT
            remote.check()
            // The tunnel side is all fakes, so its 10 ms wait for a handshake runs on virtual
            // time, in steps, and ends well before the first 1 s backoff is due.
            val settleBy = scheduler.currentTime + 500
            while ((remote.routeDecision.value.status as? TunnelStatus.Failed)?.noAnswer != true) {
                assertTrue("The silent tunnel settled within 500 ms", scheduler.currentTime < settleBy)
                scheduler.advanceTimeBy(10)
                scheduler.runCurrent()
            }
            // RECONNECT is set together with the next backoff, so each wait ends with it scheduled.
            listOf(1_000L, 2_000L, 4_000L).forEachIndexed { index, backoff ->
                scheduler.advanceTimeBy(backoff)
                scheduler.awaitIo("verification after backoff ${index + 1}") {
                    vm.authHistory.entries.count { "API BACKOFF" in it.reportText } == index + 1 && vm.authState == AuthState.RECONNECT
                }
            }
            assertTrue(route.tunnelProbes >= 2)
            assertEquals(1, backend.ups.size)
            assertEquals(0, backend.downs.get())
        } finally {
            viewModels.forEach { it.viewModelScope.cancel() }
            timed.cancel()
            scheduler.awaitIo("timed scope cancelled") { timed.coroutineContext.job.isCompleted }
            Dispatchers.setMain(main)
        }
    }

    @Test
    fun authenticatedCameraReadRevalidatesAnUnreadyHomeRoute() {
        val remote = tunnel(FakeBackend(), FakeRoute(Reach.ORIGIN_ERROR))
        await("unready home route") { remote.routeDecision.value.status == TunnelStatus.Home }
        val outage = remote.routeDecision.value
        assertFalse(outage.routeReady)
        for (path in listOf("/api/version", "/api/review", "/api/profile")) failing[path] = 503
        val vm = viewModel(remoteAccess = remote)
        await("authenticated requests confirm home") { vm.cameras is Remote.Failed && remote.routeDecision.value.routeReady }
        assertEquals(outage.settledGeneration, remote.routeDecision.value.settledGeneration)
        assertTrue(remote.routeReady)
    }

    @Test
    fun authenticatedCameraReadConfirmsAnUnreadyTunnelEvenWhileVersionAndProfileFail() {
        val backend = FakeBackend()
        val route = FakeRoute(Reach.NOT_DIRECT).apply { tunnelProblem = Probe(Reach.ORIGIN_ERROR, "HTTP 502") }
        val remote = tunnel(backend, route)
        await("unready tunnel") { remote.routeDecision.value.status == TunnelStatus.FrigateUnreachable }
        for (path in listOf("/api/version", "/api/review", "/api/profile")) failing[path] = 503
        val vm = viewModel(remoteAccess = remote)
        await("protected camera read confirms tunnel") { vm.cameras is Remote.Failed && remote.routeDecision.value.routeReady }
        assertEquals(TunnelStatus.Connected, remote.status)
        assertEquals(1, backend.ups.size)
        assertEquals(0, backend.downs.get())
    }

    @Test
    fun reconnectRetryShowsProgressAndOnlyTheMatchingFreshProfileConfirmsTheTunnel() {
        val backend = FakeBackend()
        val route = FakeRoute(Reach.NOT_DIRECT).apply { tunnelProblem = Probe(Reach.ORIGIN_ERROR, "HTTP 502") }
        val remote = tunnel(backend, route)
        await("unready tunnel") { remote.routeDecision.value.status == TunnelStatus.FrigateUnreachable }
        for (path in listOf("/api/fork/app/config", "/api/version", "/api/review", "/api/profile")) failing[path] = 503
        val vm = viewModel(remoteAccess = remote)
        runOnMain { vm.sessionRefused(requireNotNull(vm.session)) }
        await("reconnect screen") { vm.authState == AuthState.RECONNECT }
        val fresh = CountDownLatch(1)
        val finish = CountDownLatch(1)
        hooks["/api/profile"] = { request ->
            if (request.headers["Cache-Control"] == "no-cache") {
                fresh.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                MockResponse.Builder().body("""{"username":"admin"}""").build()
            } else {
                MockResponse.Builder().code(503).build()
            }
        }
        try {
            runOnMain {
                vm.retryAuth()
                assertEquals(AuthState.VERIFYING, vm.authState)
            }
            assertTrue(fresh.await(5, TimeUnit.SECONDS))
            assertFalse(remote.routeReady)
        } finally {
            finish.countDown()
        }
        await("widget handoff and Settings see the verified tunnel") {
            remote.routeDecision.value.status == TunnelStatus.Connected && remote.status == TunnelStatus.Connected &&
                remote.routeReady && vm.authState == AuthState.READY
        }
        assertEquals(1, backend.ups.size)
        assertEquals(0, backend.downs.get())
    }

    @Test
    fun aProfile401AcrossARouteCheckCanBeRetriedByTheCameraLoader() {
        val remote = tunnel(FakeBackend(), FakeRoute(Reach.DIRECT))
        await("home route") { remote.routeDecision.value.routeReady }
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        hooks["/api/profile"] = {
            if (first.getAndSet(false)) {
                received.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                MockResponse.Builder().code(401).build()
            } else {
                MockResponse.Builder().body("""{"username":"admin","role":"admin","allowed_cameras":["front"]}""").build()
            }
        }
        bodies["/api/fork/app/config"] = """{"cameras":{"front":{},"back":{}}}"""
        val vm = viewModel(remoteAccess = remote)
        try {
            assertTrue(received.await(5, TimeUnit.SECONDS))
            val check = runOnMain { remote.check() }
            runBlocking { check.join() }
        } finally {
            release.countDown()
        }
        await("loader settled after the obsolete 401") { vm.cameras !is Remote.Loading && !vm.cameraStatus.refreshing }
        assertEquals("An obsolete profile cannot broaden access", null, runOnMain { vm.cameraByName("back") })
        runOnMain { vm.refreshCameras() }
        await("camera permissions read on the settled route") {
            vm.controls.isAdmin && vm.cameras is Remote.Ready && vm.cameraByName("back") == null && !vm.cameraStatus.refreshing
        }
        assertEquals(2, paths.count { it == "/api/profile" })
        assertEquals(AuthState.READY, vm.authState)
    }

    @Test
    fun profileOutageAfterARouteChangeKeepsOnlyConfirmedCamerasUntilPermissionsRecover() {
        val route = FakeRoute(Reach.NO_NETWORK)
        val remote = tunnel(FakeBackend(), route)
        await("settled offline route") { remote.status == TunnelStatus.NoNetwork }
        bodies["/api/fork/app/config"] = """{"cameras":{"front":{},"back":{},"removed":{}}}"""
        bodies["/api/profile"] = """{"username":"admin","allowed_cameras":["front","removed"]}"""
        val directory = temp.newFolder()
        store.startup.frames.directory = directory
        val vm = viewModel(remoteAccess = remote)
        await("confirmed front camera") { vm.startup.confirmed?.size == 2 }
        val owner = runOnMain { requireNotNull(vm.session).settings }
        val frontPicture = File(directory, widgetKey(owner.pictureOwner, "front")).apply { writeBytes(byteArrayOf(1)) }
        runOnMain { vm.foreground(true) }
        bodies["/api/fork/app/config"] = """{"cameras":{"front":{},"back":{}}}"""
        failing["/api/profile"] = 503
        // A newly verified route invalidates the shared profile read.
        route.reach = Reach.DIRECT
        runOnMain { remote.check() }
        await("cached notice") { vm.cameraStatus.cachedAt != null && !vm.cameraStatus.refreshing }
        assertEquals(listOf("front"), (runOnMain { vm.cameras } as Remote.Ready).value.map { it.name })
        assertEquals("front", runBlocking { store.startup.restore(owner) }?.cameras?.single()?.name)
        assertTrue("The previously permitted picture survives the interruption", frontPicture.exists())
        bodies["/api/profile"] = """{"username":"admin","allowed_cameras":["back"]}"""
        failing.remove("/api/profile")
        val recovered = runOnMain { requireNotNull(vm.refreshCameras()) }
        runBlocking { recovered.join() }
        assertEquals(null, runOnMain { vm.cameraStatus.cachedAt })
        assertEquals("back", runOnMain { vm.startup.confirmed?.singleOrNull()?.name })
        assertEquals(null, runOnMain { vm.cameraByName("front") })
        assertEquals("back", runBlocking { store.startup.restore(owner) }?.cameras?.single()?.name)
        assertFalse("The no-longer-permitted picture was removed", frontPicture.exists())
    }

    @Test
    fun coldStartWithoutANetworkShowsACameraFailureAndAllowsRetry() {
        val remote = tunnel(FakeBackend(), FakeRoute(Reach.NO_NETWORK))
        await("no network") { remote.status == TunnelStatus.NoNetwork }
        assertCameraRetry(remote)
    }

    @Test
    fun aRetryAsksAgainWhileTheFailedReadIsStillSavingItsResult() {
        // A read that has shown its failure goes on to save it for the next start. The suite
        // only sometimes retried inside that save; holding the store's IO keeps it open.
        val io = HeldDispatcher()
        store = testSettingsStore(File(temp.newFolder(), "server.preferences_pb"), storeScope, io)
        val remote = tunnel(FakeBackend(), FakeRoute(Reach.NO_NETWORK))
        await("no network") { remote.status == TunnelStatus.NoNetwork }
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        hooks["/api/fork/app/config"] = {
            asked.countDown()
            check(answer.await(5, TimeUnit.SECONDS))
            MockResponse.Builder().code(503).build()
        }
        val vm = viewModel(remoteAccess = remote)
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        io.hold()
        try {
            answer.countDown()
            await("camera failure shown while it is saved") { vm.cameras is Remote.Failed }
            hooks["/api/fork/app/config"] = { MockResponse.Builder().body("""{"cameras":{"front":{}}}""").build() }
            runOnMain { vm.refreshCameras() }
            await("retried camera list") { vm.cameraByName("front") != null }
            assertEquals(2, paths.count { it == "/api/fork/app/config" })
        } finally {
            answer.countDown()
            io.release()
        }
    }

    @Test
    fun coldStartWithAFailedTunnelShowsACameraFailureAndAllowsRetry() {
        val remote = tunnel(FakeBackend().apply { failure = "unavailable" }, FakeRoute(Reach.NOT_DIRECT))
        await("failed tunnel") { remote.status is TunnelStatus.Failed }
        assertCameraRetry(remote)
    }

    @Test
    fun anInitialCameraResultFromALostRouteIsReplacedOnTheCurrentRoute() {
        val route = FakeRoute(Reach.DIRECT)
        val remote = tunnel(FakeBackend(), route)
        await("direct route") { remote.status == TunnelStatus.Home }
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val first = AtomicBoolean(true)
        hooks["/api/fork/app/config"] = {
            if (first.getAndSet(false)) {
                started.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                MockResponse.Builder().body("""{"cameras":{"old":{}}}""").build()
            } else {
                MockResponse.Builder().code(503).build()
            }
        }
        val vm = viewModel(remoteAccess = remote)
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            route.reach = Reach.NO_NETWORK
            runOnMain { remote.check() }
            await("lost route") { remote.status == TunnelStatus.NoNetwork }
        } finally {
            finish.countDown()
        }
        Snapshot.sendApplyNotifications()
        await("current route failure") { vm.cameras is Remote.Failed && !vm.cameraStatus.refreshing }
        assertTrue(paths.count { it == "/api/fork/app/config" } >= 2)
    }

    @Test
    fun untrustedWifiWaitsForThePendingTunnelDecision() {
        val route = FakeRoute(Reach.NOT_DIRECT)
        val remote = tunnel(FakeBackend().apply { answers = false }, route)
        await("tunnel handshake pending") { remote.status == TunnelStatus.Connecting }
        store.routes = com.jtn.frigateviewer.data.CleartextRoutes { com.jtn.frigateviewer.data.HttpPath("untrusted") }
        val vm = viewModel(remoteAccess = remote)
        await("startup request denied") { vm.serverVersion is Remote.Failed }
        assertEquals(null, runOnMain { vm.networkConsent.pending })
        route.reach = Reach.DIRECT
        runOnMain { remote.check() }
        await("settled direct network prompts") { vm.networkConsent.pending == "untrusted" }
    }

    @Test
    fun aCameraReadDeferredAtStartupRunsWhenVerificationCompletesOnTheSettledRoute() {
        val route = FakeRoute(Reach.NOT_DIRECT)
        val remote = tunnel(FakeBackend().apply { answers = false }, route)
        await("waiting for tunnel handshake") { remote.status == TunnelStatus.Connecting }
        val firstVersion = AtomicBoolean(true)
        hooks["/api/version"] = { if (firstVersion.getAndSet(false)) MockResponse.Builder().code(401).build() else null }
        val probe = CountDownLatch(1)
        val confirm = CountDownLatch(1)
        hooks["/api/profile"] = { request ->
            if (request.headers["Cache-Control"] == "no-cache") {
                probe.countDown()
                check(confirm.await(5, TimeUnit.SECONDS))
            }
            MockResponse.Builder().body("""{"username":"admin"}""").build()
        }
        bodies["/api/fork/app/config"] = """{"cameras":{"front":{}}}"""
        val vm = viewModel(remoteAccess = remote)
        try {
            await("startup 401 undergoing verification") { vm.authState == AuthState.CHECKING || vm.authState == AuthState.VERIFYING }
            assertEquals(Remote.Loading, runOnMain { vm.cameras })
            route.reach = Reach.DIRECT
            runOnMain { remote.check() }
            await("direct route") { remote.status == TunnelStatus.Home }
            Snapshot.sendApplyNotifications()
            assertTrue(probe.await(5, TimeUnit.SECONDS))
            assertFalse("/api/fork/app/config" in paths)
        } finally {
            confirm.countDown()
        }
        await("camera list restored without another route change") { vm.authState == AuthState.READY && vm.cameraByName("front") != null }
        assertEquals(1, paths.count { it == "/api/fork/app/config" })
    }
}

/** [Dispatchers.IO], except that work dispatched between [hold] and [release] waits for [release]. */
private class HeldDispatcher : CoroutineDispatcher() {
    private val waiting = mutableListOf<Runnable>()
    private var holding = false

    fun hold() = synchronized(this) { holding = true }

    fun release() {
        val held = synchronized(this) {
            holding = false
            waiting.toList().also { waiting.clear() }
        }
        held.forEach { Dispatchers.IO.dispatch(EmptyCoroutineContext, it) }
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val held = synchronized(this) { holding.also { if (it) waiting += block } }
        if (!held) Dispatchers.IO.dispatch(context, block)
    }
}
