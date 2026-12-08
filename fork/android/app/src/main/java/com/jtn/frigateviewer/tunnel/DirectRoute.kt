package com.jtn.frigateviewer.tunnel

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Process
import com.jtn.frigateviewer.data.isCertificateProblem
import com.wireguard.config.Config
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Tries [addresses] in turn until [connect] succeeds, all within [budgetMs].
 * Each gets an equal share of the time left, so an address that never answers
 * (often an IPv6 one) does not use up the time the others need. Throws the
 * last failure when none connects.
 */
internal inline fun connectToAny(
    addresses: List<InetAddress>,
    budgetMs: Int,
    nanoTime: () -> Long = System::nanoTime,
    connect: (InetAddress, timeoutMs: Int) -> Unit,
) {
    val deadline = nanoTime() + budgetMs * NANOS_PER_MS
    var failure: IOException = UnknownHostException("No address found")
    for ((index, address) in addresses.withIndex()) {
        val leftMs = (deadline - nanoTime()) / NANOS_PER_MS
        if (leftMs <= 0) break
        try {
            connect(address, (leftMs / (addresses.size - index)).toInt().coerceAtLeast(1))
            return
        } catch (e: IOException) {
            failure = e
        }
    }
    throw failure
}

private const val NANOS_PER_MS = 1_000_000L

/**
 * What [e] says went wrong reaching [host], for the log: the host's name is
 * cut to its ending, as an address is to its kind, since a lookup failure
 * quotes the whole name.
 */
internal fun failureDetail(e: IOException, host: String): String {
    // TLS exceptions can quote SANs and the subject of a different certificate.
    if (e is SSLException) {
        return if (e.isCertificateProblem()) "server certificate was not trusted" else "secure connection failed"
    }
    val message = e.message.orEmpty().let { if (host.isEmpty()) it else it.replace(host, maskHost(host), ignoreCase = true) }
    return "${e::class.simpleName}: ${maskAddresses(message)}"
}

/** Whether the server answers without the tunnel, as it does on the home network. */
enum class Reach { DIRECT, ORIGIN_ERROR, NOT_DIRECT, NO_NETWORK }

/**
 * A direct check's result, with what happened in words for the tunnel log.
 * [otherVpn]: the way tried was another app's VPN, such as UniFi Teleport,
 * Tailscale or the WireGuard app, which carries this app's connections while
 * it is on.
 */
data class Probe(val reach: Reach, val detail: String, val otherVpn: Boolean = false, val answer: OriginAnswer = OriginAnswer.UNREACHED)

/** Plain wording for on-screen Connection log lines; raw [Probe.detail] stays in copied/shared reports. */
internal fun Probe.screenDetail(): String = when {
    detail.startsWith("origin answered ") -> "Frigate answered with an error"
    " (route probe failed (" in detail -> detail.substringBefore(" (route probe failed (") + " (check failed)"
    else -> detail
}

internal fun Probe.reportNote(extra: String): String =
    if (screenDetail() == detail) extra else "$detail; $extra"

/** Snapshot of the network outside the app's own tunnel. */
data class RouteNetwork(val hasNetwork: Boolean, val otherVpn: Boolean)

/** Checks the way to the server that does not go through the app's own tunnel. */
interface DirectRoute {
    /** [ownTunnelUp]: the app's tunnel runs, so a VPN that does not say whose it is, is taken to be it. */
    suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String? = null): Probe

    suspend fun throughTunnel(target: ProbeTarget): Probe

    fun networkKey(ownTunnelUp: Boolean): Any?

    suspend fun endpoints(config: Config, preferIpv6: Boolean): Config

    /**
     * Whether another app's VPN carries this app's connections now. It is
     * read from the network, never by asking Android for the VPN permission,
     * since asking hands the VPN to this app and turns the other one off.
     */
    fun otherVpnOn(ownTunnelUp: Boolean): Boolean

    /** Current network availability and other-VPN state outside the app's own tunnel. */
    fun networkState(ownTunnelUp: Boolean): RouteNetwork = RouteNetwork(hasNetwork = true, otherVpn = otherVpnOn(ownTunnelUp))

    /** Calls [onChange] as networks, VPNs included, come and go until the result is closed. */
    fun watch(ownTunnelUp: () -> Boolean = { false }, onChange: () -> Unit): AutoCloseable
}

