package com.jtn.frigateviewer.tunnel

import android.content.Context
import android.net.VpnService
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Brings the app's own tunnel up and down. */
interface TunnelBackend {
    /** Android has allowed the app to open a VPN; it asks once, with [VpnService.prepare]. */
    fun hasPermission(): Boolean

    /** Starts the tunnel with [config], or replaces a running one's; throws [TunnelException] when it cannot. */
    suspend fun up(config: Config)

    suspend fun down()

    /** The running tunnel's traffic, and when its server last answered a handshake. */
    suspend fun stats(): TunnelStats

    /**
     * Calls [onStopped] when the tunnel goes down without [down] being asked,
     * as when the user disconnects the VPN in Android's settings or another
     * VPN app takes over. It may be called on any thread.
     */
    fun watchStops(onStopped: () -> Unit)
}

/** A WireGuard file that cannot be used, with a message saying why. */
class TunnelConfigException(message: String) : Exception(message)

/** The tunnel did not start, with a message for the user. */
open class TunnelException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    internal val retryableStart: Boolean
        get() = when (val failure = cause) {
            is TimeoutException, is ExecutionException, is IllegalStateException -> true
            is BackendException -> when (failure.reason) {
                BackendException.Reason.DNS_RESOLUTION_FAILURE, BackendException.Reason.UNABLE_TO_START_VPN,
                BackendException.Reason.TUN_CREATION_ERROR,
                -> true
                else -> false
            }
            else -> false
        }
}

/** WireGuard's userspace implementation, running in the app's VPN service. */
class WireGuardBackend(context: Context) : TunnelBackend {
    private val context = context.applicationContext
    private val backend by lazy { GoBackend(this.context) }

    @Volatile private var onStopped: () -> Unit = {}
    private val runs = WireGuardRuns { onStopped() }

    internal val running: Boolean get() = runs.current?.let { backend.getState(it) == Tunnel.State.UP } == true

    override fun watchStops(onStopped: () -> Unit) {
        this.onStopped = onStopped
    }

    override fun hasPermission() = VpnService.prepare(context) == null

    override suspend fun up(config: Config) {
        val failure = withContext(Dispatchers.IO) {
            val tunnel = runs.begin()
            try {
                backend.setState(tunnel, Tunnel.State.UP, config)
                null
            } catch (e: BackendException) {
                TunnelException(describe(e.reason), e)
            } catch (e: TimeoutException) {
                TunnelException("The VPN service did not start in time.", e)
            } catch (e: ExecutionException) {
                TunnelException("The VPN service did not start.", e)
            } catch (e: IllegalStateException) {
                // Android refuses to start a service while the app is in the background.
                TunnelException("The tunnel can only start while the app is open.", e)
            }.also { if (it != null) runs.retire(tunnel) }
        }
        if (failure != null) throw failure
    }

    override suspend fun down() {
        withContext(Dispatchers.IO) {
            val tunnel = runs.current ?: return@withContext
            runs.retire(tunnel)
            try {
                backend.setState(tunnel, Tunnel.State.DOWN, null)
            } catch (_: BackendException) {
                // Already down: nothing is running.
            } catch (_: TimeoutException) {
                // The service is not running, so neither is the tunnel.
            } catch (_: ExecutionException) {
                // As above.
            } catch (_: IllegalStateException) {
                // As above.
            }
        }
    }

    override suspend fun stats(): TunnelStats = withContext(Dispatchers.IO) {
        val tunnel = runs.current ?: return@withContext TunnelStats(0, 0, null)
        val stats = backend.getStatistics(tunnel)
        val handshake = stats.peers().maxOfOrNull { stats.peer(it)?.latestHandshakeEpochMillis() ?: 0L }?.takeIf { it > 0 }
        TunnelStats(sentBytes = stats.totalTx(), receivedBytes = stats.totalRx(), lastHandshakeMs = handshake)
    }

    private fun describe(reason: BackendException.Reason) = when (reason) {
        BackendException.Reason.VPN_NOT_AUTHORIZED -> "Android has not allowed the VPN connection."
        BackendException.Reason.DNS_RESOLUTION_FAILURE -> "Could not look up the VPN server's address."
        BackendException.Reason.UNABLE_TO_START_VPN, BackendException.Reason.TUN_CREATION_ERROR ->
            "Android did not start the VPN. Another VPN app may be on."
        else -> "The tunnel did not start."
    }
}

/** GoBackend delivers DOWN to the Tunnel object it stopped. Each UP gets its own identity. */
internal class WireGuardRuns(private val onStopped: () -> Unit) {
    private val active = java.util.concurrent.atomic.AtomicReference<Tunnel?>()
    val current get() = active.get()

    fun begin(): Tunnel = object : Tunnel {
        override fun getName() = "frigate"
        override fun onStateChange(newState: Tunnel.State) {
            if (newState == Tunnel.State.DOWN && active.compareAndSet(this, null)) onStopped()
        }
    }.also(active::set)

    fun retire(tunnel: Tunnel) {
        active.compareAndSet(tunnel, null)
    }
}
