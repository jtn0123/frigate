package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.tunnel.ObservedOutage
import com.jtn.frigateviewer.tunnel.RemoteAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** The last successful read and whether a failed update is showing cached data. */
class RefreshStatus(private val clock: () -> Long = System::currentTimeMillis) {
    /** Supplies the live feed's confirmed outage signal when a timeout is recorded, or 0 outside a confirmed outage. */
    internal var outageSignal: () -> Int = { 0 }

    /** Supplies the current network generation when a failure is recorded. */
    internal var networkGeneration: () -> Int = { 0 }

    /** Runs after the status settles, with `succeeded` true only after a live [Remote.Ready] reply. */
    internal var onStateChanged: (succeeded: Boolean) -> Unit = {}

    var refreshing by mutableStateOf(false)
        private set
    var updatedAt by mutableStateOf<Long?>(null)
        private set
    var cachedAt by mutableStateOf<Long?>(null)
        private set

    /** Why the last update failed while keeping cached data; null on a restored cache before any failure. */
    var lastFailure by mutableStateOf<Failure?>(null)
        private set

    /** Why the latest read failed, even without cached data; null after success, restore, or reset. */
    var failedResult by mutableStateOf<Failure?>(null)
        private set

    /** Consecutive [Failure.Timeout] results while keeping cached data; resets on success or another failure. */
    var consecutiveTimeouts by mutableIntStateOf(0)
        private set

    /** Confirmed feed outage signal active when the latest [Failure.Timeout] was recorded, or 0 if unconfirmed. */
    var timeoutOutageSignal by mutableIntStateOf(0)
        private set

    /** Network generation active when the latest failure was recorded, or -1 when there is no failure. */
    var failureNetworkGeneration by mutableIntStateOf(-1)
        private set

    fun restore(time: Long) {
        updatedAt = time
        cachedAt = time
        lastFailure = null
        failedResult = null
        consecutiveTimeouts = 0
        timeoutOutageSignal = 0
        failureNetworkGeneration = -1
        onStateChanged(false)
    }

    fun begin() {
        refreshing = true
    }

    fun <T> finish(
        previous: Remote<T>,
        result: Remote<T>,
        startedNetworkGeneration: Int = networkGeneration(),
    ): Remote<T> {
        refreshing = false
        if (result is Remote.Ready) updatedAt = clock()
        val retain = previous is Remote.Ready && result is Remote.Failed && result.failure.canKeepCached
        cachedAt = if (retain) updatedAt else null
        lastFailure = if (retain) result.failure else null
        failedResult = (result as? Remote.Failed)?.failure
        val timedOut = retain && result.failure == Failure.Timeout
        consecutiveTimeouts = if (timedOut) consecutiveTimeouts + 1 else 0
        timeoutOutageSignal = if (timedOut) outageSignal() else 0
        failureNetworkGeneration = if (result is Remote.Failed) startedNetworkGeneration else -1
        onStateChanged(result is Remote.Ready)
        return if (retain) previous else result
    }

    fun end() {
        refreshing = false
    }

    /** Keeps a cached list's failure reason in sync when a later paged read fails. */
    fun updateCachedFailure(failure: Failure, startedNetworkGeneration: Int = networkGeneration()) {
        if (cachedAt != null) {
            lastFailure = failure
            failedResult = failure
            val timedOut = failure == Failure.Timeout
            consecutiveTimeouts = if (timedOut) consecutiveTimeouts + 1 else 0
            timeoutOutageSignal = if (timedOut) outageSignal() else 0
            failureNetworkGeneration = startedNetworkGeneration
            onStateChanged(false)
        }
    }

    fun reset() {
        refreshing = false
        updatedAt = null
        cachedAt = null
        lastFailure = null
        failedResult = null
        consecutiveTimeouts = 0
        timeoutOutageSignal = 0
        failureNetworkGeneration = -1
        onStateChanged(false)
    }
}

internal suspend fun FrigateApi.quickConfig() = config(quickRead = true)

