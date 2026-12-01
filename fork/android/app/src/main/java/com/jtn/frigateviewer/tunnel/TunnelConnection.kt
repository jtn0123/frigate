package com.jtn.frigateviewer.tunnel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.wireguard.config.Config
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns backend setup, traffic measurement and the bounded recovery of a running peer. */
internal class TunnelConnection(
    private val backend: TunnelBackend,
    private val route: DirectRoute,
    private val packageName: String,
    private val log: TunnelLog,
    private val clock: () -> Long,
    private val handshakeMs: Long,
    private val reportMs: Long,
) {
    @Volatile var starting = false
        private set
    var config: String? by mutableStateOf(null)
        private set
    var stats by mutableStateOf<TunnelStats?>(null)
        private set
    var gaveUp = false
        private set
    private var started: Long? = null
    private var answered = false

    private var endpoints = emptyList<String>()
    private var lastWorkingProfile: String? = null
    private var lastWorkedOnIpv6 = false

    @Volatile private var restarting = false

    @Volatile private var restartSettlesAt = Long.MIN_VALUE

    val withinRestart get() = restarting || clock() < restartSettlesAt

    fun stopped() {
        config = null
        endpoints = emptyList()
        stats = null
        resetWait()
    }

    fun resetWait() {
        answered = false
        gaveUp = false
        started = null
    }

    suspend fun refresh(): TunnelStats? = (if (config != null) backend.stats() else null).also { stats = it }

    suspend fun close(reason: String) {
        if (config == null) return
        log.add("Closing the tunnel: $reason")
        withContext(NonCancellable) {
            val replacing = restarting
            restarting = true
            try {
                backend.down()
                stopped()
            } finally {
                restartSettlesAt = clock() + SERVICE_SETTLE_MS
                restarting = replacing
            }
        }
    }

    suspend fun start(text: String, mayStart: () -> Boolean) {
        if (config != text) setup(text, otherFamily = false, mayStart)
    }

    /** Always re-resolve the preferred family first. Skip an alternate that resolves to the same endpoints. */
    suspend fun setup(text: String, otherFamily: Boolean, mayStart: () -> Boolean, skipUnchanged: Boolean = otherFamily): Boolean {
        val preferIpv6 = (lastWorkingProfile == text && lastWorkedOnIpv6) != otherFamily
        val resolved = resolved(text, preferIpv6)
        val hosts = resolved.peers.map { it.endpoint.get().host }
        if (skipUnchanged && hosts == endpoints) return false
        log.add("Endpoint family: ${hosts.map(::endpointFamily).distinct().joinToString()}")
        if (!mayStart()) throw TakeoverPrevented()
        restarting = config != null || withinRestart
        try {
            close("validating a fresh VPN endpoint")
            val settleUntil = restartSettlesAt
            if (clock() < settleUntil) delay(settleUntil - clock())
            if (!mayStart()) throw TakeoverPrevented()
            withContext(NonCancellable) {
                starting = true
                backend.up(resolved)
                config = text
                endpoints = hosts
                if (restarting) restartSettlesAt = clock() + SERVICE_SETTLE_MS
                resetWait()
                beginWait()
            }
        } finally {
            starting = false
            restarting = false
        }
        return true
    }

    private suspend fun resolved(text: String, preferIpv6: Boolean): Config = try {
        route.endpoints(appOnlyTunnel(text, packageName), preferIpv6)
    } catch (_: IOException) {
        throw EndpointLookupFailure()
    } catch (e: TunnelConfigException) {
        throw TunnelException(e.message.orEmpty(), e)
    }

    private fun beginWait(): Long = started ?: clock().also {
        started = it
        log.add("Tunnel up, waiting for the VPN server to answer")
    }

    /** Observe the peer while the independent Frigate request is in flight. */
    suspend fun probe(target: ProbeTarget, generation: Int, since: Long, onSilent: () -> Unit): Probe = coroutineScope {
        suspend fun request() = route.probeTunnel(target, log, { clock() - since }, generation)
        val peer = launch(start = CoroutineStart.UNDISPATCHED) { awaitPeer(onSilent) }
        val first = request()
        val waiting = peer.isActive
        peer.join()
        val result = if (first.reach == Reach.NOT_DIRECT && waiting && answered) request() else first
        if (result.reach == Reach.DIRECT && answered) {
            lastWorkingProfile = config
            lastWorkedOnIpv6 = endpoints.firstOrNull()?.contains(':') == true
        }
        result
    }

    private suspend fun awaitPeer(noAnswer: () -> Unit) {
        if (answered) return
        val since = beginWait()
        var reported = clock()
        val deadline = clock() + handshakeMs
        while (refresh()?.lastHandshakeMs == null) {
            val now = clock()
            val waited = (now - since) / MS_PER_S
            if (!gaveUp && now - since >= handshakeMs) {
                gaveUp = true
                noAnswer()
                log.add("Gave up waiting after $waited s: ${stats.describe()}")
            } else if (!gaveUp && now - reported >= reportMs) {
                log.add("No answer yet after $waited s: ${stats.describe()}")
                reported = now
            }
            if (now >= deadline) return
            delay(minOf(POLL_MS, deadline - now))
        }
        log.add("VPN server answered after ${clock() - since} ms: ${stats.describe()}")
        answered = true
        gaveUp = false
    }
}

/** One timed origin recheck, then watch for new peer evidence without restarting or sending periodic requests. */
internal suspend fun TunnelConnection.followRecovery(recheck: suspend () -> Boolean) {
    delay(RECOVERY_POLL_MS)
    if (recheck()) return
    var seen = stats
    var interval = RECOVERY_POLL_MS
    while (true) {
        delay(interval)
        val now = refresh()
        if (now?.lastHandshakeMs != null &&
            (now.lastHandshakeMs != seen?.lastHandshakeMs || now.receivedBytes != seen.receivedBytes)
        ) {
            if (recheck()) return
            // Exclude traffic caused by the recheck itself.
            seen = refresh()
        } else {
            seen = now
        }
        interval = (interval * 2).coerceAtMost(MAX_RECOVERY_POLL_MS)
    }
}

private const val RECOVERY_POLL_MS = 5_000L
private const val MAX_RECOVERY_POLL_MS = 30_000L

internal class EndpointLookupFailure : TunnelException("Could not look up the VPN server's address.")

internal class TakeoverPrevented : Exception()

private fun endpointFamily(host: String) = when {
    ':' in host -> "IPv6"
    host.firstOrNull()?.isDigit() == true -> "IPv4"
    else -> "hostname"
}

private fun TunnelStats?.describe(): String =
    if (this == null) "no figures" else "sent $sentBytes bytes, received $receivedBytes bytes"

private const val MS_PER_S = 1_000L
private const val POLL_MS = 500L
private const val SERVICE_SETTLE_MS = 1_000L
