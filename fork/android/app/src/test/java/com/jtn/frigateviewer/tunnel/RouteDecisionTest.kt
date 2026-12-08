package com.jtn.frigateviewer.tunnel

import com.jtn.frigateviewer.data.TunnelSettings
import com.wireguard.android.backend.Tunnel
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RouteDecisionTest : RemoteAccessFixture() {
    @Test
    fun coldStartWaitsForTheStoreAndEveryDecisionAdvancesEvenWithoutAWorkingRoute() = runTest {
        val remote = remote(tunnel = null)
        assertEquals(TunnelStatus.Checking, remote.status)
        assertEquals(0L, remote.routeDecision.value.settledGeneration)
        val first = async(start = CoroutineStart.UNDISPATCHED) { remote.routeDecision.first { it.isSettled } }
        assertFalse(first.isCompleted)
        remote.foreground()
        assertEquals(TunnelStatus.NotSetUp, first.await().status)
        val profile = TunnelSettings(tunnelFile(), "home", enabled = false)
        store.saveTunnel(profile)
        advanceUntil { remote.routeDecision.value.status == TunnelStatus.Off }
        var previous = remote.routeDecision.value.settledGeneration
        suspend fun decided(expected: TunnelStatus) {
            remote.check().join()
            val result = remote.routeDecision.first { it.isSettled && it.settledGeneration > previous }
            assertEquals(expected, result.status)
            assertTrue(result.settledGeneration > previous)
            assertFalse(result.routeReady)
            previous = result.settledGeneration
        }
        decided(TunnelStatus.Off)
        route.reach = Reach.NO_NETWORK
        store.saveTunnel(profile.copy(enabled = true))
        decided(TunnelStatus.NoNetwork)
        route.reach = Reach.NOT_DIRECT
        backend.permitted = false
        decided(TunnelStatus.NeedsPermission)
        route.otherVpn = true
        decided(TunnelStatus.OtherVpnInTheWay)
        route.otherVpn = false
        backend.permitted = true
        backend.failure = "Could not start"
        decided(TunnelStatus.Failed("Could not start"))
        remote.background()
        decided(TunnelStatus.Inactive)
        remote.foreground()
        assertFalse(remote.routeDecision.value.isSettled)
        backend.failure = null
        advanceUntil { remote.routeDecision.value.status == TunnelStatus.Connected }
        assertTrue(remote.routeDecision.value.routeReady)
        backend.stopOutside()
        advanceUntil { remote.routeDecision.value.status == TunnelStatus.StoppedOutside }
        assertFalse(remote.routeDecision.value.routeReady)
    }

    @Test
    fun initialEndpointLookupRetriesOnItsOwnUntilItSucceeds() = runTest {
        var lookups = 0
        route.resolve = { config, _ ->
            if (++lookups <= 2) throw UnknownHostException()
            config
        }
        val remote = remote()
        remote.foreground()
        advanceUntil { (remote.routeDecision.value.status as? TunnelStatus.Failed)?.endpointLookup == true }
        assertFalse(remote.routeReady)
        assertTrue(backend.ups.isEmpty())
        advanceUntil(16_000) { remote.routeDecision.value.routeReady }
        assertEquals(3, lookups)
        assertEquals(1, backend.ups.size)
    }

    @Test
    fun recoveryHasAFiniteBudgetOnAHealthyPeerWithAnUnreachableServer() = runTest {
        route.tunnelProblem = Probe(Reach.ORIGIN_ERROR, "HTTP 502")
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.routeDecision.value.status == TunnelStatus.FrigateUnreachable }
        elapse(600_000)
        assertEquals(6, route.tunnelProbes)
        assertFalse(remote.routeReady)
        assertEquals(1, backend.ups.size)
    }

    @Test
    fun repeatedChecksKeepUnchangedEndpointsWhenThePeerIsRecent() = runTest {
        route.resolve = { config, ipv6 ->
            resolvePeers(config, ipv6) { arrayOf(InetAddress.getByName("192.0.2.1"), InetAddress.getByName("2001:db8::1")) }
        }
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.routeReady }
        route.packet = { OriginAnswer.UNREACHED }
        repeat(3) {
            remote.check().join()
            assertEquals(TunnelStatus.FrigateUnreachable, remote.routeDecision.value.status)
        }
        assertEquals(1, backend.ups.size)
        assertEquals(0, backend.downs.get())
    }

    @Test
    fun backgroundDuringEndpointResolutionPreventsALateStart() = runTest {
        val resolving = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        route.resolve = { config, _ ->
            resolving.complete(Unit)
            withContext(NonCancellable) { release.await() }
            config
        }
        val remote = remote()
        remote.foreground()
        resolving.await()
        remote.background()
        release.complete(Unit)
        elapse(30_000)
        assertEquals(TunnelStatus.Inactive, remote.routeDecision.value.status)
        assertEquals(0, route.tunnelProbes)
        assertTrue(backend.ups.isEmpty())
    }

    @Test
    fun backgroundRetiresANativeStartThatWasAlreadyInFlight() = runTest {
        backend.upMs = 500
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.log.entries.any { "VPN server address" in it.text } }
        remote.background()
        elapse(1_000)
        assertEquals(1, backend.ups.size)
        assertEquals(1, backend.downs.get())
        assertEquals(TunnelStatus.Inactive, remote.routeDecision.value.status)
        assertFalse(remote.routeReady)
        assertEquals(0, route.tunnelProbes)
    }

    @Test
    fun anIntentionalDownBelongsOnlyToTheRetiredHandle() {
        var outside = 0
        val runs = WireGuardRuns { outside++ }
        val retired = runs.begin()
        runs.retire(retired)
        val current = runs.begin()
        repeat(2) { retired.onStateChange(Tunnel.State.DOWN) }
        assertSame(current, runs.current)
        assertEquals(0, outside)
        repeat(2) { current.onStateChange(Tunnel.State.DOWN) }
        assertEquals(1, outside)
        assertNull(runs.current)
    }
}
