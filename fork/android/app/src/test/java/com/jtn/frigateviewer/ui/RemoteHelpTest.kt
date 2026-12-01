package com.jtn.frigateviewer.ui

import android.content.Intent
import com.jtn.frigateviewer.data.AuthException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RemoteHelpTest {
    @Test
    fun installedWiFimanUsesItsFrontDoorAndAnAbsentAppUsesItsListing() {
        val installed = Intent("launch")
        assertSame(
            installed,
            wifiManIntent {
                assertEquals("com.ubnt.usurvey", it)
                installed
            },
        )
        val fallback = wifiManIntent { null }
        assertEquals(Intent.ACTION_VIEW, fallback.action)
        assertEquals("https://play.google.com/store/apps/details?id=com.ubnt.usurvey", fallback.dataString)
    }

    @Test
    fun lateTimeoutAndUnauthorizedCannotOverwriteNewRouteSuccess() = runTest {
        for (error in listOf(SocketTimeoutException(), AuthException("refused"))) {
            val waiting = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var generation = 1
            var state = "pending"
            val old = launch {
                try {
                    onCurrentRoute({ generation }) {
                        waiting.complete(Unit)
                        release.await()
                        throw error
                    }
                } catch (_: java.io.IOException) {
                    state = "failed"
                }
            }
            waiting.await()
            generation++
            state = onCurrentRoute({ generation }) { "ready" }
            release.complete(Unit)
            old.join()
            assertEquals("ready", state)
        }
    }
}
