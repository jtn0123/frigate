package com.jtn.frigateviewer.tunnel

import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.ui.testSettingsStore
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Android reports network changes on a thread of its own; the tunnel's state is only touched on its scope. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class NetworkChangeTest {
    @get:Rule val temp = TemporaryFolder()

    private val backend = FakeBackend()
    private val route = FakeRoute(Reach.NOT_DIRECT)

    @Test
    fun dnsHandoffKeepsHealthyPeerAndRetriesDeadAddressOnOtherFamilyOnce() = runTest {
        val store = testSettingsStore(File(temp.root, "dns.preferences_pb"), backgroundScope, StandardTestDispatcher(testScheduler))
        store.save(ServerSettings(baseUrl = "https://nvr.example/"))
        store.saveTunnel(TunnelSettings(tunnelFile(), "remote", true))
        val first = java.net.InetAddress.getByName("192.0.2.1")
        val rotated = java.net.InetAddress.getByName("192.0.2.2")
        val ipv6 = java.net.InetAddress.getByName("2001:db8::1")
        var answers = arrayOf(first)
        val lookups = mutableListOf<String>()
        route.resolve = { config, alternate ->
            resolvePeers(config, alternate) {
                lookups += it
                answers
            }
        }
        var deadV4 = false
        route.packet = {
            val endpoint = backend.ups.last().peers.single().endpoint.get()
            if (deadV4 && ':' !in endpoint.host) OriginAnswer.UNREACHED else OriginAnswer.VERSION
        }
        val remote = RemoteAccess(backgroundScope, store, backend, route, "test.app").also {
            it.start()
            it.foreground()
        }
        advanceUntil { remote.status == TunnelStatus.Connected }
        val before = remote.readyGeneration
        route.onChange!!()
        advanceUntil { remote.readyGeneration > before }
        assertEquals(1, backend.ups.size)
        answers = arrayOf(rotated, ipv6)
        deadV4 = true
        repeat(3) { route.onChange!!() }
        advanceUntil { backend.ups.size == 2 && remote.status == TunnelStatus.Connected }
        assertEquals(ipv6, java.net.InetAddress.getByName(backend.ups.last().peers.single().endpoint.get().host))
        assertEquals(listOf("vpn.example.com", "vpn.example.com"), lookups)
        elapse(90_000)
        assertEquals(2, backend.ups.size)

        // A subsequent DDNS rotation has a single, new A record.
        answers = arrayOf(rotated)
        var validated = false
        route.packet = {
            validated = backend.ups.last().peers.single().endpoint.get().host == rotated.hostAddress
            if (validated) OriginAnswer.VERSION else OriginAnswer.UNREACHED
        }
        route.onChange!!()
        advanceUntil { validated && remote.status == TunnelStatus.Connected }
        assertEquals(3, backend.ups.size)
    }

    @Test
    fun aNetworkChangeOnAndroidsThreadIsHandedToTheScope() = runTest {
        val store = testSettingsStore(File(temp.root, "server.preferences_pb"), backgroundScope, StandardTestDispatcher(testScheduler))
        store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/"))
        store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
        val clock = { testScheduler.currentTime }
        val log = TunnelLog(clock = clock)
        val remote = RemoteAccess(backgroundScope, store, backend, route, "com.jtn.frigateviewer", log = log, clock = clock)
            .also { it.start() }
        remote.foreground()
        advanceUntil { remote.status == TunnelStatus.Connected }
        val checks = route.checkedWithTunnel.size

        // ConnectivityManager calls back on a thread of its own.
        Thread { route.onChange!!() }.apply {
            start()
            join()
        }

        assertFalse("Nothing ran on Android's thread", remote.log.entries.any { it.text == "Networks changed" })
        assertEquals(checks, route.checkedWithTunnel.size)
        runCurrent()
        assertTrue(remote.log.entries.any { it.text == "Networks changed" })
        advanceUntil { route.checkedWithTunnel.size > checks }

        // The check it started is the one the background close cancels, so the close is not held up.
        remote.background()
        advanceUntil { backend.downs.get() == 1 }
    }
}
