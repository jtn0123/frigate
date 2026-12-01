package com.jtn.frigateviewer.tunnel

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RouteRecoveryTest : RemoteAccessFixture() {
    @Test
    fun cachedHomeDoesNotHideAManualRetryOrAChangeOfTrust() = runTest {
        route.network = "wifi"
        route.reach = Reach.DIRECT
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Home }
        val initial = route.checkedWithTunnel.size
        remote.background()
        remote.foreground()
        elapse(100)
        assertEquals(initial, route.checkedWithTunnel.size)
        remote.check()
        elapse(100)
        assertEquals(initial + 1, route.checkedWithTunnel.size)
        store.update { it.copy(selfSignedCert = true, certificatePin = "changed") }
        elapse(100)
        assertEquals(initial + 2, route.checkedWithTunnel.size)
    }

    @Test
    fun anEndpointLookupFailureDoesNotPublishTheOldRoute() = runTest {
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Connected }
        route.packet = { OriginAnswer.UNREACHED }
        route.resolve = { _, _ -> throw java.net.UnknownHostException("private-gateway.home") }
        route.onChange!!()
        advanceUntil { remote.status is TunnelStatus.Failed }
        assertFalse(remote.routeReady)
        assertFalse(remote.log.entries.any { "private-gateway" in it.text })
    }

    @Test
    fun deniedTakeoverClearsTheChoiceAndRequiresAnotherTap() = runTest {
        route.otherVpn = true
        backend.permitted = false
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.OtherVpnInTheWay }
        remote.consentResult(false, takeoverRequested = true)
        elapse(100)
        assertEquals(0, backend.permissionAsks.get())
        assertTrue(backend.ups.isEmpty())
        backend.permitted = true
        remote.consentResult(true, takeoverRequested = true)
        advanceUntil { remote.status == TunnelStatus.Connected }
        assertFalse(remote.overOtherVpn)
    }

    @Test
    fun externalModeWorksWithoutAFileAndNeverClaimsTheVpnSlot() = runTest {
        val remote = remote(tunnel = null)
        store.setExternalVpn(true)
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.ExternalUnavailable }
        route.otherVpn = true
        route.reach = Reach.DIRECT
        route.onChange!!()
        advanceUntil { remote.status == TunnelStatus.OtherVpn }
        assertTrue(remote.routeReady)
        assertEquals(0, backend.permissionAsks.get())
        assertTrue(backend.ups.isEmpty())
        store.setExternalVpn(false)
        advanceUntil { remote.status == TunnelStatus.NotSetUp }
    }

    @Test
    fun knownAwayNetworkSkipsDirectCheckUntilEvidenceExpires() = runTest {
        route.network = "mobile"
        val remote = remote(idleMs = 100)
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Connected }
        val initial = route.checkedWithTunnel.size
        remote.background()
        elapse(120)
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Connected }
        assertEquals(initial, route.checkedWithTunnel.size)
        remote.background()
        elapse(180_001)
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Connected }
        assertEquals(initial + 1, route.checkedWithTunnel.size)
        remote.background()
        elapse(120)
        route.network = "away wifi"
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Connected }
        assertEquals(initial + 2, route.checkedWithTunnel.size)
    }

    @Test
    fun longerIdleGraceSurvivesReopenAndStillWaitsForTheLastClip() = runTest {
        val remote = remote()
        store.setIdleMinutes(5)
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Connected && remote.idleMinutes == 5 }
        remote.background()
        elapse(90_000)
        assertEquals(0, backend.downs.get())
        remote.foreground()
        val hold = remote.holds.hold()
        remote.background()
        elapse(300_100)
        assertEquals(0, backend.downs.get())
        hold.close()
        advanceUntil { backend.downs.get() == 1 }
    }
}
