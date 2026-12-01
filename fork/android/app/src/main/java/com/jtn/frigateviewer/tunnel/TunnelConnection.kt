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
) {
    var starting = false
        private set
    var config: String? = null
        private set
    var stats by mutableStateOf<TunnelStats?>(null)
        private set
    var gaveUp = false
        private set
    private var started: Long? = null
    private var answered = false

    fun stopped() {
        config = null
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
            backend.down()
            stopped()
        }
    }

    suspend fun start(text: String, alternate: Boolean, mayStart: () -> Boolean) {
        if (config == text && !alternate) return
        val resolved = resolved(text, alternate)
        val families = resolved.peers.mapNotNull { it.endpoint.orElse(null)?.host }.map(::endpointFamily).distinct()
        log.add("Endpoint family: ${families.joinToString()}")
        withContext(NonCancellable) {
            if (!mayStart()) throw TakeoverPrevented()
            if (alternate) close("validating a fresh VPN endpoint")
            starting = true
            try {
                backend.up(resolved)
            } finally {
                starting = false
            }
            config = text
            resetWait()
            beginWait()
        }
    }

    private suspend fun resolved(text: String, alternate: Boolean): Config = try {
        route.endpoints(appOnlyTunnel(text, packageName), alternate)
    } catch (_: IOException) {
        throw TunnelException("Could not look up the VPN server's address.")
    } catch (e: TunnelConfigException) {
        throw TunnelException(e.message.orEmpty(), e)
    }

    private fun beginWait(): Long = started ?: clock().also {
        started = it
        log.add("Tunnel up, waiting for the VPN server to answer")
    }

    /** Observe the peer while the independent Frigate request is in flight. */
    suspend fun verify(handshakeMs: Long, reportMs: Long, onSilent: () -> Unit, request: suspend () -> Probe): Probe = coroutineScope {
        val peer = launch(start = CoroutineStart.UNDISPATCHED) { awaitPeer(handshakeMs, reportMs, onSilent) }
        val probe = request()
        if (probe.reach != Reach.DIRECT) peer.cancel()
        probe
    }

    suspend fun awaitPeer(handshakeMs: Long, reportMs: Long, noAnswer: () -> Unit) {
        if (answered) return
        val since = beginWait()
        val attempt = clock()
        var reported = clock()
        while (refresh()?.lastHandshakeMs == null) {
            val now = clock()
            val waited = (now - since) / MS_PER_S
            val every = if (gaveUp) reportMs * QUIET_FACTOR else reportMs
            if (!gaveUp && now - since > handshakeMs) {
                gaveUp = true
                noAnswer()
                log.add("Gave up waiting after $waited s: ${stats.describe()}. WireGuard keeps trying")
                reported = now
            } else if (now - reported >= every) {
                log.add("No answer yet after $waited s: ${stats.describe()}")
                reported = now
            }
            delay(if (gaveUp && now - attempt > handshakeMs) GAVE_UP_POLL_MS else POLL_MS)
        }
        log.add("VPN server answered after ${clock() - since} ms: ${stats.describe()}")
        answered = true
        gaveUp = false
    }
}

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
private const val GAVE_UP_POLL_MS = 5_000L
private const val QUIET_FACTOR = 12
