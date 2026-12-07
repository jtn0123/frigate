package com.jtn.frigateviewer.tunnel

import com.jtn.frigateviewer.data.CertificateChangedException
import com.jtn.frigateviewer.data.CertificateUntrustedException
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The direct check tries each address the server's name has, as a browser would. */
class DirectRouteTest {
    private val ipv6 = InetAddress.getByName("2001:db8::5")
    private val ipv4 = InetAddress.getByName("192.0.2.5")

    @Test
    fun anAddressThatFailsIsFollowedByTheNext() {
        val tried = mutableListOf<Pair<InetAddress, Int>>()
        connectToAny(listOf(ipv6, ipv4), budgetMs = 2_000, nanoTime = { 0L }) { address, timeoutMs ->
            tried += address to timeoutMs
            if (address == ipv6) throw ConnectException("Network is unreachable")
        }
        assertEquals(listOf(ipv6, ipv4), tried.map { it.first })
        assertEquals(listOf(1_000, 2_000), tried.map { it.second })
    }

    @Test
    fun whenNoneAnswersTheLastFailureIsTold() {
        val failure = runCatching {
            connectToAny(listOf(ipv6, ipv4), budgetMs = 500, nanoTime = { 0L }) { address, _ ->
                throw SocketTimeoutException("no answer from ${address.hostAddress}")
            }
        }.exceptionOrNull()
        assertEquals("no answer from 192.0.2.5", failure?.message)
    }

    @Test
    fun theTimeLimitCoversEveryAttempt() {
        val budgets = mutableListOf<Int>()
        var nowMs = 0L
        val failure = runCatching {
            connectToAny(listOf(ipv6, ipv4, ipv4), budgetMs = 100, nanoTime = { TimeUnit.MILLISECONDS.toNanos(nowMs) }) { _, timeoutMs ->
                budgets += timeoutMs
                nowMs += timeoutMs + 60
                throw SocketTimeoutException("timed out")
            }
        }.exceptionOrNull()
        assertTrue(failure is SocketTimeoutException)
        assertEquals(listOf(33, 3), budgets)
    }

    private val wifi = NetView(WIFI, vpn = false, owner = Owner.UNKNOWN, validated = true)
    private val mobile = NetView("mobile data", vpn = false, owner = Owner.UNKNOWN, validated = true)
    private val teleport = NetView("a VPN", vpn = true, owner = Owner.UNKNOWN, validated = true)
    private val ownTunnel = NetView("a VPN", vpn = true, owner = Owner.THIS_APP, validated = true)

    @Test
    fun anotherAppsVpnIsTriedTheWayTheAppsConnectionsGo() {
        // Teleport carries the app's connections, so the check goes through it, not over Wi-Fi.
        assertEquals(ProbePlan.OtherVpn, planProbe("vpn" to teleport, mapOf("vpn" to teleport, "wifi" to wifi), ownTunnelUp = false))
        val known = teleport.copy(owner = Owner.OTHER_APP)
        assertEquals(ProbePlan.OtherVpn, planProbe("vpn" to known, mapOf("vpn" to known, "wifi" to wifi), ownTunnelUp = true))
    }

    @Test
    fun theAppsOwnTunnelIsNeverTheDirectWay() {
        val networks = mapOf("tunnel" to ownTunnel, "wifi" to wifi, "mobile" to mobile)
        assertEquals(ProbePlan.Over("wifi", WIFI), planProbe("tunnel" to ownTunnel, networks, ownTunnelUp = true))
        // A VPN Android does not say the owner of is taken to be the app's own while that runs.
        val unnamed = mapOf("tunnel" to teleport, "mobile" to mobile)
        assertEquals(ProbePlan.Over("mobile", "mobile data"), planProbe("tunnel" to teleport, unnamed, ownTunnelUp = true))
        assertEquals(ProbePlan.NoNetwork, planProbe("tunnel" to ownTunnel, mapOf("tunnel" to ownTunnel), ownTunnelUp = true))
    }

    @Test
    fun withoutAVpnTheDefaultNetworkIsTried() {
        val networks = mapOf("wifi" to wifi, "mobile" to mobile)
        assertEquals(ProbePlan.Over("mobile", "mobile data"), planProbe("mobile" to mobile, networks, ownTunnelUp = false))
        assertEquals(ProbePlan.NoNetwork, planProbe<String>(null, mapOf(), ownTunnelUp = false))
    }