internal fun sessionCoroutineScope(parent: CoroutineScope, job: () -> Job): CoroutineScope = object : CoroutineScope {
    override val coroutineContext: kotlin.coroutines.CoroutineContext get() = parent.coroutineContext + job()
}

internal fun AppViewModel.resumeCameraRead(): Job? =
    refreshCameras(null, silent = (startup.confirmed != null || cameraStatus.cachedAt != null) && !cameraStatus.refreshing)

internal fun AppViewModel.refreshCamerasSilently(): Job? = refreshCameras(null, silent = true)

/** Settings keeps its status quiet without triggering automatic route probes while open. */
internal val AppViewModel.allowAutomaticRouteChecks: Boolean
    get() = !(nav.overlays.isEmpty() && nav.tab == Tab.SETTINGS)

internal val AppViewModel.outageRecoveryGeneration: Int
    get() = outageCollector.recoveryGeneration

internal fun AppViewModel.confirmOutage(): Job = sessionScope.launch { outageCollector.confirmOutage() }

internal fun AppViewModel.sessionLiveFeed(
    onSessionLost: () -> Unit,
    verifyClosure: suspend () -> Boolean,
    onRefused: () -> Unit,
): LiveFeed = LiveFeed(
    api = { session?.api },
    onReview = reviewStore::upsert,
    onCommands = { controls.commands = it },
    onReconnect = ::refreshRecentReviews,
    onSessionLost = onSessionLost,
    verifyClosure = verifyClosure,
    onRefused = onRefused,
)

internal fun AppViewModel.wireOutageSignals(liveFeed: LiveFeed): SessionOutageCollector {
    startup.status.outageSignal = { liveFeed.confirmedOutageSignal }
    reviewStore.fetches.status.outageSignal = { liveFeed.confirmedOutageSignal }
    val tracker = OutageRecoveryTracker(this, liveFeed)
    startup.status.onStateChanged = { succeeded -> tracker.onStateChanged(isCamera = true, succeeded = succeeded) }
    reviewStore.fetches.status.onStateChanged = { succeeded -> tracker.onStateChanged(isCamera = false, succeeded = succeeded) }
    val confirmFromReview: () -> Unit = {
        if (!hasUnreachableCameraLoad && !cameraStatus.refreshing && !startup.reading) {
            refreshCamerasSilently()
        }
    }
    reviewStore.fetches.onUnreachableFailure = confirmFromReview
    reviewStore.calendar.history.onUnreachableFailure = confirmFromReview
    val collector = SessionOutageCollector(liveFeed, appOutageTarget())
    startup.onEnd = {
        collector.reset()
        tracker.reset()
        remoteAccess?.outage?.reportObserved(ObservedOutage.NONE)
    }
    remoteAccess?.let { remote ->
        val networkGen = { remote.networkGeneration }
        startup.status.networkGeneration = networkGen
        reviewStore.fetches.status.networkGeneration = networkGen
    }
    return collector
}

/** Hooks a [SessionOutageCollector] uses to inspect and drive session-wide outage recovery. */
internal interface SessionOutageTarget {
    val serverUnreachable: Boolean
    val cameraLoadUnreachable: Boolean
    val reviewLoadUnreachable: Boolean
    val unconfirmedCameraTimeout: Boolean
    val cameraBusy: Boolean
    val recovering: Boolean
    val allowRouteChecks: Boolean
    fun reportUnreachable(): Job?
    fun reportReachable(): Job?
    fun clearRouteOutage()
    fun refreshCamerasSilently(): Job?
    fun refreshReviewsOnRecovery(): Job?
}

