package com.jtn.frigateviewer.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities

/** What Android reports for a network: Wi-Fi unless [cellular], unmetered unless [metered], and whether it is a VPN. */
internal fun networkCapabilities(metered: Boolean, vpn: Boolean = false, cellular: Boolean = false): NetworkCapabilities {
    val capabilities = ShadowNetworkCapabilities.newInstance()
    val shadow = shadowOf(capabilities)
    shadow.addTransportType(if (cellular) NetworkCapabilities.TRANSPORT_CELLULAR else NetworkCapabilities.TRANSPORT_WIFI)
    if (vpn) shadow.addTransportType(NetworkCapabilities.TRANSPORT_VPN)
    if (!metered) shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    return capabilities
}

/** Makes [capabilities] those of Robolectric's default network, whose own have no unmetered capability. */
internal fun useDefaultNetwork(capabilities: NetworkCapabilities) {
    val connectivity = ApplicationProvider.getApplicationContext<Context>().getSystemService(ConnectivityManager::class.java)
    shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, capabilities)
}