    @Test
    fun underTheTunnelTheNetworkAndroidWouldPickIsTried() {
        // Wi-Fi that does not reach the internet comes after mobile data that does, as Android has it.
        val captive = wifi.copy(validated = false)
        val networks = mapOf("tunnel" to ownTunnel, "wifi" to captive, "mobile" to mobile)
        assertEquals(ProbePlan.Over("mobile", "mobile data"), planProbe("tunnel" to ownTunnel, networks, ownTunnelUp = true))
        val both = mapOf("mobile" to mobile, "wifi" to wifi)
        assertEquals(ProbePlan.Over("wifi", WIFI), planProbe<String>(null, both, ownTunnelUp = true))
    }

    @Test
    fun theAppsOwnTunnelIsNoNetworkChange() {
        val before = networkState(mapOf("wifi" to wifi))
        assertEquals(before, networkState(mapOf("wifi" to wifi, "tunnel" to ownTunnel)))
        assertFalse(before == networkState(mapOf("wifi" to wifi, "vpn" to teleport)))
        assertFalse(before == networkState(mapOf("wifi" to wifi.copy(validated = false))))
    }

    @Test
    fun aServerThatAcceptsIsReachedThatWay() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body("0.16.0").build())
            val way = ProbeWay("through another VPN", otherVpn = true, lookup = { arrayOf(InetAddress.getLoopbackAddress()) })
            val probe = runBlocking { probe("http://frigate.example.org:${server.port}/", way) }
            assertEquals(Reach.DIRECT, probe.reach)
            assertTrue(probe.otherVpn)
            assertTrue(
                probe.detail,
                probe.detail.startsWith("answered through another VPN to http port ${server.port} at a hostname ending .org in "),
            )
        }
    }

    @Test
    fun aNameThatDoesNotResolveThatWayIsNotReached() {
        val way =
            ProbeWay("over mobile data", otherVpn = false, lookup = {
                throw UnknownHostException("Unable to resolve host \"frigate.home.arpa\"")
            })
        val probe = runBlocking { probe("https://frigate.home.arpa:8971/", way) }
        assertEquals(Reach.NOT_DIRECT, probe.reach)
        assertFalse(probe.detail, "frigate.home" in probe.detail)
        assertTrue(probe.detail, probe.detail.endsWith("(UnknownHostException: Unable to resolve host \"a hostname ending .arpa\")"))
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun aServerThatNeverAnswersIsGivenUpOnInTime() = runTest {
        val way = ProbeWay("over Wi-Fi", otherVpn = false, lookup = {
            delay(5_000)
            arrayOf()
        })
        val probe = probe(
            "https://198.51.100.7:8971/",
            way,
            budgetMs = 100,
            nanoTime = { TimeUnit.MILLISECONDS.toNanos(testScheduler.currentTime) },
            io = StandardTestDispatcher(testScheduler),
        )
        assertEquals(100L, testScheduler.currentTime)
        assertEquals("not reached over Wi-Fi to https port 8971 at a public IPv4 address (…7) (no answer in 100 ms)", probe.detail)
        assertEquals(Reach.NOT_DIRECT, probe("not a url", way).reach)
    }

    @Test
    fun failureDetailSeparatesDroppedConnectionsFromCertificateProblemsWithoutLeakingHostnames() {
        assertEquals(
            "secure connection failed",
            failureDetail(SSLHandshakeException("Connection closed by peer secret.lan"), "secret.lan"),
        )
        assertEquals(
            "secure connection failed",
            failureDetail(SSLException("Read error: Connection reset by peer"), "secret.lan"),
        )
        assertEquals(
            "secure connection failed",
            failureDetail(SSLProtocolException("Unrecognized SSL message, plaintext connection?"), "secret.lan"),
        )
        val certError = SSLHandshakeException("Cert for internal.home.arpa rejected").apply {
            initCause(CertificateException("untrusted"))
        }
        assertEquals("server certificate was not trusted", failureDetail(certError, "secret.lan"))
        val pathError = SSLHandshakeException("Path for internal.home.arpa rejected").apply {
            initCause(CertPathValidatorException("Trust anchor not found"))
        }
        assertEquals("server certificate was not trusted", failureDetail(pathError, "secret.lan"))
        val pinChange = SSLHandshakeException("Pin changed for secret.lan").apply {
            initCause(CertificateChangedException("AA:BB", "CC:DD"))
        }
        assertEquals("server certificate was not trusted", failureDetail(pinChange, "secret.lan"))
        val untrustedSelfSigned = SSLHandshakeException("Self-signed cert for secret.lan").apply {
            initCause(CertificateUntrustedException("EE:FF"))
        }
        assertEquals("server certificate was not trusted", failureDetail(untrustedSelfSigned, "secret.lan"))
        assertEquals(
            "server certificate was not trusted",
            failureDetail(SSLPeerUnverifiedException("Hostname secret.lan not verified"), "secret.lan"),
        )
    }
}
