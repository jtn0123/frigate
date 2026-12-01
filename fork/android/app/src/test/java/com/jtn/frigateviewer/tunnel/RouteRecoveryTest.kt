package com.jtn.frigateviewer.tunnel

import kotlinx.coroutines.flow.first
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
    fun transientStartFailuresUseTheForegroundRecoveryBudget() = runTest {
        backend.cause = java.util.concurrent.TimeoutException()
        backend.failure = "The VPN service did not start in time."
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.routeDecision.value.status is TunnelStatus.Failed }
        val first = remote.routeDecision.value.settledGeneration
        elapse(180_000)
        assertEquals(first + 5, remote.routeDecision.value.settledGeneration)
        backend.failure = null
        elapse(180_000)
        assertTrue(backend.ups.isEmpty())
        backend.failure = "The VPN service did not start in time."
        remote.check().join()
        backend.failure = null
        advanceUntil(6_000) { remote.routeReady }
        assertEquals(1, backend.ups.size)
    }

    @Test
    fun automaticRecoveryWaitsForTheOwnerWhenVpnUseIsBlocked() = runTest {
        backend.permitted = false
        val remote = remote()
        remote.foreground()
        suspend fun assertNoRechecks(status: TunnelStatus) {
            advanceUntil { remote.routeDecision.value.status == status }
            val decision = remote.routeDecision.value
            val ups = backend.ups.size
            elapse(180_000)
            assertEquals(decision, remote.routeDecision.value)
            assertEquals(ups, backend.ups.size)
        }
        assertNoRechecks(TunnelStatus.NeedsPermission)
        backend.permitted = true
        route.otherVpn = true
        remote.check().join()
        assertNoRechecks(TunnelStatus.OtherVpnInTheWay)
        route.otherVpn = false
        remote.check().join()
        backend.stopOutside()
        assertNoRechecks(TunnelStatus.StoppedOutside)
    }

    @Test
    fun directServerErrorKeepsAndRevalidatesAnAlreadyWorkingTunnel() = runTest {
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Connected }
        val previous = remote.readyGeneration
        route.reach = Reach.ORIGIN_ERROR
        route.onChange!!()
        advanceUntil { remote.readyGeneration > previous }
        assertEquals(TunnelStatus.Connected, remote.status)
        assertEquals(0, backend.downs.get())
        assertEquals(1, backend.ups.size)
        // A second VPN may appear before Android delivers the service stop.
        val asks = backend.permissionAsks.get()
        route.otherVpn = true
        remote.check().join()
        assertFalse(remote.routeReady)
        assertEquals(0, backend.downs.get())
        assertEquals(asks, backend.permissionAsks.get())
    }

    @Test
    fun aThirtySecondServerRestartRecoversWithoutANewHandshake() = runTest {
        route.tunnelProblem = Probe(Reach.ORIGIN_ERROR, "HTTP 502")
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.FrigateUnreachable }
        elapse(30_000)
        assertEquals(TunnelStatus.FrigateUnreachable, remote.routeDecision.value.status)
        route.tunnelProblem = null
        advanceUntil(6_000) { remote.status == TunnelStatus.Connected }
        assertTrue(remote.routeReady)
        assertEquals(1, backend.ups.size)
    }

    @Test
    fun closeAtHomeThenStartAwayHonorsTheServiceTeardownWindow() = runTest {
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Connected }
        route.reach = Reach.DIRECT
        remote.check()
        advanceUntil { remote.status == TunnelStatus.Home }
        route.reach = Reach.NOT_DIRECT
        remote.check()
        elapse(900)
        assertEquals(1, backend.ups.size)
        advanceUntil { backend.ups.size == 2 && remote.status == TunnelStatus.Connected }
        backend.stopOutside()
        advanceUntil { remote.status == TunnelStatus.StoppedOutside }
        assertTrue(remote.stoppedOutside)
        assertEquals(2, backend.ups.size)
    }

    @Test
    fun takeoverChoiceExpiresWhenTheOwnerLeavesOrConsentReturnsInBackground() = runTest {
        route.otherVpn = true
        val remote = remote(idleMs = 100)
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.OtherVpnInTheWay }
        remote.startTunnel()
        remote.background()
        remote.consentResult(true, takeoverRequested = true, force = true)
        elapse(200)
        assertFalse(remote.overOtherVpn)
        remote.foreground()
        elapse(200)
        assertEquals(TunnelStatus.OtherVpnInTheWay, remote.status)
        assertTrue(backend.ups.isEmpty())
        assertEquals(0, backend.permissionAsks.get())
    }

    @Test
    fun originErrorAtHomeKeepsTheVpnOffWithoutConsent() = runTest {
        route.reach = Reach.ORIGIN_ERROR
        backend.permitted = false
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Home }
        assertEquals(0, backend.permissionAsks.get())
        assertTrue(backend.ups.isEmpty())
        val outage = remote.routeDecision.value
        assertEquals(TunnelStatus.Home, outage.status)
        assertFalse(outage.routeReady)
        elapse(30_000)
        route.reach = Reach.DIRECT
        advanceUntil(6_000) { remote.routeDecision.value.routeReady }
        assertEquals(0, backend.permissionAsks.get())
        assertTrue(remote.routeDecision.value.settledGeneration > outage.settledGeneration)
    }

    @Test
    fun afterRecoveryIsSpentOnlyTheCurrentOriginAndDecisionCanConfirmHome() = runTest {
        route.reach = Reach.ORIGIN_ERROR
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.routeDecision.value.status == TunnelStatus.Home }
        val initial = remote.routeDecision.value
        elapse(180_000)
        val last = remote.routeDecision.value
        assertEquals(initial.settledGeneration + 5, last.settledGeneration)
        val settings = store.settings.first()
        remote.authenticated(initial.settledGeneration, settings)
        remote.authenticated(last.settledGeneration, settings.copy(baseUrl = "https://other.example"))
        assertFalse(remote.routeReady)
        remote.authenticated(last.settledGeneration, settings)
        assertTrue(remote.routeReady)
        assertEquals(last.copy(routeReady = true), remote.routeDecision.value)
        assertTrue(backend.ups.isEmpty())
    }

    @Test
    fun authenticatedResponseAfterBudgetExhaustionConfirmsTheRunningPeerOnlyOnTheMatchingRoute() = runTest {
        for (silent in listOf(false, true)) {
            backend.answers = !silent
            route.tunnelProblem = Probe(Reach.ORIGIN_ERROR, "HTTP 502")
            val remote = remote(handshakeMs = 100)
            remote.foreground()
            advanceUntil { remote.routeDecision.value.status.unconfirmedTunnel }
            val initial = remote.routeDecision.value
            elapse(180_000)
            val last = remote.routeDecision.value
            assertEquals(initial.settledGeneration + 5, last.settledGeneration)
            val settings = store.settings.first()
            val generation = requireNotNull(last.unconfirmedOrigin)
            remote.authenticated(initial.settledGeneration, settings)
            remote.authenticated(generation, settings.copy(certificatePin = "new", selfSignedCert = true))
            assertFalse(remote.routeReady)
            val ups = backend.ups.size
            val downs = backend.downs.get()
            backend.answers = true
            remote.authenticated(generation, settings)
            assertTrue(remote.routeReady)
            assertEquals(TunnelStatus.Connected, remote.status)
            assertEquals(last.copy(status = TunnelStatus.Connected, routeReady = true), remote.routeDecision.value)
            assertEquals(ups, backend.ups.size)
            assertEquals(downs, backend.downs.get())
            remote.background()
            elapse(61_000)
        }
    }

    @Test
    fun aProtectedReplyBeforeTheHandshakeStatsWakesOnePeerCheck() = runTest {
        backend.answers = false
        val remote = remote(handshakeMs = 500)
        remote.foreground()
        advanceUntil { remote.routeDecision.value.status.unconfirmedTunnel }
        elapse(180_000)
        val generation = requireNotNull(remote.routeDecision.value.unconfirmedOrigin)
        val settings = store.settings.first()
        val checks = route.checkedWithTunnel.size
        remote.authenticated(generation, settings)
        remote.authenticated(generation, settings)
        assertFalse(remote.routeReady)
        backend.answers = true
        advanceUntil(999) { remote.routeReady }
        assertEquals(checks + 1, route.checkedWithTunnel.size)
        assertEquals(1, backend.ups.size)
        assertEquals(0, backend.downs.get())
    }

    @Test
    fun successfulRequestsWithNoHandshakeDoNotRefillRecoveryOnEverySettledRound() = runTest {
        backend.answers = false
        val remote = remote(handshakeMs = 100)
        remote.foreground()
        advanceUntil { remote.routeDecision.value.status.unconfirmedTunnel }
        elapse(180_000)
        val settings = store.settings.first()
        val before = route.checkedWithTunnel.size
        repeat(150) {
            remote.routeDecision.value.unconfirmedOrigin?.let { remote.authenticated(it, settings) }
            elapse(1_000)
        }
        assertEquals(before + 6, route.checkedWithTunnel.size)
        assertFalse(remote.routeReady)
        backend.answers = true
        remote.authenticated(requireNotNull(remote.routeDecision.value.unconfirmedOrigin), settings)
        assertTrue(remote.routeReady)
        assertEquals(1, backend.ups.size)
        assertEquals(0, backend.downs.get())
    }

    @Test
    fun retryWakesTheFortySecondDelayAndSharesActiveNetworkWork() = runTest {
        route.tunnelProblem = Probe(Reach.ORIGIN_ERROR, "HTTP 502")
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.FrigateUnreachable }
        elapse(35_001)
        val probes = route.tunnelProbes
        route.tunnelProblem = null
        val first = remote.check(reusePending = true)
        assertFalse(remote.routeDecision.value.isSettled)
        assertTrue(first === remote.check(reusePending = true))
        advanceUntil(999) { remote.routeReady }
        assertEquals(probes + 1, route.tunnelProbes)
        assertEquals(1, backend.ups.size)
        assertEquals(0, backend.downs.get())
    }

    @Test
    fun badGatewayInTunnelRechecksWithoutRestarting() = runTest {
        route.tunnelProblem = Probe(Reach.ORIGIN_ERROR, "HTTP 502")
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.FrigateUnreachable }
        assertFalse(remote.routeReady)
        route.tunnelProblem = null
        advanceUntil { remote.status == TunnelStatus.Connected }
        assertEquals(1, backend.ups.size)
    }

    @Test
    fun lossOfNetworkConsumesTakeoverChoice() = runTest {
        route.otherVpn = true
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.OtherVpnInTheWay }
        route.reach = Reach.NO_NETWORK
        remote.startTunnel()
        advanceUntil { remote.status == TunnelStatus.NoNetwork }
        route.reach = Reach.NOT_DIRECT
        remote.check()
        advanceUntil { remote.status == TunnelStatus.OtherVpnInTheWay }
        assertTrue(backend.ups.isEmpty())
    }

    @Test
    fun revokeImmediatelyAfterADeadPeerRestartStaysStopped() = runTest {
        val remote = remote()
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Connected }
        backend.handshakeTime = 1L
        route.packet = { if (backend.ups.size == 1) OriginAnswer.UNREACHED else OriginAnswer.VERSION }
        remote.check()
        advanceUntil { backend.downs.get() == 1 }
        elapse(900)
        assertEquals(1, backend.ups.size)
        advanceUntil { backend.ups.size == 2 && remote.status == TunnelStatus.Connected }
        backend.stopOutside()
        advanceUntil { remote.status == TunnelStatus.StoppedOutside }
        assertEquals(2, backend.ups.size)
    }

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
        advanceUntil { remote.status == TunnelStatus.FrigateUnreachable }
        assertFalse(remote.routeReady)
        assertTrue(remote.log.entries.any { "Rechecking the running tunnel" in it.text })
        assertFalse(remote.log.entries.any { "private-gateway" in it.text })
        route.packet = { OriginAnswer.VERSION }
        advanceUntil { remote.status == TunnelStatus.Connected }
        assertEquals(1, backend.ups.size)
        assertEquals(0, backend.downs.get())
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
        store.tunnelPreferences.setExternalVpn(true)
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.ExternalUnavailable }
        route.otherVpn = true
        route.reach = Reach.DIRECT
        route.onChange!!()
        advanceUntil { remote.status == TunnelStatus.OtherVpn }
        assertTrue(remote.routeReady)
        assertEquals(0, backend.permissionAsks.get())
        assertTrue(backend.ups.isEmpty())
        store.tunnelPreferences.setExternalVpn(false)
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
        store.tunnelPreferences.setIdleMinutes(5)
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
