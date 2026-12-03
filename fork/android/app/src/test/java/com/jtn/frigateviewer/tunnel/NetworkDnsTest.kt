package com.jtn.frigateviewer.tunnel

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

/**
 * The VPN endpoint's uncached lookup. Robolectric has no Android 17 runtime
 * here, so the Android 17 side is checked through [dnsResolverFor].
 */
@RunWith(RobolectricTestRunner::class)
class NetworkDnsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun pick(sdk: Int) = dnsResolverFor(sdk, perContext = { "per context" }, shared = { "shared" })

    @Test
    @Config(sdk = [Build.VERSION_CODES.BAKLAVA])
    fun android16UsesTheSharedResolver() {
        assertSame(LegacyDnsResolver.get(), createDnsResolver(context))
    }

    @Test
    fun android17AndLaterMakeAResolverForTheContext() {
        assertEquals("shared", pick(Build.VERSION_CODES.Q))
        assertEquals("shared", pick(Build.VERSION_CODES.BAKLAVA))
        assertEquals("per context", pick(Build.VERSION_CODES.CINNAMON_BUN))
        assertEquals("per context", pick(Build.VERSION_CODES.CINNAMON_BUN + 1))
    }

    @Test
    fun aNumericEndpointNeedsNoLookup() = runBlocking {
        val addresses = freshAddresses(createDnsResolver(context), ShadowNetwork.newInstance(1), "192.0.2.7")
        assertArrayEquals(arrayOf(InetAddress.getByName("192.0.2.7")), addresses)
    }
}