/** Whose VPN a network is, as far as Android says: it tells only the app that runs one. */
internal enum class Owner { THIS_APP, OTHER_APP, UNKNOWN }

/** What the direct check needs to know about a network. */
internal data class NetView(val kind: String, val vpn: Boolean, val owner: Owner, val validated: Boolean) {
    /** The app's own tunnel. One whose owner is not given is taken to be it while that runs, since Android runs one VPN. */
    fun ownTunnel(ownTunnelUp: Boolean) = vpn && (owner == Owner.THIS_APP || (owner == Owner.UNKNOWN && ownTunnelUp))
}

/** How the direct check tries the server. */
internal sealed interface ProbePlan<out N> {
    /** The way the app's connections go now, through another app's VPN. */
    data object OtherVpn : ProbePlan<Nothing>

    /** Over [network], the default one or, with the app's tunnel up, the one under it. */
    data class Over<N>(val network: N, val kind: String) : ProbePlan<N>

    data object NoNetwork : ProbePlan<Nothing>
}

/**
 * Where to try the server so the answer is the one the app's own connections
 * would get without its tunnel. They go over [default], Android's choice for
 * this app: another app's VPN while one is on, else Wi-Fi or mobile data. When
 * that is the app's own tunnel, the best of [networks] that is not a VPN
 * stands in, as Android would pick it: one that reaches the internet, Wi-Fi or
 * Ethernet before mobile data.
 */
internal fun <N> planProbe(default: Pair<N, NetView>?, networks: Map<N, NetView>, ownTunnelUp: Boolean): ProbePlan<N> {
    if (default != null && !default.second.ownTunnel(ownTunnelUp)) {
        val (network, view) = default
        return if (view.vpn) ProbePlan.OtherVpn else ProbePlan.Over(network, view.kind)
    }
    val best = networks.entries.filter { !it.value.vpn }.maxWithOrNull(
        compareBy<Map.Entry<N, NetView>> { it.value.validated }.thenBy { it.value.kind == WIFI || it.value.kind == ETHERNET },
    ) ?: return ProbePlan.NoNetwork
    return ProbePlan.Over(best.key, best.value.kind)
}

/**
 * The networks as far as a change matters to the direct check: which there
 * are, what each is and whether it reaches the internet. The app's own tunnel
 * is left out, so it coming up or down is not news, and so are the many
 * updates that change nothing here, such as signal strength.
 */
internal fun <N> networkState(networks: Map<N, NetView>): Set<Pair<N, NetView>> =
    networks.filterValues { !(it.vpn && it.owner == Owner.THIS_APP) }.map { it.key to it.value }.toSet()

/** The way a probe goes: how to look a name up and open a socket on it. */
internal class ProbeWay(
    val description: String,
    val otherVpn: Boolean,
    val lookup: suspend (String) -> Array<InetAddress>,
    val sockets: SocketFactory = SocketFactory.getDefault(),
)

/**
 * Connects to [baseUrl]'s host and port over [way], within [budgetMs]. The
 * name is looked up that way too, so a name only the home router knows
 * resolves at home, or through a VPN to home.
 */
