package com.jtn.frigateviewer.tunnel

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

/** The direct check on Android's networks: another app's VPN as the way the app's connections go. */
@RunWith(RobolectricTestRunner::class)
class AndroidDirectRouteTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    private fun caps(transport: Int, validated: Boolean = true): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also { caps ->
            shadowOf(caps).addTransportType(transport)
            if (validated) shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }

    @Test
    @org.robolectric.annotation.Config(shadows = [LocalNamesNetwork::class])
    fun shortAndMulticastNamesUseTheSelectedNetworksSystemLookup() = runBlocking {
        val network = ShadowNetwork.newInstance(WIFI_ID)
        for (name in listOf("frigate-unit-fixture", "frigate-unit-fixture.local")) {
            assertEquals(LocalNamesNetwork.address, networkAddresses(network, name).single())
        }
    }

    @Test
    @org.robolectric.annotation.Config(shadows = [LocalNamesNetwork::class])
    fun aPlatformResolverExceptionReachesTheProbeCoroutine() = runBlocking {
        val network = ShadowNetwork.newInstance(WIFI_ID)
        val vpn = ProbeWay("VPN", true, { networkAddresses(network, it) })
        val result = probe("https://unavailable.private/", vpn)
        assertEquals(
            Probe(
                Reach.NOT_DIRECT,
                "not reached VPN to https port 443 at a hostname ending .private (route probe failed (SecurityException))",
                otherVpn = true,
            ),
            result,
        )
    }

    @org.robolectric.annotation.Implements(android.net.Network::class)
    class LocalNamesNetwork {
        @org.robolectric.annotation.Implementation
        fun getAllByName(host: String): Array<java.net.InetAddress> {
            if (host == "unavailable.private") throw SecurityException("private DNS details")
            check(host == "frigate-unit-fixture" || host == "frigate-unit-fixture.local")
            return arrayOf(address)
        }

        companion object {
            val address = java.net.InetAddress.getByName("192.0.2.50")
        }
    }

    @Test
    fun anotherAppsVpnAsTheWayTheAppGoesIsSeen() {
        val route = AndroidDirectRoute(context)
        val default = connectivity.activeNetwork!!
        shadowOf(connectivity).setNetworkCapabilities(default, caps(NetworkCapabilities.TRANSPORT_VPN))
        assertTrue(route.otherVpnOn(ownTunnelUp = false))
        // Android does not say whose it is, so with the app's own tunnel up it is taken to be that.
        assertFalse(route.otherVpnOn(ownTunnelUp = true))

        shadowOf(connectivity).setNetworkCapabilities(default, caps(NetworkCapabilities.TRANSPORT_WIFI))
        assertFalse(route.otherVpnOn(ownTunnelUp = false))
    }

    @Test
    fun theServerIsTriedThroughAnotherAppsVpn() {
        val route = AndroidDirectRoute(context)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork!!, caps(NetworkCapabilities.TRANSPORT_VPN))
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body("0.16.0").build())
            val probe = runBlocking { route.check("http://127.0.0.1:${server.port}/", ownTunnelUp = false) }
            assertEquals(Reach.DIRECT, probe.reach)
            assertTrue(probe.otherVpn)
            assertTrue(probe.detail, probe.detail.startsWith("answered through another VPN to http port ${server.port}"))
        }
    }

    @Test
    fun withNoNetworkItSaysSo() {
        shadowOf(connectivity).setActiveNetworkInfo(null)
        val probe = runBlocking { AndroidDirectRoute(context).check("https://192.0.2.10:8971/", ownTunnelUp = false) }
        assertEquals(Reach.NO_NETWORK, probe.reach)
    }

    @Test
    fun watchingTellsChangesButNotTheNetworksThereAlready() {
        val route = AndroidDirectRoute(context)
        val wifi = ShadowNetwork.newInstance(WIFI_ID)
        val vpn = ShadowNetwork.newInstance(VPN_ID)
        // Known before the watch begins.
        shadowOf(connectivity).networkCallbacks.forEach { it.onCapabilitiesChanged(wifi, caps(NetworkCapabilities.TRANSPORT_WIFI)) }

        var changes = 0
        val watch = route.watch { changes++ }
        // Android replays each network to a new callback: not a change.
        shadowOf(connectivity).networkCallbacks.forEach { it.onCapabilitiesChanged(wifi, caps(NetworkCapabilities.TRANSPORT_WIFI)) }
        assertEquals(0, changes)

        // Teleport comes up, and goes again: both are changes, and an update saying the same is not.
        shadowOf(connectivity).networkCallbacks.forEach { it.onCapabilitiesChanged(vpn, caps(NetworkCapabilities.TRANSPORT_VPN)) }
        shadowOf(connectivity).networkCallbacks.forEach { it.onCapabilitiesChanged(vpn, caps(NetworkCapabilities.TRANSPORT_VPN)) }
        assertEquals(1, changes)
        shadowOf(connectivity).networkCallbacks.forEach { it.onLost(vpn) }
        assertEquals(2, changes)

        val before = shadowOf(connectivity).networkCallbacks.size
        watch.close()
        assertEquals(before - 2, shadowOf(connectivity).networkCallbacks.size)
    }

    @Test
    fun dnsUpdatesAndANewDefaultWithTheSameTransportsAreReportedOnlyOnce() {
        val route = AndroidDirectRoute(context)
        val wifi = connectivity.activeNetwork!!
        val second = ShadowNetwork.newInstance(WIFI_ID)
        val caps = caps(NetworkCapabilities.TRANSPORT_WIFI)
        listOf(wifi, second).forEach { network ->
            shadowOf(connectivity).networkCallbacks.forEach { it.onCapabilitiesChanged(network, caps) }
        }
        val existing = shadowOf(connectivity).networkCallbacks.toSet()
        var changes = 0
        val watch = route.watch { changes++ }
        val watching = shadowOf(connectivity).networkCallbacks - existing
        val link = LinkProperties().apply { setDnsServers(listOf(java.net.InetAddress.getByName("192.0.2.53"))) }
        repeat(2) { watching.forEach { it.onLinkPropertiesChanged(wifi, link) } }
        assertEquals(1, changes)
        repeat(2) { watching.forEach { it.onAvailable(second) } }
        assertEquals(2, changes)
        watch.close()
    }

    @Test
    fun ownVpnLossBeforeTheDefaultLossCallbackDoesNotScheduleAnotherRecovery() {
        val route = AndroidDirectRoute(context)
        val wifi = connectivity.activeNetwork!!
        val vpn = ShadowNetwork.newInstance(VPN_ID)
        val wifiCaps = caps(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(connectivity).setNetworkCapabilities(wifi, wifiCaps)
        shadowOf(connectivity).networkCallbacks.forEach { it.onCapabilitiesChanged(wifi, wifiCaps) }
        val existing = shadowOf(connectivity).networkCallbacks.toSet()
        var changes = 0
        val watch = route.watch({ true }) { changes++ }
        val callbacks = (shadowOf(connectivity).networkCallbacks - existing).toList()
        for (order in listOf(callbacks, callbacks.reversed())) {
            callbacks.forEach { it.onCapabilitiesChanged(vpn, caps(NetworkCapabilities.TRANSPORT_VPN)) }
            callbacks.forEach { it.onAvailable(vpn) }
            assertEquals(0, changes)
            order.forEach { it.onLost(vpn) }
            callbacks.forEach { it.onAvailable(wifi) }
            assertEquals(0, changes)
        }
        watch.close()
    }

    private companion object {
        const val WIFI_ID = 100
        const val VPN_ID = 101
    }
}
