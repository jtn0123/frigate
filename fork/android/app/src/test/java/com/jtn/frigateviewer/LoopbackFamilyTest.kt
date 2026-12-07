package com.jtn.frigateviewer

import java.net.Inet4Address
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LoopbackFamilyTest {
    @get:Rule val serverRule = MockWebServerRule()

    @Test
    fun localhostOnlyResolvesToTheMockServerListener() {
        val server = serverRule.server
        val listener = server.socketAddress.address
        val hint = "Keep java.net.preferIPv4Stack=true in app/build.gradle.kts so localhost requests always reach MockWebServer"
        assertTrue(hint, listener is Inet4Address && listener.isLoopbackAddress)
        assertEquals(hint, listOf(listener), Dns.SYSTEM.lookup(server.url("/").host))
        assertEquals(hint, "true", System.getProperty("java.net.preferIPv4Stack"))
    }
}
