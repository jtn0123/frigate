package com.jtn.frigateviewer.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo
import android.os.Build
import android.os.Process
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

class UntrustedNetwork : ConnectException("Untrusted cleartext network")

enum class NetworkKind { WIFI, MOBILE, ETHERNET, VPN }

private fun LinkProperties.routeTo(address: InetAddress): RouteInfo? =
    routes.filter { it.matches(address) }.maxByOrNull { it.destination.prefixLength }?.takeIf {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || it.type == RouteInfo.RTN_UNICAST
    }

internal class HttpPath(
    val fingerprint: String?,
    val ownTunnel: Boolean = false,
    val network: Network? = null,
    val kind: NetworkKind = NetworkKind.WIFI,
    private val permits: (InetAddress) -> Boolean = { true },
) {
    fun socket(): Socket = object : Socket() {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            if (!permits((endpoint as InetSocketAddress).address)) throw UntrustedNetwork()
            super.connect(endpoint, timeout)
        }
    }.also { network?.bindSocket(it) }
}

class CleartextRoutes internal constructor(internal val current: (String) -> HttpPath?) {
    companion object {
        internal val unavailable = CleartextRoutes { null }

        internal fun android(context: Context, legacyVpnRunning: () -> Boolean = { false }): CleartextRoutes {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val physical = ConcurrentHashMap.newKeySet<Network>()
            connectivity.registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        physical.add(network)
                    }

                    override fun onLost(network: Network) {
                        physical.remove(network)
                    }
                },
            )
            return CleartextRoutes { host ->
                val active = connectivity.activeNetwork ?: return@CleartextRoutes null
                val caps = connectivity.getNetworkCapabilities(active) ?: return@CleartextRoutes null
                val links = connectivity.getLinkProperties(active) ?: return@CleartextRoutes null
                val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val own = vpn && if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    caps.ownerUid == Process.myUid()
                } else {
                    legacyVpnRunning() && android.net.VpnService.prepare(context) == null
                }
                when {
                    !vpn -> path(active, caps, links)
                    own || active.addresses(host).any { links.routeTo(it) != null } ->
                        path(active, caps, links, own) { links.routeTo(it) != null }
                    else -> physical.firstNotNullOfOrNull { network ->
                        directPath(connectivity, network, host, links)
                    }
                }
            }
        }

        private fun Network.addresses(host: String): List<InetAddress> = if (InetAddresses.isNumericAddress(host)) {
            listOf(InetAddresses.parseNumericAddress(host))
        } else {
            try {
                getAllByName(host).toList()
            } catch (_: UnknownHostException) {
                emptyList()
            }
        }

        private fun directPath(cm: ConnectivityManager, network: Network, host: String, vpn: LinkProperties): HttpPath? {
            val caps = cm.getNetworkCapabilities(network)?.takeUnless { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } ?: return null
            val links = cm.getLinkProperties(network) ?: return null
            val direct = { peer: InetAddress ->
                vpn.routeTo(peer) == null && links.routeTo(peer)?.let { !it.isDefaultRoute && !it.hasGateway() } == true
            }
            return if (network.addresses(host).any(direct)) path(network, caps, links, permits = direct) else null
        }

        private fun path(
            network: Network,
            caps: NetworkCapabilities,
            links: LinkProperties,
            own: Boolean = false,
            permits: (InetAddress) -> Boolean = { true },
        ): HttpPath {
            val transports = listOf(
                NetworkCapabilities.TRANSPORT_WIFI,
                NetworkCapabilities.TRANSPORT_CELLULAR,
                NetworkCapabilities.TRANSPORT_ETHERNET,
                NetworkCapabilities.TRANSPORT_VPN,
            ).filter(caps::hasTransport)
            val gateways = links.routes.mapNotNull { it.gateway?.hostAddress }.distinct().sorted()
            val dns = links.dnsServers.mapNotNull { it.hostAddress }.sorted()
            val key = if (transports.isEmpty() || (gateways.isEmpty() && dns.isEmpty())) {
                null
            } else {
                fingerprint(listOf(transports, gateways, dns, links.domains).joinToString("|"))
            }
            val kind = when {
                NetworkCapabilities.TRANSPORT_VPN in transports -> NetworkKind.VPN
                NetworkCapabilities.TRANSPORT_ETHERNET in transports -> NetworkKind.ETHERNET
                NetworkCapabilities.TRANSPORT_CELLULAR in transports -> NetworkKind.MOBILE
                else -> NetworkKind.WIFI
            }
            return HttpPath(key, own, network, kind, permits)
        }

        private fun fingerprint(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** The same gate protects login, API calls, redirects, WebSockets, workers and isolated profile checks. */
internal class CleartextAccess(
    private val routes: CleartextRoutes,
    private val host: String,
    @Volatile var trusted: Set<String>,
    private val passwordLogin: Boolean,
    private val denied: (String) -> Unit = {},
) {
    fun path(): HttpPath {
        val path = routes.current(host) ?: throw UntrustedNetwork()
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
                val response = chain.proceed(chain.request())
                try {
                    path()
                    response
                } catch (denied: UntrustedNetwork) {
                    response.close()
                    throw denied
                }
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
    CleartextAccess(routes, FrigateApi.normalizeBaseUrl(baseUrl).toHttpUrl().host, trustedNetworks, passwordLogin, denied)
} else {
    null
}