private fun AppViewModel.appOutageTarget(): SessionOutageTarget = object : SessionOutageTarget {
    override val serverUnreachable: Boolean
        get() = remoteAccess?.unreachable == true || hasUnreachableCameraLoad
    override val cameraLoadUnreachable: Boolean get() = hasUnreachableCameraLoad
    override val reviewLoadUnreachable: Boolean get() = hasUnreachableReviewLoad
    override val unconfirmedCameraTimeout: Boolean get() = isUnconfirmedCameraTimeout
    override val cameraBusy: Boolean get() = cameraStatus.refreshing || startup.reading
    override val recovering: Boolean
        get() = cameraStatus.cachedAt != null || remoteAccess?.unreachable == true || cameras is Remote.Failed
    override val allowRouteChecks: Boolean get() = allowAutomaticRouteChecks
    override fun reportUnreachable(): Job? = remoteAccess?.outage?.reportUnreachable()
    override fun reportReachable(): Job? = remoteAccess?.outage?.reportReachable()
    override fun clearRouteOutage() {
        remoteAccess?.outage?.clear()
    }
    override fun refreshCamerasSilently(): Job? = this@appOutageTarget.refreshCamerasSilently()
    override fun refreshReviewsOnRecovery(): Job? =
        reviewStore.fetches.pendingCatchUp ?: session?.api?.let(reviewStore::refreshRecent)
}

/**
 * Runs feed outage confirmation and reconnect recovery once per foreground session instead of
 * repeating those reactions in each screen.
 */
internal class SessionOutageCollector(
    private val confirmedOutageFlow: StateFlow<Int>,
    private val connectionFlow: StateFlow<FeedConnection>,
    private val reconnectedSinceOutage: () -> Boolean,
    private val target: SessionOutageTarget,
) {
    constructor(feed: LiveFeed, target: SessionOutageTarget) : this(
        confirmedOutageFlow = feed.confirmedOutageFlow,
        connectionFlow = feed.connectionFlow,
        reconnectedSinceOutage = { feed.reconnectedSinceOutage },
        target = target,
    )

    /** Increments after each feed reconnect finishes session recovery so screens can resume local playback or lookups. */
    var recoveryGeneration by mutableIntStateOf(0)
        private set

    private var job: Job? = null
    private var recoveryRetryJob: Job? = null
    private var handledSignal = 0
    internal val handledOutageSignal: Int get() = handledSignal
    private var lastConnected = false
    private var lastConnectGeneration = 0
    private var awaitingNewConnection = false

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        // Started lazily after assigning [job] so a synchronous stop() inside collection cancels it.
        val created = scope.launch(start = CoroutineStart.LAZY) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                confirmedOutageFlow.collect { signal ->
                    if (signal != 0 && signal != handledSignal) {
                        handledSignal = signal
                        confirmOutage()
                    }
                }
            }
            launch(start = CoroutineStart.UNDISPATCHED) {
                connectionFlow.collect { connection -> onConnection(this, connection) }
            }
        }
        job = created
        created.start()
    }

    fun stop() {
        recoveryRetryJob?.cancel()
        recoveryRetryJob = null
        job?.cancel()
        job = null
    }

    fun setForeground(active: Boolean, hasSession: Boolean, scope: CoroutineScope) {
        if (active && hasSession) {
            start(scope)
        } else if (!active) {
            stop()
        }
    }

    fun onSessionStarted(foreground: Boolean, scope: CoroutineScope) {
        reset()
        if (foreground) start(scope)
    }

    fun reset() {
        stop()
        handledSignal = confirmedOutageFlow.value
        val current = connectionFlow.value
        lastConnected = current.connected
        lastConnectGeneration = current.generation
        awaitingNewConnection = current.connected
    }

    suspend fun confirmOutage() {
        if (target.serverUnreachable || target.cameraBusy) return
        val routeCheck = if (target.allowRouteChecks && !target.unconfirmedCameraTimeout) {
            target.reportUnreachable()
        } else {
            null
        }
        if (routeCheck == null) {
            target.refreshCamerasSilently()
        } else {
            routeCheck.join()
            if (!target.serverUnreachable && !target.cameraBusy) {
                target.refreshCamerasSilently()
            }
        }
    }

    private suspend fun onConnection(scope: CoroutineScope, connection: FeedConnection) {
        recoveryRetryJob?.cancel()
        recoveryRetryJob = null
        if (!connection.connected) {
            lastConnected = false
            awaitingNewConnection = false
            return
        }
        val reconnected = recordConnected(connection)
        if (reconnected && !target.cameraLoadUnreachable) target.clearRouteOutage()
        val shouldRecover = shouldRecoverAfter(reconnected)
        if (!shouldRecover && !reconnected) return
        val recoveryJob = if (shouldRecover) startRecoveryRead() else null
        recoveryJob?.join()
        recoveryGeneration++
        if (target.reviewLoadUnreachable) target.refreshReviewsOnRecovery()?.join()
        if (shouldRecover && connectionFlow.value.connected && target.recovering) {
            launchRecoveryRetries(scope)
        }
    }

    private fun recordConnected(connection: FeedConnection): Boolean {
        val reconnected = !lastConnected || connection.generation != lastConnectGeneration
        if (reconnected) awaitingNewConnection = false
        lastConnected = true
        lastConnectGeneration = connection.generation
        return reconnected
    }

    private fun shouldRecoverAfter(reconnected: Boolean): Boolean =
        target.recovering && (reconnected || (!awaitingNewConnection && reconnectedSinceOutage()))

    private fun launchRecoveryRetries(scope: CoroutineScope) {
        recoveryRetryJob = scope.launch {
            var waitMs = RECOVERY_RETRY_MIN_MS
            repeat(MAX_RECOVERY_RETRIES) {
                delay(waitMs)
                if (!connectionFlow.value.connected || !target.recovering) return@launch
                val retryJob = startRecoveryRead()
                retryJob?.join()
                if (retryJob != null || !target.recovering) recoveryGeneration++
                if (target.reviewLoadUnreachable) target.refreshReviewsOnRecovery()?.join()
                waitMs = (waitMs * 2).coerceAtMost(RECOVERY_RETRY_MAX_MS)
            }
        }
    }

    private fun startRecoveryRead(): Job? = when {
        target.allowRouteChecks -> target.reportReachable() ?: target.refreshCamerasSilently()
        !target.cameraBusy -> target.refreshCamerasSilently()
        else -> null
    }

    internal companion object {
        const val RECOVERY_RETRY_MIN_MS = 5_000L
        const val RECOVERY_RETRY_MAX_MS = 15_000L
        const val MAX_RECOVERY_RETRIES = 3
    }
}

