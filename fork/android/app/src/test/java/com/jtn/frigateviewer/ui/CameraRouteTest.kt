package com.jtn.frigateviewer.ui

import androidx.compose.runtime.snapshots.Snapshot
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.tunnelFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraRouteTest : ViewerSessionFixture() {
    private fun tunnel(backend: FakeBackend, route: FakeRoute): RemoteAccess {
        runBlocking {
            store.save(ServerSettings(baseUrl = url(), username = "admin", token = "saved"))
            store.saveTunnel(TunnelSettings(tunnelFile(), "test", true))
        }
        return RemoteAccess(storeScope, store, backend, route, "test").also { it.foreground() }
    }

    private fun assertCameraRetry(remote: RemoteAccess) {
        failing["/api/config"] = 503
        val vm = viewModel(remoteAccess = remote)
        await("camera failure instead of an endless skeleton") { vm.cameras is Remote.Failed }
        val retryReceived = CountDownLatch(1)
        val finish = CountDownLatch(1)
        hooks["/api/config"] = {
            retryReceived.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            MockResponse.Builder().body("""{"cameras":{"front":{}}}""").build()
        }
        try {
            runOnMain { vm.refreshCameras() }
            assertTrue(retryReceived.await(5, TimeUnit.SECONDS))
            assertTrue(runOnMain { vm.cameraStatus.refreshing && vm.cameras == Remote.Loading })
        } finally {
            finish.countDown()
        }
        await("retried camera list") { vm.cameraByName("front") != null && !vm.cameraStatus.refreshing }
    }

    @Test
    fun coldStartWithoutANetworkShowsACameraFailureAndAllowsRetry() {
        val remote = tunnel(FakeBackend(), FakeRoute(Reach.NO_NETWORK))
        await("no network") { remote.status == TunnelStatus.NoNetwork }
        assertCameraRetry(remote)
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
        hooks["/api/config"] = {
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
        assertTrue(paths.count { it == "/api/config" } >= 2)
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
        bodies["/api/config"] = """{"cameras":{"front":{}}}"""
        val vm = viewModel(remoteAccess = remote)
        try {
            await("startup 401 undergoing verification") { vm.authState == AuthState.CHECKING || vm.authState == AuthState.VERIFYING }
            assertEquals(Remote.Loading, runOnMain { vm.cameras })
            route.reach = Reach.DIRECT
            runOnMain { remote.check() }
            await("direct route") { remote.status == TunnelStatus.Home }
            Snapshot.sendApplyNotifications()
            assertTrue(probe.await(5, TimeUnit.SECONDS))
            assertFalse("/api/config" in paths)
        } finally {
            confirm.countDown()
        }
        await("camera list restored without another route change") { vm.authState == AuthState.READY && vm.cameraByName("front") != null }
        assertEquals(1, paths.count { it == "/api/config" })
    }
}
