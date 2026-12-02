package com.jtn.frigateviewer.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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
        val key = requireNotNull(routes.current()?.fingerprint)
        links("home", "192.0.2.54", "192.0.2.53")
        assertEquals(key, routes.current()?.fingerprint)
        links("away", "192.0.2.54", "192.0.2.53")
        assertNotEquals(key, routes.current()?.fingerprint)
        links("home", "192.0.2.53")
        assertNotEquals(key, routes.current()?.fingerprint)
        links("home", "192.0.2.53", "192.0.2.54")
        transport(NetworkCapabilities.TRANSPORT_ETHERNET)
        assertNotEquals(key, routes.current()?.fingerprint)
        links("")
        assertNull(routes.current()?.fingerprint)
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