private class OutageRecoveryTracker(private val vm: AppViewModel, private val liveFeed: LiveFeed) {
    private var hadCameraOutage = false
    private var hadReviewOutage = false

    fun reset() {
        hadCameraOutage = false
        hadReviewOutage = false
        liveFeed.outageConnectGeneration = 0
    }

    fun onStateChanged(isCamera: Boolean, succeeded: Boolean) {
        val cameraUnreachable = vm.hasUnreachableCameraLoad
        val reviewUnreachable = vm.hasUnreachableReviewLoad
        if (cameraUnreachable && !hadCameraOutage) liveFeed.outageConnectGeneration = liveFeed.connectGeneration
        val recovered = succeeded && hasRecovered(isCamera, cameraUnreachable, reviewUnreachable)
        hadCameraOutage = cameraUnreachable
        hadReviewOutage = reviewUnreachable
        if (recovered) {
            liveFeed.onServerReachable()
            if (isCamera && reviewUnreachable) vm.refreshRecentReviews()
        }
        vm.remoteAccess?.let { vm.syncObservedOutage(it, succeeded = isCamera && succeeded) }
    }

    private fun hasRecovered(isCamera: Boolean, cameraUnreachable: Boolean, reviewUnreachable: Boolean): Boolean =
        if (isCamera) hadCameraOutage && !cameraUnreachable else hadReviewOutage && !reviewUnreachable
}

internal fun AppViewModel.syncObservedOutage(remote: RemoteAccess, succeeded: Boolean = false) {
    val cameraUnreachable = cameraStatus.failedResult?.isUnreachable == true && !isUnconfirmedCameraTimeout
    if (!cameraUnreachable) {
        if (succeeded && cameras is Remote.Ready) {
            remote.outage.observeReachable()
        } else {
            remote.outage.reportObserved(ObservedOutage.NONE)
        }
        return
    }
    val outage = if (hasTransportUnreachableOnCurrentNetwork) ObservedOutage.UNREACHABLE else ObservedOutage.UNCONFIRMED
    remote.outage.reportObserved(outage, remote.networkGeneration)
}

