package com.jtn.frigateviewer.ui

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import com.jtn.frigateviewer.tunnel.TunnelStatus

/**
 * How often, in milliseconds, camera pictures refresh: the camera list's
 * tiles, the live grid's pictures, and a camera's own picture when it has no
 * live video. Every refresh downloads a new picture, so they slow down on
 * mobile data and away from home.
 */
internal enum class SnapshotIntervals(val tile: Long, val grid: Long, val detail: Long) {
    /** An unmetered network on which the server answers directly. */
    DIRECT(tile = 5_000, grid = 2_000, detail = 1_000),

    /** A metered network, or a route through the app's tunnel or another VPN. */
    LIMITED(tile = 15_000, grid = 15_000, detail = 3_000),
}

internal val LocalSnapshotIntervals = staticCompositionLocalOf { SnapshotIntervals.DIRECT }

/**
 * The intervals for the viewer's [route] to the server and its default
 * network. [vpn] counts a VPN even when [route] does not name one, as when
 * the app's own tunnel is not set up.
 */
internal fun snapshotIntervals(metered: Boolean, vpn: Boolean, route: TunnelStatus?): SnapshotIntervals {
    val remote = vpn || route == TunnelStatus.Connected || route == TunnelStatus.OtherVpn
    return if (metered || remote) SnapshotIntervals.LIMITED else SnapshotIntervals.DIRECT
}

/** No known network counts as metered, so pictures do not speed up before one is seen. */
internal fun snapshotIntervals(network: NetworkCapabilities?, route: TunnelStatus?): SnapshotIntervals = snapshotIntervals(
    metered = network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true,
    vpn = network?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
    route = route,
)

/**
 * The intervals for [route] and the default network, followed once for the
 * whole viewer while it is started, including a Wi-Fi network marked metered.
 */
@Composable
internal fun rememberSnapshotIntervals(route: TunnelStatus?): SnapshotIntervals {
    val connectivity = checkNotNull(LocalContext.current.getSystemService(ConnectivityManager::class.java))
    var network by remember(connectivity) { mutableStateOf(connectivity.defaultCapabilities()) }
    LifecycleStartEffect(connectivity) {
        // Read again, since the network may have changed while the viewer was stopped.
        network = connectivity.defaultCapabilities()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(changed: Network, capabilities: NetworkCapabilities) {
                network = capabilities
            }

            override fun onLost(lost: Network) {
                network = null
            }
        }
        connectivity.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        onStopOrDispose { connectivity.unregisterNetworkCallback(callback) }
    }
    return snapshotIntervals(network, route)
}

private fun ConnectivityManager.defaultCapabilities(): NetworkCapabilities? = getNetworkCapabilities(activeNetwork)
