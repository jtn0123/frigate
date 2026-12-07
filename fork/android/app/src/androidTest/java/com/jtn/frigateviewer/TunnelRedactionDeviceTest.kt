package com.jtn.frigateviewer

import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jtn.frigateviewer.tunnel.describeHost
import com.jtn.frigateviewer.tunnel.maskAddresses
import java.util.concurrent.FutureTask
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TunnelRedactionDeviceTest {
    @Test
    fun malformedIpv6NeverReachesTheResolverOnMain() {
        val redaction = FutureTask {
            val original = StrictMode.getThreadPolicy()
            try {
                StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder(original).detectNetwork().penaltyDeathOnNetwork().build())
                describeHost("1::2::3") to maskAddresses("::::")
            } finally {
                StrictMode.setThreadPolicy(original)
            }
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync(redaction)
        assertEquals("an IPv6 address" to "::::", redaction.get())
    }
}