internal suspend fun probe(
    baseUrl: String,
    way: ProbeWay,
    budgetMs: Int = PROBE_MS,
    fingerprint: String? = null,
    nanoTime: () -> Long = System::nanoTime,
    io: CoroutineDispatcher = Dispatchers.IO,
): Probe {
    val url = baseUrl.toHttpUrlOrNull() ?: return Probe(Reach.NOT_DIRECT, "the server address cannot be read")
    val via = "${way.description} to ${url.scheme} port ${url.port} at ${describeHost(url.host)}"
    val started = nanoTime()
    var answer = OriginAnswer.UNREACHED
    var originProblem: String? = null
    val failure = withTimeoutOrNull(budgetMs.toLong()) {
        kotlinx.coroutines.withContext(io) {
            try {
                val addresses = way.lookup(url.host).toList()
                connectToAny(addresses, budgetMs, nanoTime) { address, timeoutMs ->
                    try {
                        answer = requestVersion(url, fingerprint, address, way.sockets, timeoutMs)
                    } catch (e: OriginProblem) {
                        // Keep this evidence even if another DNS address uses the rest of the deadline.
                        originProblem = e.message
                        throw e
                    }
                }
                ""
            } catch (e: IOException) {
                failureDetail(e, url.host)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (expectedFailure: Exception) {
                // Network and TLS providers can also fail outside the IOException hierarchy.
                // Their messages can contain private hostnames or certificate details.
                "route probe failed (${expectedFailure::class.simpleName})"
            }
        }
    } ?: "no answer in $budgetMs ms"
    val ms = (nanoTime() - started) / NANOS_PER_MS
    return if (failure.isEmpty()) {
        Probe(Reach.DIRECT, "answered $via in $ms ms", way.otherVpn, answer)
    } else if (originProblem != null) {
        Probe(Reach.ORIGIN_ERROR, "origin answered $via ($originProblem)", way.otherVpn)
    } else {
        Probe(Reach.NOT_DIRECT, "not reached $via ($failure)", way.otherVpn)
    }
}

internal const val PROBE_MS = 2_500
private const val VPN_PUBLISH_POLL_MS = 50L
private const val TUNNEL_PROBE_MS = 15_000
internal const val WIFI = "Wi-Fi"
internal const val ETHERNET = "Ethernet"

/**
 * Connects to the server the way the app's own connections go without its
 * tunnel. A fresh version request checks the configured origin and its saved TLS trust.
 */
class AndroidDirectRoute(context: Context) : DirectRoute {
    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val resolver by lazy { createDnsResolver(context.applicationContext) }
    private val myUid = Process.myUid()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var physicalDefault: Network? = null
    private var physicalChanged: (() -> Unit)? = null

    /** Every network, VPNs included, and what each carries. */
    private val networks = ConcurrentHashMap<Network, NetworkCapabilities>()
    private val tracking = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            networks[network] = capabilities
        }

        override fun onLost(network: Network) {
            networks.remove(network)
        }
    }

    init {
        connectivity.registerNetworkCallback(anyNetwork(), tracking, handler)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val physical = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            connectivity.registerBestMatchingNetworkCallback(
                physical,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        physicalDefault = network
                        physicalChanged?.invoke()
                    }

                    override fun onLost(network: Network) {
                        if (physicalDefault == network) physicalDefault = null
                        physicalChanged?.invoke()
                    }
                },
                handler,
            )
        }
    }

    override suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String?): Probe {
        val way = when (val plan = plan(ownTunnelUp)) {
            ProbePlan.NoNetwork -> return Probe(Reach.NO_NETWORK, "no network other than the tunnel")
            ProbePlan.OtherVpn -> ProbeWay("through another VPN", true, { networkAddresses(null, it) })
            is ProbePlan.Over -> plan.network.way("over ${plan.kind}")
        }
        return probe(baseUrl, way, fingerprint = fingerprint)
    }

    override suspend fun throughTunnel(target: ProbeTarget): Probe {
        // GoBackend can return before Android publishes the per-app VPN as this UID's default.
        val vpn = withTimeoutOrNull(PROBE_MS.toLong()) {
            var current = ownVpn()
            while (current == null) {
                kotlinx.coroutines.delay(VPN_PUBLISH_POLL_MS)
                current = ownVpn()
            }
            current
        } ?: return Probe(Reach.NOT_DIRECT, "VPN route was not available")
        return probe(target.baseUrl, vpn.way("through the app VPN"), TUNNEL_PROBE_MS, target.fingerprint)
    }

    private fun ownVpn() = connectivity.activeNetwork?.takeIf { network ->
        connectivity.getNetworkCapabilities(network)?.let { view(it).ownTunnel(true) } == true
    }

    override fun networkKey(ownTunnelUp: Boolean): Any? = when (val plan = plan(ownTunnelUp)) {
        is ProbePlan.Over -> plan.network to connectivity.getLinkProperties(plan.network)?.dnsServers
        else -> null
    }

    override suspend fun endpoints(config: Config, preferIpv6: Boolean): Config {
        val physical = (plan(true) as? ProbePlan.Over)?.network
            ?: physicalDefault
            ?: (planProbe(null, networks.mapValues { view(it.value) }, true) as? ProbePlan.Over)?.network
            ?: throw UnknownHostException("No underlying network")
        return withTimeoutOrNull(PROBE_MS.toLong()) {
            resolvePeers(config, preferIpv6) { host -> freshAddresses(resolver, physical, host) }
        } ?: throw UnknownHostException("VPN endpoint lookup timed out")
    }

    override fun otherVpnOn(ownTunnelUp: Boolean): Boolean = plan(ownTunnelUp) == ProbePlan.OtherVpn

    override fun networkState(ownTunnelUp: Boolean): RouteNetwork = when (plan(ownTunnelUp)) {
        ProbePlan.NoNetwork -> RouteNetwork(hasNetwork = false, otherVpn = false)
        ProbePlan.OtherVpn -> RouteNetwork(hasNetwork = true, otherVpn = true)
        is ProbePlan.Over -> RouteNetwork(hasNetwork = true, otherVpn = false)
    }

    private fun plan(ownTunnelUp: Boolean): ProbePlan<Network> {
        val default = connectivity.activeNetwork?.let { network ->
            connectivity.getNetworkCapabilities(network)?.let { network to view(it) }
        }
        val under = physicalDefault?.let { network -> networks[network]?.let { network to view(it) } }
        val candidate = if (default?.second?.ownTunnel(ownTunnelUp) == true) under else default
        return planProbe(candidate, networks.mapValues { view(it.value) }, ownTunnelUp)
    }

    private fun view(caps: NetworkCapabilities) = NetView(
        kind = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "a VPN"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            else -> "another network"
        },
        vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
        owner = owner(caps),
        validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
    )

    /**
     * Whose VPN [caps] is. Android 11 and later tell the app that runs one;
     * Android 10 does not, so there the tunnel's own state tells (see [NetView.ownTunnel]).
     */
    private fun owner(caps: NetworkCapabilities): Owner = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> Owner.UNKNOWN
        caps.ownerUid == myUid -> Owner.THIS_APP
        caps.ownerUid == Process.INVALID_UID -> Owner.UNKNOWN
        else -> Owner.OTHER_APP
    }

    override fun watch(ownTunnelUp: () -> Boolean, onChange: () -> Unit): AutoCloseable {
        val owned = mutableSetOf<Network>()
        val seen = networks.mapValues { view(it.value) }.toMutableMap()
        var default = connectivity.activeNetwork
        default?.let { network -> connectivity.getNetworkCapabilities(network)?.let { seen[network] = view(it) } }
        val dns = seen.keys.associateWith { connectivity.getLinkProperties(it)?.dnsServers.orEmpty() }.toMutableMap()
        fun state(): Any {
            val own = ownTunnelUp()
            owned += seen.filterValues { it.ownTunnel(own) }.keys
            val direct = networkState(seen.filterKeys { it !in owned }).toMap()
            // The two callbacks can report loss in either order. A vanished VPN handle may
            // still be the last published default while its physical network stays healthy.
            val underlying = physicalDefault ?: (planProbe(null, direct, own) as? ProbePlan.Over)?.network
            val selected = default?.takeIf { it in direct } ?: underlying
            return Triple(selected, direct, dns.filterKeys { it in direct && dns[it].orEmpty().isNotEmpty() })
        }
        var last = state()
        fun changed() {
            val now = state()
            if (now != last) {
                last = now
                onChange()
            }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                seen[network] = view(capabilities)
                changed()
            }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                dns[network] = linkProperties.dnsServers
                changed()
            }
            override fun onLost(network: Network) {
                seen.remove(network)
                owned.remove(network)
                dns.remove(network)
                changed()
            }
        }
        val defaultCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Wait for capabilities before treating an unpublished VPN as a new physical default.
                default = network
                if (network in seen) changed()
            }
            override fun onLost(network: Network) {
                if (network == default) default = null
                changed()
            }
        }
        physicalChanged = ::changed
        connectivity.registerNetworkCallback(anyNetwork(), callback, handler)
        connectivity.registerDefaultNetworkCallback(defaultCallback, handler)
        return AutoCloseable {
            physicalChanged = null
            connectivity.unregisterNetworkCallback(callback)
            connectivity.unregisterNetworkCallback(defaultCallback)
        }
    }
}

/** Every network, VPNs too: a request leaves VPNs out unless told otherwise. */
private fun anyNetwork() = NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()

private fun Network.way(description: String) = ProbeWay(description, false, { networkAddresses(this, it) }, socketFactory)
