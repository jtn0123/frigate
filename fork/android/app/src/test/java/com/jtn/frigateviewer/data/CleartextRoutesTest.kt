package com.jtn.frigateviewer.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
class CleartextRoutesTest {
    @Test
    fun fingerprintTracksTransportDnsAndSearchDomainWithoutLocationPermission() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = requireNotNull(cm.activeNetwork)
        val routes = CleartextRoutes.android(context)
        fun transport(value: Int) {
            val caps = ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).addTransportType(value)
            shadowOf(cm).setNetworkCapabilities(network, caps)
        }
        fun links(domain: String, vararg dns: String) {
            shadowOf(cm).setLinkProperties(
                network,
                LinkProperties().apply {
                    domains = domain
                    setDnsServers(dns.map(InetAddress::getByName))
                },
            )
        }

        transport(NetworkCapabilities.TRANSPORT_WIFI)
        links("home", "192.0.2.53", "192.0.2.54")
        val key = requireNotNull(routes.current("192.0.2.1")?.fingerprint)
        links("home", "192.0.2.54", "192.0.2.53")
        assertEquals(key, routes.current("192.0.2.1")?.fingerprint)
        links("away", "192.0.2.54", "192.0.2.53")
        assertNotEquals(key, routes.current("192.0.2.1")?.fingerprint)
        links("home", "192.0.2.53")
        assertNotEquals(key, routes.current("192.0.2.1")?.fingerprint)
        links("home", "192.0.2.53", "192.0.2.54")
        transport(NetworkCapabilities.TRANSPORT_ETHERNET)
        assertNotEquals(key, routes.current("192.0.2.1")?.fingerprint)
        links("")
        assertNull(routes.current("192.0.2.1")?.fingerprint)
    }

    private fun links(cidr: String, dns: String = "192.0.2.53") = LinkProperties().apply {
        setDnsServers(listOf(InetAddress.getByName(dns)))
        val route = RouteInfo::class.java.getConstructor(IpPrefix::class.java, InetAddress::class.java, String::class.java)
        val prefix = IpPrefix(InetAddress.getByName(cidr.substringBefore('/')), cidr.substringAfter('/').toInt())
        addRoute(route.newInstance(prefix, null, null))
    }

    @Test
    fun splitVpnUsesARoutedPhysicalNetworkAndBindsTheCheckedNetwork() {
        val cm = ApplicationProvider.getApplicationContext<Context>().getSystemService(ConnectivityManager::class.java)
        val vpn = requireNotNull(cm.activeNetwork)
        val wifi = ShadowNetwork.newInstance(123)
        val routes = CleartextRoutes.android(ApplicationProvider.getApplicationContext())
        val host = "192.0.2.12"
        val vpnCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(vpnCaps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(vpn, vpnCaps)
        val wifiCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(wifiCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(wifi, wifiCaps)
        shadowOf(cm).networkCallbacks.forEach { it.onAvailable(wifi) }
        shadowOf(cm).setLinkProperties(vpn, links("198.51.100.0/24"))
        shadowOf(cm).setLinkProperties(wifi, links("203.0.113.0/24"))
        assertNull(routes.current(host))
        // A recorder on another subnet behind the router is reached through the default route.
        shadowOf(cm).setLinkProperties(wifi, links("0.0.0.0/0"))
        assertEquals(NetworkKind.WIFI, routes.current(host)?.kind)
        shadowOf(cm).setLinkProperties(wifi, links("192.0.2.0/24"))
        val lan = requireNotNull(routes.current(host))
        assertEquals(NetworkKind.WIFI, lan.kind)
        assertTrue(lan.bindOptional)
        val saved = ServerSettings(baseUrl = "http://$host", token = "test")
        assertThrows(UntrustedNetwork::class.java) { saved.cleartextAccess(routes)!!.path() }
        val gate = saved.copy(trustedNetworks = setOf(requireNotNull(lan.fingerprint))).cleartextAccess(routes)!!
        // A physically different Wi-Fi network with identical router defaults has the same key.
        val other = ShadowNetwork.newInstance(124)
        shadowOf(cm).setNetworkCapabilities(other, wifiCaps)
        shadowOf(cm).setLinkProperties(other, links("192.0.2.0/24"))
        shadowOf(cm).networkCallbacks.forEach {
            it.onLost(wifi)
            it.onAvailable(other)
        }
        assertEquals(lan.fingerprint, gate.path().fingerprint)
        gate.path().socket().use { socket ->
            assertTrue(shadowOf(other).isSocketBound(socket))
            assertThrows(UntrustedNetwork::class.java) { socket.connect(InetSocketAddress("198.51.100.12", 80), 1) }
        }
        shadowOf(cm).setLinkProperties(vpn, links("0.0.0.0/0"))
        assertThrows(UntrustedNetwork::class.java) { gate.path() }
        val carried = requireNotNull(routes.current(host))
        assertEquals(NetworkKind.VPN, carried.kind)
        assertFalse(carried.bindOptional)
        carried.socket().use { assertTrue(shadowOf(vpn).isSocketBound(it)) }
    }

    @Test
    fun aRefusedBindFallsBackOnlyForAServerTheVpnDoesNotRoute() {
        val refuse = { _: Socket -> throw SocketException("EPERM") }
        Socket().use { socket ->
            bindRoute(socket, optional = true, bind = refuse)
            assertFalse(socket.isClosed)
            assertThrows(SocketException::class.java) { bindRoute(socket, optional = false, bind = refuse) }
        }
        var bound: Socket? = null
        Socket().use { socket ->
            bindRoute(socket, optional = true) { bound = it }
            assertEquals(socket, bound)
        }
    }

    @Test
    fun legacyAddressesAndIndependentChecksFailClosedWhileHttpsKeepsItsClient() {
        var current: HttpPath? = HttpPath("away")
        val routes = CleartextRoutes { current }
        val settings = ServerSettings(baseUrl = " nvr:5000 ", token = "saved", trustedNetworks = setOf("home"))
        val gate = requireNotNull(settings.cleartextAccess(routes))
        assertThrows(UntrustedNetwork::class.java) { gate.path() }
        current = null
        assertThrows(UntrustedNetwork::class.java) { gate.path() }
        current = HttpPath("home")
        assertFalse(gate.path().ownTunnel)
        current = HttpPath(null, ownTunnel = true)
        assertEquals(current, gate.path())
        assertNull(settings.copy(baseUrl = "HTTPS://nvr").cleartextAccess(routes))
    }
}