internal val Failure.canKeepCached get() = when (this) {
    // A request cut short by a route change says nothing about the data, so keep what is showing.
    Failure.Offline, Failure.Timeout, Failure.Cancelled, Failure.ServerNotFound, Failure.BadResponse, Failure.Other -> true
    is Failure.Http -> code >= 500 || code == 429
    else -> false
}

/**
 * A value a screen shows and refreshes while it is open, such as the server's
 * health. It lives in the view model, so turning the phone keeps it, and its
 * requests run in [scope], the session's, so one left over from an ended
 * session cannot sign the next one out. A failed refresh keeps the last good
 * value rather than blanking the screen.
 */
class Polled<T>(
    private val scope: CoroutineScope,
    private val onSessionLost: (UiText?) -> Unit,
    private val onManualRefresh: () -> Unit = {},
    private val onFailure: () -> Unit = {},
    private val load: suspend (FrigateApi) -> T,
) {
    val status = RefreshStatus()
    var value by mutableStateOf<Remote<T>>(Remote.Loading)
        private set

    /** True only while a user-initiated [refreshNow] is running, so periodic polls do not flash a spinner. */
    var manualRefreshing by mutableStateOf(false)
        private set

    private var activeRefresh: Job? = null

    /** Fetches every [intervalMs] until the caller is cancelled, as when its screen closes or the app goes to the background. */
    suspend fun follow(api: FrigateApi, intervalMs: Long) {
        val job = scope.launch {
            while (true) {
                ensureRefresh(api).join()
                delay(intervalMs)
            }
        }
        try {
            job.join()
        } finally {
            job.cancel()
        }
    }

    /**
     * Fetches again at once without blanking the current value, for pull to refresh.
     * If a poll is already in flight, joins it so the refresh indicator stays visible until data arrives.
     */
    fun refreshNow(api: FrigateApi): Job = scope.launch {
        manualRefreshing = true
        onManualRefresh()
        try {
            ensureRefresh(api).join()
        } finally {
            manualRefreshing = false
        }
    }

    /** Shows loading and fetches again at once, for a Retry button. */
    fun retry(api: FrigateApi): Job {
        if (value !is Remote.Ready) value = Remote.Loading
        onManualRefresh()
        return ensureRefresh(api)
    }

    /** Fetches once without starting a polling loop, for passive entry points like Settings. */
    fun fetchOnce(api: FrigateApi): Job = ensureRefresh(api)

    /** Forgets the value, for a new session. */
    fun reset() {
        activeRefresh?.cancel()
        activeRefresh = null
        manualRefreshing = false
        status.reset()
        value = Remote.Loading
    }

    private fun ensureRefresh(api: FrigateApi): Job {
        activeRefresh?.takeIf { it.isActive }?.let { return it }
        // Started once registered, so a cancelled refresh from an ended session cannot clear a newer refresh's status.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            status.begin()
            try {
                val next = loadRemote(onSessionLost) { load(api) }
                if (activeRefresh === coroutineContext[Job]) {
                    if (next is Remote.Failed) onFailure()
                    value = status.finish(value, next)
                }
            } finally {
                if (activeRefresh === coroutineContext[Job]) {
                    activeRefresh = null
                    status.end()
                }
            }
        }
        activeRefresh = job
        job.start()
        return job
    }
}

/**
 * Values fetched once per [K], such as a camera's motor controls or a day of
 * its motion, kept for the session so turning the phone or opening the screen
 * again does not ask again. A failure is kept too, so the screen can say so and
 * offer [retry]; asking for it again with [load] tries again. Only the last
 * [capacity] keys are kept.
 */
