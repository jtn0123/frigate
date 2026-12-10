package com.jtn.frigateviewer.tunnel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.TunnelSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Outage observed by app loads while remote access is not managing the route. */
enum class ObservedOutage { NONE, UNCONFIRMED, UNREACHABLE }

/** Where the tunnel stands, for Settings. */
sealed interface TunnelStatus {
    /** The route on which the viewer can contact its configured server. */
    sealed interface ServerRoute : TunnelStatus

    sealed interface Idle : TunnelStatus

    /** No tunnel has been imported. */
    data object NotSetUp : Idle, ServerRoute

    /** Imported but turned off. */
    data object Off : Idle, ServerRoute

    /** Android has to allow the app's VPN connection first. */
    data object NeedsPermission : TunnelStatus

    data object Checking : TunnelStatus

    /** Route selection is deferred until the viewer returns to the foreground. */
    data object Inactive : Idle

    /** The server answers directly, so the tunnel is not needed. */
    data object Home : ServerRoute

    /** The server answers through another app's VPN, such as UniFi Teleport, so the tunnel is not needed. */
    data object OtherVpn : ServerRoute

    /**
     * Another app's VPN is on but does not reach the server. Android runs one
     * VPN at a time, so starting the tunnel would turn that one off: it waits
     * for the user to choose.
     */
    data object OtherVpnInTheWay : TunnelStatus

    /** The tunnel was turned off outside the app, as in Android's VPN settings, so it is not started again unasked. */
    data object StoppedOutside : TunnelStatus

    data object ExternalUnavailable : TunnelStatus

    data object FrigateUnreachable : TunnelStatus

    data object NoNetwork : TunnelStatus

    data object Connecting : TunnelStatus

    data object Connected : ServerRoute

    /** [noAnswer]: the tunnel runs but its server never answered, so the cause is outside the phone. */
    data class Failed(
        val message: String,
        val noAnswer: Boolean = false,
        val endpointLookup: Boolean = false,
        val retryableStart: Boolean = false,
    ) : TunnelStatus
}

/** The way the app's connections reach the server. */
internal enum class Path { NONE, DIRECT, OTHER_VPN, TUNNEL }

private fun Path?.works() = this != null && this != Path.NONE

/**
 * Counts the changes of [Path] that open connections must follow: to a way
 * that works, and away from the tunnel, whose connections end with it. A way
 * that stops working is not counted, since reloading over it would only
 * replace what is shown with an error.
 */
internal class PathChanges {
    var count by mutableIntStateOf(0)
        private set

    /** The current way; null until the first check, or when it is not known. */
    var path: Path? = null
        private set

    fun moveTo(next: Path?) {
        val old = path
        path = next
        val changed = old != null && old != next
        if (changed && (old == Path.TUNNEL || next.works())) count++
    }
}

/**
 * Uses the imported WireGuard tunnel when the server cannot be reached
 * otherwise, as away from home, and closes it when it can: directly, or
 * through another app's VPN such as UniFi Teleport, which the tunnel would
 * turn off. It is checked when the app comes to the front and as networks
 * change while it is there, and closed [idleMs] after the app leaves, so the
 * VPN key stays off the status bar when nothing needs it.
 */
