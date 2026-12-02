package com.jtn.frigateviewer.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import android.os.Process
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.security.MessageDigest
import javax.net.SocketFactory
import okhttp3.Dns
import okhttp3.OkHttpClient

class UntrustedNetwork : ConnectException("Untrusted cleartext network")

internal class HttpPath(
    val fingerprint: String?,
    val ownTunnel: Boolean = false,
    val network: Network? = null,
    private val links: LinkProperties? = null,
) {
    fun socket(): Socket = object : Socket() {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            // A split VPN can be the default without carrying this recorder's traffic.
            if (ownTunnel && links != null) {
                val peer = (endpoint as InetSocketAddress).address
                val route = links.routes.filter { it.matches(peer) }.maxByOrNull { it.destination.prefixLength }
                if (route == null || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && route.type != RouteInfo.RTN_UNICAST)) {
                    throw UntrustedNetwork()
                }
            }
            super.connect(endpoint, timeout)
        }
    }.also { network?.bindSocket(it) }
}

class CleartextRoutes internal constructor(internal val current: () -> HttpPath?) {
    companion object {
        // No Android network information is available to standalone clients.
        internal val unavailable = CleartextRoutes { null }

        internal fun android(context: Context, legacyVpnRunning: () -> Boolean = { false }): CleartextRoutes {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            return CleartextRoutes {
                connectivity.activeNetwork?.let { network ->
                    val caps = connectivity.getNetworkCapabilities(network) ?: return@let null
                    val links = connectivity.getLinkProperties(network) ?: return@let null
                    val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    val own = vpn && if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        caps.ownerUid == Process.myUid()
                    } else {
                        legacyVpnRunning() && android.net.VpnService.prepare(context) == null
                    }
                    val transports = listOf(
                        NetworkCapabilities.TRANSPORT_WIFI,
                        NetworkCapabilities.TRANSPORT_CELLULAR,
                        NetworkCapabilities.TRANSPORT_ETHERNET,
                        NetworkCapabilities.TRANSPORT_VPN,
                    ).filter(caps::hasTransport)
                    val gateways = links.routes.mapNotNull { it.gateway?.hostAddress }.distinct().sorted()
                    val dns = links.dnsServers.mapNotNull { it.hostAddress }.sorted()
                    // Android exposes these without location permission. Identically configured LANs can match,
                    // and DHCP changes can require new consent. Only HTTPS authenticates the recorder itself.
                    val key = if (transports.isEmpty() || (gateways.isEmpty() && dns.isEmpty())) {
                        null
                    } else {
                        fingerprint(listOf(transports, gateways, dns, links.domains).joinToString("|"))
                    }
                    HttpPath(key, own, network, links)
                }
            }
        }

        private fun fingerprint(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** The same gate protects login, API calls, redirects, WebSockets, workers and isolated profile checks. */
internal class CleartextAccess(
    private val routes: CleartextRoutes,
    @Volatile var trusted: Set<String>,
    private val passwordLogin: Boolean,
    private val denied: (String) -> Unit = {},
) {
    fun path(): HttpPath {
        val path = routes.current() ?: throw UntrustedNetwork()
        if (!path.ownTunnel && path.fingerprint !in trusted) {
            path.fingerprint?.let(denied)
            throw UntrustedNetwork()
        }
        return path
    }

    private val sockets = RouteSockets(::path)
    private val dns = object : Dns {
        override fun lookup(hostname: String) = path().network?.getAllByName(hostname)?.toList() ?: Dns.SYSTEM.lookup(hostname)
    }

    fun configure(builder: OkHttpClient.Builder) {
        // Bind each new socket to the approved network. A default-network change after the cookie
        // check cannot move that connection, including a WebSocket handshake, onto another LAN.
        if (passwordLogin) builder.followRedirects(false)
        builder.proxy(Proxy.NO_PROXY).socketFactory(sockets).dns(dns)
            .addInterceptor { chain ->
                path()
                chain.proceed(chain.request())
            }
    }
}

private class RouteSockets(private val path: () -> HttpPath) : SocketFactory() {
    override fun createSocket() = path().socket()
    override fun createSocket(host: String, port: Int) = connected(InetSocketAddress(host, port))
    override fun createSocket(host: InetAddress, port: Int) = connected(InetSocketAddress(host, port))
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
        connected(InetSocketAddress(host, port), InetSocketAddress(local, localPort))
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
        connected(InetSocketAddress(host, port), InetSocketAddress(local, localPort))

    private fun connected(peer: InetSocketAddress, local: InetSocketAddress? = null) = createSocket().apply {
        if (local != null) bind(local)
        connect(peer)
    }
}

internal fun ServerSettings.cleartextAccess(
    routes: CleartextRoutes,
    passwordLogin: Boolean = false,
    denied: (String) -> Unit = {},
): CleartextAccess? = if (FrigateApi.normalizeBaseUrl(baseUrl).startsWith("http://") && (passwordLogin || token.isNotEmpty())) {
    CleartextAccess(routes, trustedNetworks, passwordLogin, denied)
} else {
    null
}