class RemoteCache<K, T>(
    private val scope: CoroutineScope,
    private val onSessionLost: (UiText?) -> Unit,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val fetch: suspend (FrigateApi, K) -> T,
) {
    private val values = mutableStateMapOf<K, Remote<T>>()
    private val running = mutableMapOf<K, Job>()

    /** Oldest first, to drop the oldest once there are more than [capacity]. */
    private val order = ArrayDeque<K>()

    /** What is known for [key]: loading until [load] finishes. */
    operator fun get(key: K): Remote<T> = values[key] ?: Remote.Loading

    /** Fetches [key] unless it is already here or on its way; null then. A failed one is fetched again. */
    fun load(api: FrigateApi, key: K): Job? {
        if (values[key] is Remote.Ready || running[key]?.isActive == true) return null
        return start(api, key)
    }

    /** Shows loading for [key] and fetches it again, even when one is on its way. */
    fun retry(api: FrigateApi, key: K): Job {
        running[key]?.cancel()
        return start(api, key)
    }

    /** Forgets everything and stops what is on its way, for a new session. */
    fun reset() {
        running.values.forEach { it.cancel() }
        running.clear()
        values.clear()
        order.clear()
    }

    private fun start(api: FrigateApi, key: K): Job {
        values[key] = Remote.Loading
        order.remove(key)
        order.addLast(key)
        while (order.size > capacity) {
            val oldest = order.removeFirst()
            running.remove(oldest)?.cancel()
            values.remove(oldest)
        }
        // Started once registered, so a fetch that finishes at once still finds itself the owner.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = loadRemote(onSessionLost) { fetch(api, key) }
            // A reset or a newer retry meanwhile owns the key now.
            if (running[key] === coroutineContext[Job]) {
                values[key] = result
                running.remove(key)
            }
        }
        running[key] = job
        job.start()
        return job
    }

    private companion object {
        const val DEFAULT_CAPACITY = 16
    }
}

/** Check before either a response or its error can affect a session on a newer route. */
internal suspend fun <T> onCurrentRoute(ready: () -> Int?, generation: () -> Int? = ready, read: suspend () -> T): T {
    val started = generation()
    val previousReady = ready()
    val context = kotlinx.coroutines.currentCoroutineContext()
    fun ensureCurrent() {
        context.ensureActive()
        if (ready() != previousReady) throw kotlinx.coroutines.CancellationException("Route changed")
    }
    val value = try {
        read()
    } catch (e: java.io.IOException) {
        ensureCurrent()
        if (e is com.jtn.frigateviewer.data.AuthException && generation() != started) {
            throw java.net.SocketException("Route changed before sign-in could be verified")
        }
        throw e
    }
    ensureCurrent()
    return value
}

internal suspend fun <T> com.jtn.frigateviewer.tunnel.RemoteAccess?.onCameraRoute(read: suspend () -> T) =
    onCurrentRoute({ this?.readyGeneration }, { this?.routeGeneration }, read)

/** Share one profile read between controls and the camera list until the session or validated route changes. */
internal class CameraProfile(
    private val scope: CoroutineScope,
    private val loadRole: (Deferred<Remote<Profile>>) -> Unit,
    private val read: suspend (FrigateApi, Boolean) -> Remote<Profile>,
) {
    private var pending: Deferred<Remote<Profile>>? = null
    private var retryable = false

    fun load(api: FrigateApi, quickRead: Boolean = true): Deferred<Remote<Profile>> {
        pending?.takeUnless { retryable }?.let { return it }
        retryable = false
        return scope.async { read(api, quickRead).also { retryable = it is Remote.Failed } }.also {
            pending = it
            loadRole(it)
        }
    }

    /** Awaits [pendingProfile] (or loads one), falling back to a full read timeout if config answered and quick profile timed out. */
    suspend fun resolveForConfig(
        api: FrigateApi,
        configReady: Boolean,
        pendingProfile: Deferred<Remote<Profile>>?,
    ): Remote<Profile> {
        val initial = (pendingProfile ?: load(api, quickRead = !configReady)).await()
        return if (configReady && initial == Remote.Failed(Failure.Timeout)) {
            load(api, quickRead = false).await()
        } else {
            initial
        }
    }

    fun reset() {
        pending?.cancel()
        pending = null
    }
}