class RemoteAccess(
    internal val scope: CoroutineScope,
    internal val store: SettingsStore,
    private val backend: TunnelBackend,
    private val route: DirectRoute,
    internal val packageName: String,
    private val idleMs: Long = IDLE_MS,
    handshakeMs: Long = HANDSHAKE_MS,
    /** How often the wait for the server's answer is logged; less often once it has given up. */
    reportMs: Long = REPORT_MS,
    /** What it did and why, to show and share when it does not work. */
    val log: TunnelLog = TunnelLog(),
    /** The time in milliseconds, for how long the server's answer has been awaited; tests pass virtual time. */
    private val clock: () -> Long = { java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    /** Wall-clock time in epoch milliseconds, used to judge whether a WireGuard handshake is recent. */
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    var status by mutableStateOf<TunnelStatus>(TunnelStatus.Checking)
        private set

    /** The imported tunnel; null until there is one. */
    var tunnel by mutableStateOf<TunnelSettings?>(null)
        private set

    private val connection = TunnelConnection(backend, route, packageName, log, clock, handshakeMs, reportMs)
    private val paths = PathChanges()
    private val evidence = RouteEvidence(clock)
    private var reopening = false
    private var target = ProbeTarget("")
    var externalVpn by mutableStateOf(false)
        private set
    var idleMinutes by mutableIntStateOf(1)
        private set
    internal val observations = RouteObservations(log)

    /** Observes the current decision, including settled outcomes that did not reach Frigate. See [RouteDecision]. */
    val routeDecision get() = observations.decisions
    val routeGeneration get() = observations.routeGeneration
    val readyGeneration get() = observations.readyGeneration
    val routeReady get() = observations.routeReady

    /**
     * Keeps the tunnel up after the app leaves while one is open, so work the
     * user started can finish over it. It closes [idleMs] after the app left
     * or once the last hold is closed, whichever is later.
     */
    val holds = TunnelHolds()

    /** Counts each time the way to the server changes, so open connections can be remade on the new one. */
    val routeChanges: Int get() = paths.count

    /** Whether Android allowed the VPN when last asked; null until the tunnel was needed, the only time it is asked. */
    var permitted: Boolean? = null
        private set

    /** Whether another app's VPN carries the app's connections now. */
    val otherVpnOn: Boolean get() = route.otherVpnOn(ownTunnelUp = connection.config != null)

    private val network = NetworkTracker(route.networkState(ownTunnelUp = false))

    /** Whether another app's VPN was active at the last check; observable in Compose. */
    val otherVpnActive: Boolean get() = network.state.otherVpn

    /** Whether a network was available at the last check; observable in Compose. */
    val hasNetwork: Boolean get() = network.state.hasNetwork

    /** Increments whenever the phone's network state changes (such as leaving airplane mode). */
    val networkGeneration: Int get() = network.generation

    /** App-level outage observed while remote access is not managing the route. */
    val observedOutage: ObservedOutage get() = outage.observed

    /** Whether [observedOutage] is a transport outage confirmed on the current network. */
    val observedOutageOnCurrentNetwork: Boolean
        get() = outage.observed == ObservedOutage.UNREACHABLE && outage.observedGeneration == networkGeneration

    internal var foreground = false
        private set

    /** The user chose the tunnel over another VPN that does not reach the server. */
    internal var overOtherVpn = false
    internal var manualStart = false
    internal val canStartManually get() = tunnel != null && connection.config == null && target.baseUrl.isNotBlank()

    /** The tunnel was turned off outside the app, and that is not explained by another VPN taking over yet. */
    internal var stoppedOutside = false

    /** Whether remote access manages the route (another VPN app selected, or the WireGuard tunnel enabled or manually started). */
    val managesRoute: Boolean get() = externalVpn || tunnel?.enabled == true || manualStart

    /** One-shot route checks driven by app-level reachability failures and automatic recoveries. */
    val outage = RouteOutage(
        canReportUnreachable = {
            foreground && managesRoute && status.isActiveServerRoute && rounds.active?.isActive != true
        },
        canReportReachable = {
            foreground && managesRoute && status.isStaleUnreachable && rounds.active?.isActive != true
        },
        recheck = {
            recheckingFromOutage = true
            try {
                check(reusePending = true)
            } finally {
                recheckingFromOutage = false
            }
        },
        onObservedReachable = {
            if (!canClearExternalUnavailable) {
                null
            } else {
                scope.launch {
                    changing.withLock {
                        val ownTunnelUp = connection.config != null
                        val currentNetwork = route.networkState(ownTunnelUp = ownTunnelUp)
                        if (canClearExternalUnavailable && currentNetwork.hasNetwork) {
                            network.update(currentNetwork, route.networkKey(ownTunnelUp = ownTunnelUp))
                            val next = if (currentNetwork.otherVpn) TunnelStatus.OtherVpn else TunnelStatus.Home
                            val path = requireNotNull(next.directPath)
                            overOtherVpn = false
                            stoppedOutside = false
                            observations.ready(OriginAnswer.AUTHENTICATED, path)
                            paths.moveTo(path)
                            reset()
                            status = next
                            observations.settled(next, target)
                        }
                    }
                }
            }
        },
    )

    private val canClearExternalUnavailable: Boolean
        get() = foreground && externalVpn && !manualStart && status == TunnelStatus.ExternalUnavailable && rounds.active?.isActive != true

    /** The running tunnel's traffic as last read; null while it is down. */
    val stats get() = connection.stats

    private var checkedPeerGeneration: Int? = null
    private val rounds = RouteRounds(scope)
    private var idleJob: Job? = null
    private var networkChanged = false
    private var recheckingFromOutage = false
    private var watching: AutoCloseable? = null
    private val changing = Mutex()

    /** Follows the saved tunnel and server address, checking again when either changes. */
    fun start() {
        // Stopped outside the app: forget it was up, so it is not shown connected, and decide again.
        backend.watchStops {
            scope.launch {
                rounds.cancel()
                changing.withLock {
                    // Asked as if the tunnel were down, which it is: a VPN on now is another app's.
                    val takenOver = route.otherVpnOn(ownTunnelUp = false)
                    log.add(if (takenOver) "Another VPN took over from the tunnel" else "The VPN was turned off outside the app")
                    observations.invalidate()
                    evidence.clear()
                    connection.stopped()
                    overOtherVpn = false
                    manualStart = false
                    stoppedOutside = true
                    paths.moveTo(Path.NONE)
                    status = TunnelStatus.Checking
                }
                // A moment for a VPN taking over to come up, so it is seen rather than turned off.
                check(settleMs = SETTLE_MS)
            }
        }
        scope.launch {
            combine(
                store.tunnel,
                store.settings.map { ProbeTarget(it.baseUrl, it.certificatePin.takeIf { _ -> it.selfSignedCert }) },
                store.tunnelPreferences.externalVpn,
            ) { saved, origin, external -> listOf(saved?.config, saved?.enabled, origin, external) }
                .distinctUntilChanged()
                .collect {
                    evidence.clear()
                    manualStart = false
                    overOtherVpn = false
                    if (routeReady) observations.invalidate()
                    check()
                }
        }
        scope.launch {
            store.tunnelPreferences.idleMinutes.collect { idleMinutes = it }
        }
    }

    fun foreground() {
        reopening = !foreground
        if (reopening && routeReady) observations.invalidate()
        foreground = true
        idleJob?.cancel()
        if (watching == null) {
            // Android calls back on its own thread; handed to the scope, so the check and the
            // job it replaces are only ever touched on the scope's.
            watching = route.watch({ connection.starting || connection.config != null }) {
                scope.launch {
                    reopening = false
                    networkChanged = true
                    network.markChanged()
                    check(settleMs = SETTLE_MS)
                }
            }
        }
        check()
    }

    fun background() {
        foreground = false
        rounds.cancel()
        outage.reset()
        if (routeReady) observations.invalidate()
        status = TunnelStatus.Inactive
        observations.settled(status)
        manualStart = false
        overOtherVpn = false
        watching?.close()
        watching = null
        idleJob?.cancel()
        idleJob = scope.launch {
            val grace = idleMs * idleMinutes
            delay(grace)
            holds.released()
            changing.withLock {
                overOtherVpn = false
                manualStart = false
                connection.close("the app has been in the background ${grace / MS_PER_S} s")
                if (routeReady) observations.invalidate()
                paths.moveTo(null)
                // A new visit: a tunnel turned off outside the app may be used again.
                stoppedOutside = false
            }
        }
    }

    /** Decides again, after [settleMs] so a burst of network changes is checked once. */
    fun check(settleMs: Long = 0, reusePending: Boolean = false, preservePeer: Boolean = false): Job {
        if (!recheckingFromOutage) outage.reset()
        if (reusePending) rounds.active?.takeIf { it.isActive }?.let { return it }
        rounds.cancel()
        observations.checking()
        return rounds.start(settleMs) { recovery ->
            changing.withLock {
                if (recovery && routeReady) return@withLock false
                observations.checking()
                if (networkChanged) {
                    networkChanged = false
                    if (connection.config != null || externalVpn || tunnel?.enabled == true) observations.invalidate()
                    log.add("Networks changed")
                }
                decide(recovery || preservePeer)
            }
        }
    }

    /** A protected response proves the origin. For a tunnel also require the current peer to have answered. */
    internal suspend fun authenticated(generation: Long, settings: ServerSettings) = changing.withLock {
        if (!observations.matches(generation, settings)) return@withLock
        val direct = status.directPath
        if (direct != null) {
            observations.authenticated(direct, status)
        } else if (status.unconfirmedTunnel) {
            val answered = connection.refresh()?.lastHandshakeMs != null
            if (otherVpnOn || !observations.matches(generation, settings)) return@withLock
            if (answered) {
                paths.moveTo(Path.TUNNEL)
                status = TunnelStatus.Connected
                observations.authenticated(Path.TUNNEL, status)
            } else if (checkedPeerGeneration != routeGeneration) {
                checkedPeerGeneration = routeGeneration
                // The protected response can arrive before WireGuard publishes its first handshake.
                check(reusePending = true, preservePeer = true)
            }
        }
    }

    /** The running tunnel's traffic, refreshed for the Connection log screen; null while it is down. */
    suspend fun refreshStats() = connection.refresh()

    private suspend fun decide(recovery: Boolean): Boolean {
        val saved = store.tunnel.first()
        val settings = store.settings.first()
        target = ProbeTarget(settings.baseUrl, settings.certificatePin.takeIf { settings.selfSignedCert })
        externalVpn = store.tunnelPreferences.externalVpn.first()
        val url = target.baseUrl
        tunnel = saved
        if (!foreground) {
            manualStart = false
            overOtherVpn = false
        }
        val blocked = blocked(saved, url, manualStart)
        val outcome = when {
            externalVpn && !manualStart && url.isNotBlank() -> if (foreground) {
                if (status !in SETTLED) status = TunnelStatus.Checking
                connection.close("using another VPN app")
                withoutTunnel(connection.directProbe(target, routeGeneration))
            } else {
                connection.close("using another VPN app")
                TunnelStatus.Inactive
            }
            blocked != null -> {
                val now = blocked
                connection.close(closeReason(now))
                paths.moveTo(null)
                now
            }
            foreground -> choose(requireNotNull(saved), recovery)
            else -> TunnelStatus.Inactive
        }
        currentCoroutineContext().ensureActive()
        if (outcome !in REACHABLE && routeReady) observations.invalidate()
        val ownTunnelUp = connection.config != null
        network.update(route.networkState(ownTunnelUp = ownTunnelUp), route.networkKey(ownTunnelUp = ownTunnelUp))
        if (outcome in REACHABLE) outage.reportObserved(ObservedOutage.NONE)
        status = outcome
        observations.settled(outcome, target)
        return foreground && outcome.needsRecovery(routeReady)
    }

    private suspend fun choose(saved: TunnelSettings, recovery: Boolean): TunnelStatus {
        // A check while the tunnel runs, or the way is known, keeps what is shown until it is decided.
        if (connection.config == null && status !in SETTLED) status = TunnelStatus.Checking
        val key = route.networkKey(connection.config != null)
        val cached = if (reopening && !otherVpnOn) evidence.recent(key) else null
        reopening = false
        if (cached != null) log.add("Using recent connection check on this network")
        val probe = cached ?: connection.directProbe(target, routeGeneration)
        // A VPN that took over from the tunnel explains why it was stopped.
        if (probe.otherVpn) stoppedOutside = false
        val needed = probe.needsTunnel(manualStart, connection.config != null) && !stoppedOutside
        val mayTurnOffOther = !probe.otherVpn || overOtherVpn
        val next = if (needed && mayTurnOffOther) connect(saved, recovery) else withoutTunnel(probe)
        evidence.decided(key, probe, reused = cached != null, cacheable = !manualStart && next in CACHEABLE)
        return next
    }

    /**
     * The tunnel is not started: the server answers directly or through
     * another app's VPN; or that VPN does not reach it, but the tunnel would
     * turn it off, so it waits for the user to choose; or it was turned off
     * outside the app; or there is no network.
     */
    private suspend fun withoutTunnel(probe: Probe): TunnelStatus {
        val next = probe.withoutTunnelStatus(externalVpn)
        when (next) {
            TunnelStatus.Home, TunnelStatus.OtherVpn -> {
                overOtherVpn = false
                stoppedOutside = false
                if (probe.reach == Reach.DIRECT) {
                    connection.close(if (probe.otherVpn) "another VPN reaches the server" else "the server answers directly")
                }
            }
            TunnelStatus.OtherVpnInTheWay -> connection.close("another VPN is on")
            else -> {
                overOtherVpn = false
                manualStart = false
                // Nothing could answer without a network, so the wait starts again with one.
                connection.resetWait()
            }
        }
        if (status != next) {
            val message = if (externalVpn && next == TunnelStatus.OtherVpn) {
                "Reached through another VPN"
            } else {
                WITHOUT_TUNNEL[next]
            }
            message?.let(log::add)
        }
        val path = next.directPath
        if (path != null && probe.reach == Reach.DIRECT) {
            observations.ready(probe.answer, path)
        } else if (routeReady) {
            observations.invalidate()
        }
        paths.moveTo(path ?: Path.NONE)
        return next
    }

    private suspend fun connect(saved: TunnelSettings, recovery: Boolean): TunnelStatus {
        if (otherVpnOn && !overOtherVpn) return TunnelStatus.OtherVpnInTheWay
        val allowed = backend.hasPermission().also { permitted = it }
        if (!allowed) {
            val blockedSwitch = overOtherVpn
            manualStart = false
            overOtherVpn = false
            connection.close(closeReason(TunnelStatus.NeedsPermission))
            if (status != TunnelStatus.NeedsPermission) log.add("Waiting for Android's VPN permission")
            paths.moveTo(Path.NONE)
            return if (blockedSwitch) TunnelStatus.OtherVpnInTheWay else TunnelStatus.NeedsPermission
        }
        val fresh = connection.config != saved.config
        if (fresh || (!routeReady && !connection.gaveUp)) status = TunnelStatus.Connecting
        if (fresh) {
            observations.beginChange()
            paths.moveTo(Path.NONE)
            log.add("Starting the tunnel to ${maskedEndpoints(saved.config)}")
        }
        return try {
            validate(saved, fresh, recovery)
        } catch (_: TakeoverPrevented) {
            TunnelStatus.OtherVpnInTheWay
        } catch (e: TunnelException) {
            overOtherVpn = false
            log.add(e.forLog())
            TunnelStatus.Failed(e.message.orEmpty(), endpointLookup = e is EndpointLookupFailure, retryableStart = e.retryableStart)
        }
    }

    private val mayStartTunnel get() = foreground && (!otherVpnOn || overOtherVpn)

    private suspend fun validate(saved: TunnelSettings, fresh: Boolean, recovery: Boolean): TunnelStatus {
        val mayStart = { mayStartTunnel }
        val started = clock()
        connection.start(saved.config, mayStart)
        overOtherVpn = false
        suspend fun probePeer() = connection.probe(target, routeGeneration, started) {
            status = TunnelStatus.Failed(NO_ANSWER, true)
        }
        var probe = probePeer()
        if (probe.reach == Reach.NOT_DIRECT && (!recovery || fresh)) {
            if (routeReady) observations.invalidate()
            paths.moveTo(Path.NONE)
            status = TunnelStatus.Connecting
            // DDNS may have rotated on the working family. Only switch families if that fails too.
            try {
                val recent = connection.hasRecentHandshake(wallClock())
                val replaced = connection.setup(saved.config, otherFamily = false, mayStart, skipUnchanged = fresh || recent)
                if (replaced) probe = probePeer()
                val needsAlternate = (replaced || !recent) && probe.reach == Reach.NOT_DIRECT
                if (needsAlternate && connection.setup(saved.config, otherFamily = true, mayStart)) probe = probePeer()
            } catch (_: EndpointLookupFailure) {
                // Resolution happens before DOWN. The current handle can still roam or receive a delayed handshake.
                log.add("Could not look up the VPN server's address. Rechecking the running tunnel")
            }
        }
        return observations.publishTunnel(probe, paths, connection.stats?.lastHandshakeMs != null)
    }

    private companion object {
        const val IDLE_MS = 60_000L
        const val SETTLE_MS = 1_000L
        const val HANDSHAKE_MS = 15_000L

        const val REPORT_MS = 5_000L
        const val MS_PER_S = 1_000L

        /** What is logged on coming to each status without the tunnel. */
        val WITHOUT_TUNNEL = mapOf(
            TunnelStatus.OtherVpn to "Reached through another VPN, so the app's tunnel stays off",
            TunnelStatus.OtherVpnInTheWay to "Another VPN is on and does not reach the server. The tunnel would turn it off, " +
                "so it waits to be chosen in Settings",
            TunnelStatus.StoppedOutside to "The tunnel stays off until it is started in Settings",
        )

        /** What stays shown while a check runs, rather than "Checking". */
        val CACHEABLE = setOf(TunnelStatus.Connected, TunnelStatus.Home)
        val REACHABLE = CACHEABLE + TunnelStatus.OtherVpn
        val SETTLED = setOf(
            TunnelStatus.Home,
            TunnelStatus.OtherVpn,
            TunnelStatus.OtherVpnInTheWay,
            TunnelStatus.StoppedOutside,
            TunnelStatus.NeedsPermission,
            TunnelStatus.Connected,
        )
    }
}

/**
 * Shown when the tunnel runs but its server never answers. WireGuard servers
 * drop handshakes from a key they do not know without a word, so silence
 * means a missing client as often as a wrong address.
 */
internal const val NO_ANSWER = "The VPN server did not answer. WireGuard servers ignore a phone they do not know, so " +
    "check that this phone's client is still on the server: not deleted, re-created or left unsaved since the file " +
    "was downloaded, and that the VPN server is on. Then check the file's Endpoint is your home's public address, " +
    "its UDP port is open to the internet, and this network does not block UDP. " +
    "The viewer retries up to five times while open. Tap Retry to try again."

/** Why the tunnel is closed when it cannot be used, in words for the log. */
private fun closeReason(status: TunnelStatus): String = when (status) {
    TunnelStatus.NotSetUp -> "the tunnel file was removed"
    TunnelStatus.Off -> "it is turned off, or the app is signed out"
    TunnelStatus.NeedsPermission -> "Android no longer allows the VPN connection"
    else -> "$status"
}

/**
 * Why the tunnel cannot be used at all, or null when it can. Android's VPN
 * permission is not asked here: asking turns another app's VPN off.
 */
private fun blocked(saved: TunnelSettings?, url: String, manual: Boolean): TunnelStatus? = when {
    saved == null -> TunnelStatus.NotSetUp
    (!saved.enabled && !manual) || url.isBlank() -> TunnelStatus.Off
    else -> null
}

private fun Probe.needsTunnel(manual: Boolean, running: Boolean) = when (reach) {
    Reach.NO_NETWORK -> false
    Reach.DIRECT -> manual
    Reach.ORIGIN_ERROR -> manual || running
    Reach.NOT_DIRECT -> true
}

private fun Probe.withoutTunnelStatus(externalVpn: Boolean) = when {
    reach == Reach.NO_NETWORK -> TunnelStatus.NoNetwork
    reach == Reach.DIRECT || reach == Reach.ORIGIN_ERROR -> if (otherVpn) TunnelStatus.OtherVpn else TunnelStatus.Home
    externalVpn -> TunnelStatus.ExternalUnavailable
    otherVpn -> TunnelStatus.OtherVpnInTheWay
    else -> TunnelStatus.StoppedOutside
}

private fun TunnelException.forLog(): String {
    val detail = (cause as? TunnelException)?.cause ?: cause
    return "Tunnel did not start: $message (${detail?.message ?: "no detail"})"
}

/**
 * Guards automatic route rechecks triggered by app-level reachability failures so each
 * outage runs at most one check instead of looping, and rechecks once on automatic recovery.
 */
class RouteOutage internal constructor(
    private val canReportUnreachable: () -> Boolean,
    private val canReportReachable: () -> Boolean,
    private val recheck: () -> Job,
    private val onObservedReachable: RouteOutage.() -> Job? = { null },
) {
    private var outageChecked = false
    private var recoveryChecked = false

    var observed by mutableStateOf(ObservedOutage.NONE)
        private set

    internal var observedGeneration by mutableIntStateOf(NO_GENERATION)
        private set

    fun reportObserved(outage: ObservedOutage, generation: Int = NO_GENERATION) {
        observed = outage
        observedGeneration = if (outage == ObservedOutage.NONE) NO_GENERATION else generation
    }

    /** Clears observed outage state, disarms the outage check guard, and clears stale [TunnelStatus.ExternalUnavailable]. */
    fun observeReachable(): Job? {
        reportObserved(ObservedOutage.NONE)
        clear()
        return onObservedReachable()
    }

    internal fun reset() {
        outageChecked = false
        recoveryChecked = false
    }

    fun clear() {
        outageChecked = false
    }

    fun reportUnreachable(): Job? {
        if (outageChecked || !canReportUnreachable()) return null
        outageChecked = true
        recoveryChecked = false
        return recheck()
    }

    fun reportReachable(): Job? {
        if (recoveryChecked || !canReportReachable()) return null
        recoveryChecked = true
        return recheck()
    }

    private companion object {
        const val NO_GENERATION = -1
    }
}

private class NetworkTracker(initial: RouteNetwork) {
    var state by mutableStateOf(initial)
        private set
    var generation by mutableIntStateOf(0)
        private set
    private var initialized = false
    private var lastKey: Any? = null
    private var bumpedByWatch = false

    fun markChanged() {
        bumpedByWatch = true
        generation++
    }

    fun update(next: RouteNetwork, key: Any?) {
        val transitioned = initialized && (state != next || key != lastKey)
        initialized = true
        val alreadyBumped = bumpedByWatch
        bumpedByWatch = false
        lastKey = key
        state = next
        if (transitioned && !alreadyBumped) generation++
    }
}

private val TunnelStatus.isActiveServerRoute: Boolean
    get() = this is TunnelStatus.ServerRoute && this !is TunnelStatus.Idle

private val TunnelStatus.isStaleUnreachable: Boolean
    get() = this == TunnelStatus.ExternalUnavailable || this == TunnelStatus.FrigateUnreachable

private fun TunnelStatus.needsRecovery(ready: Boolean) = when (this) {
    TunnelStatus.Home, TunnelStatus.OtherVpn -> !ready
    TunnelStatus.FrigateUnreachable -> true
    is TunnelStatus.Failed -> noAnswer || endpointLookup || retryableStart
    else -> false
}
