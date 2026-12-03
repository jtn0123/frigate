package com.jtn.frigateviewer.ui

import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.tunnel.TunnelStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SnapshotIntervalsTest {
    @get:Rule val compose = createComposeRule()

    private val connectivity = ApplicationProvider.getApplicationContext<Context>().getSystemService(ConnectivityManager::class.java)

    private fun SnapshotIntervals.all() = listOf(tile, grid, detail)

    @Test
    fun directPollingKeepsTheOriginalIntervals() {
        assertEquals(listOf(5_000L, 2_000L, 1_000L), SnapshotIntervals.DIRECT.all())
        assertEquals(listOf(15_000L, 15_000L, 3_000L), SnapshotIntervals.LIMITED.all())
        assertEquals(SnapshotIntervals.DIRECT, snapshotIntervals(metered = false, vpn = false, route = TunnelStatus.Home))
    }

    @Test
    fun eitherMeteringOrARemoteRouteSlowsPolling() {
        val routes = listOf(
            null,
            TunnelStatus.NotSetUp,
            TunnelStatus.Off,
            TunnelStatus.Checking,
            TunnelStatus.Home,
            TunnelStatus.OtherVpn,
            TunnelStatus.Connected,
        )
        for (metered in listOf(false, true)) {
            for (vpn in listOf(false, true)) {
                for (route in routes) {
                    val remote = vpn || route == TunnelStatus.OtherVpn || route == TunnelStatus.Connected
                    val expected = if (metered || remote) SnapshotIntervals.LIMITED else SnapshotIntervals.DIRECT
                    assertEquals("metered=$metered vpn=$vpn route=$route", expected, snapshotIntervals(metered, vpn, route))
                }
            }
        }
    }

    @Test
    fun theNetworkDecidesWhetherItIsMeteredOrAVpn() {
        assertEquals(SnapshotIntervals.DIRECT, snapshotIntervals(networkCapabilities(metered = false), null))
        assertEquals(SnapshotIntervals.LIMITED, snapshotIntervals(networkCapabilities(metered = true), null))
        assertEquals(SnapshotIntervals.LIMITED, snapshotIntervals(networkCapabilities(metered = true, cellular = true), null))
        assertEquals(SnapshotIntervals.LIMITED, snapshotIntervals(networkCapabilities(metered = false, vpn = true), null))
        assertEquals("No network is not taken as unmetered", SnapshotIntervals.LIMITED, snapshotIntervals(null, null))
    }

    @Test
    fun theViewerFollowsTheDefaultNetworkAndItsRoute() {
        val home = networkCapabilities(metered = false)
        useDefaultNetwork(home)
        var route by mutableStateOf<TunnelStatus?>(TunnelStatus.Home)
        var shown by mutableStateOf(true)
        var intervals: SnapshotIntervals? = null
        compose.setContent {
            if (shown) intervals = rememberSnapshotIntervals(route)
        }
        compose.runOnIdle { assertEquals(SnapshotIntervals.DIRECT, intervals) }
        val network = checkNotNull(connectivity.activeNetwork)
        val callbacks = shadowOf(connectivity).networkCallbacks
        assertEquals("One callback for the whole viewer", 1, callbacks.size)

        // The same Wi-Fi network marked metered in Android's settings.
        compose.runOnIdle { callbacks.single().onCapabilitiesChanged(network, networkCapabilities(metered = true)) }
        compose.runOnIdle { assertEquals(SnapshotIntervals.LIMITED, intervals) }
        compose.runOnIdle { callbacks.single().onCapabilitiesChanged(network, home) }
        compose.runOnIdle { assertEquals(SnapshotIntervals.DIRECT, intervals) }

        compose.runOnIdle { route = TunnelStatus.Connected }
        compose.runOnIdle { assertEquals("Through the app's tunnel", SnapshotIntervals.LIMITED, intervals) }
        compose.runOnIdle { route = TunnelStatus.Home }
        compose.runOnIdle { assertEquals(SnapshotIntervals.DIRECT, intervals) }

        compose.runOnIdle { callbacks.single().onLost(network) }
        compose.runOnIdle { assertEquals(SnapshotIntervals.LIMITED, intervals) }

        compose.runOnIdle { shown = false }
        compose.runOnIdle { assertTrue("Left, it stops listening", shadowOf(connectivity).networkCallbacks.isEmpty()) }
    }
}
