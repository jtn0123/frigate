package com.jtn.frigateviewer.ui

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.HealthFallback
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.MotionBucket
import com.jtn.frigateviewer.data.PtzInfo
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.SignIn
import com.jtn.frigateviewer.data.health
import com.jtn.frigateviewer.data.motionActivity
import com.jtn.frigateviewer.data.profile
import com.jtn.frigateviewer.data.ptzInfo
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.RouteDecision
import com.jtn.frigateviewer.tunnel.TunnelLog
import com.jtn.frigateviewer.tunnel.TunnelStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppViewModel(
    saved: SavedStateHandle,
    private val store: SettingsStore,
    signIn: SignIn = SignIn(store.routes),
    internal val media: MediaFiles? = null,
    /** The WireGuard tunnel used away from home; null where there is none, as in tests. */
    val remoteAccess: RemoteAccess? = null,
    /** Each camera's latest picture. */
    snapshots: Snapshots = Snapshots(),
    /** Where clips are saved: in the background on a phone; in process, when null, as in tests. */
    clipJobs: ClipJobs? = null,
    trustedRoute: (Session, String) -> Boolean = Session::trustedRoute,
    elapsed: () -> Long = SystemClock::elapsedRealtime,
    isMainThread: () -> Boolean = ::isAndroidMainThread,
    /** Sign-in checks for Settings; the app's own also goes to logcat in debug builds. */
    val authHistory: TunnelLog = TunnelLog(capacity = AUTH_HISTORY_ENTRIES),
) : ViewModel() {

    internal val images = SessionImageLoader().also(::addCloseable)
    internal val sessions = SessionController(
        scope = viewModelScope,
        store = store,
        signIn = signIn,
        remoteAccess = remoteAccess,
        trustedRoute = trustedRoute,
        isMainThread = isMainThread,
        authHistory = authHistory,
        isLocked = { locked },
        callbacks = sessionCallbacks(),
    )

    /** False until settings load, so the login screen does not flash on start. */
    val loaded get() = sessions.loaded
    val session get() = sessions.session
    val savedSettings get() = sessions.savedSettings
    internal val alertPreferences get() = store.alerts

    internal val startup = CameraStartup(store.startup, snapshots) { refreshCameras(null, silent = true) }
    val snapshots get() = startup.snapshots

    val nav = Navigator(saved) { if (it is Overlay.CameraReviews) restoreReviewFilters(it) }

    val cameraStatus get() = startup.status
    private var cameraRead = 0
    private var cameraRefreshPending = false
    val cameras get() = startup.cameras

    /** Runs work in the current session's job, read again at each launch. */
    internal val sessionScope get() = sessions.sessionScope

    internal val historicalEvents = HistoricalEvents(sessionScope, sessions::sessionLost)
    val restoringEvents get() = historicalEvents.loading

    internal val reviewStore =
        ReviewStore(sessionScope, elapsed = elapsed, onMark = historicalEvents::mark, onSessionLost = sessions::sessionLost)
    val reviews get() = reviewStore.reviews
    val refreshingReviews get() = reviewStore.refreshing
    var severity by reviewStore::severity
    var cameraFilter by reviewStore::cameraFilter
    val filteredReviews get() = reviewStore.filtered
    val reviewCounts get() = reviewStore.counts
    val unreviewedAlerts get() = reviewStore.unreviewedAlerts
    val reviewMessage get() = reviewStore.message

    /** Each camera's unreviewed count and latest item, worked out once per change of the list. */
    fun reviewSummary(camera: String): CameraSummary = reviewStore.summaries[camera] ?: CameraSummary.NONE

    fun reviewMessageShown() = reviewStore.messageShown()

    /** Clips being saved and snapshots being shared. */
    private val savedClips = Clips(sessionScope, onSessionLost = sessions::sessionLost, media, clipJobs ?: media?.let(::ScopedClipJobs))
    private val inMemoryClips = Clips(sessionScope, onSessionLost = sessions::sessionLost, media)
    val clips get() = if (unsavedSession) inMemoryClips else savedClips

    /** The server can find tracked objects from a description. */
    var semanticSearch by mutableStateOf(false)
        private set

    /** Switching cameras' detection and recording, and moving PTZ cameras, for admins. */
    val controls = CameraControl(sessionScope)

    private val profiles = CameraProfile(sessionScope, controls::loadRole) { api, quickRead ->
        val account = savedSettings.username
        load { remoteAccess.onCameraRoute { api.profile(quickRead) } }.forAccount(account)
    }

    /** Searching past the last 24 hours; kept while its results are opened. */
    val search = ReviewSearch(sessionScope, onSessionLost = sessions::sessionLost)

    private val healthFallback = HealthFallback(elapsed)

    /** Enabled map from the latest live `/api/config` before the `ui.dashboard` filter; null until confirmed. */
    private var configCameraEnabled by mutableStateOf<Map<String, Boolean>?>(null)

    /** The server's health, refreshed while its screen is open. */
    val health = Polled(
        sessionScope,
        onSessionLost = sessions::sessionLost,
        onManualRefresh = healthFallback::reset,
        onFailure = { healthRestart.onHealthPollFailed() },
    ) { api ->
        api.health(
            cameraEnabled = configCameraEnabled,
            allowedCameras = controls.allowedCameras,
            endpointFallback = healthFallback,
        ).also(healthRestart::onHealthUpdated)
    }

    /** Bucketed server health history for sparklines, fetched on a slow cadence while Server health is open. */
    val healthHistory = HealthHistoryHolder(sessionScope, elapsed)

    /** Admin-initiated Frigate restart state on Server health (no auto-retry). */
    val healthRestart = HealthRestartHolder(sessionScope, sessions::sessionLost, elapsed)

    /** Each camera's motion for a timeline's day. */
    val motion = RemoteCache<MotionRange, List<MotionBucket>>(sessionScope, onSessionLost = sessions::sessionLost) { api, range ->
        api.motionActivity(range.camera, range.from, range.to, range.scaleSeconds)
    }

    /** What each PTZ camera's motor can do. */
    val ptz = RemoteCache<String, PtzInfo>(sessionScope, onSessionLost = sessions::sessionLost) { api, camera -> api.ptzInfo(camera) }

    /** go2rtc streams; null when unknown, in which case live video is attempted anyway. */
    private var liveStreams by mutableStateOf<Set<String>?>(null)

    /** Frigate's version, or why it could not be read, for Settings. */
    var serverVersion by mutableStateOf<Remote<String>>(Remote.Loading)
        private set

    val loginError get() = sessions.loginError
    val loggingIn get() = sessions.loggingIn
    fun clearLoginError() = sessions.form.clearLoginError()

    val authState: AuthState get() = sessions.authState
    val canReplaceKey get() = sessions.canReplaceKey
    val unsavedSession get() = sessions.unsavedSession
    val refusedResource: AuthResource? get() = sessions.refusedResource

    fun resourceNoticeShown() {
        sessions.refusedResource = null
    }

    fun foreground(active: Boolean) = sessions.foreground(active)
    fun replaceSavedSession() = sessions.replaceSavedSession()
    fun retryAuth() = sessions.retryAuth()

    internal val form get() = sessions.form
    val pendingCertificate get() = sessions.pendingCertificate
    val pendingHttpLogin get() = sessions.pendingHttpLogin

    fun login(
        url: String,
        user: String,
        password: String,
        selfSignedCert: Boolean,
        trustedFingerprint: String? = null,
        consentKey: String? = null,
    ) = sessions.form.login(url, user, password, selfSignedCert, trustedFingerprint, consentKey)

    fun trustCertificate() = sessions.form.trustCertificate()
    fun rejectCertificate() = sessions.form.rejectCertificate()
    fun allowHttpLogin() = sessions.form.allowHttpLogin()

    internal val networkConsent get() = sessions.networkConsent

    internal fun trustNetwork(key: String) = sessions.trustNetwork(key)

    fun rejectHttpLogin() = sessions.form.rejectHttpLogin()

    /** Verify the current credential before acting on a background refusal. */
    internal fun openExpiredAlert(generation: Long) = sessions.openExpiredAlert(generation)

    fun leaveReconnectingSession() = sessions.signOut.leaveReconnectingSession()

    /** Signs out here and, best effort, on the server. */
    fun logout() = sessions.signOut.logout()

    fun chooseCameraStream(camera: String, stream: String) {
        sessions.updateSettings { it.copy(cameraStreams = it.cameraStreams + (camera to stream)) }
    }

    fun toggleGridColumns() {
        sessions.updateSettings { it.copy(gridColumns = if (it.gridColumns == 1) 2 else 1) }
    }

    fun setMarkReviewedOnOpen(enabled: Boolean) {
        sessions.updateSettings { it.copy(markReviewedOnOpen = enabled) }
    }

    fun setTrackReviews(enabled: Boolean) {
        sessions.updateSettings { it.copy(trackReviews = enabled) }
    }

    /** The color theme, kept through signing out like the server's address. */
    val theme: AppTheme get() = AppTheme.byId(savedSettings.theme)

    fun setTheme(theme: AppTheme) {
        sessions.updateSettings { it.copy(theme = theme.id) }
    }

    /** Kept here, not in the activity, so recreating the activity does not lock the app again. */
    val lock = AppLock()

    internal val locked get() = appLock && lock.locked

    /** Whether to ask for unlocking; like the theme, it is kept through signing out. */
    val appLock: Boolean get() = savedSettings.appLock

    fun setAppLock(enabled: Boolean) {
        sessions.updateSettings { it.copy(appLock = enabled) }
    }

    /** Whether to show review status; off for people who browse activity without reviewing it. */
    val trackReviews: Boolean get() = if (session != null) savedSettings.trackReviews else true

    /** Saves a preference change; the session keeps its client because only preferences changed. */
    var settingsSaveFailed: Boolean
        get() = sessions.settingsSaveFailed
        internal set(value) {
            sessions.settingsSaveFailed = value
        }

    private var cameraLoad: Job? = null
    private var cameraPath: RouteDecision? = null

    fun refreshCameras(): Job? = refreshCameras(null)

    internal fun refreshCameras(verified: LoginConfig?, silent: Boolean = false): Job? {
        val api = session?.api
        val path = sessions.checks.route()
        if (api == null || path.status == TunnelStatus.Inactive) return null
        val waitingOnRoute = remoteAccess?.routeReady == false && path == cameraPath
        // Joins a read still waiting for its answer. One that has shown its answer can still be
        // saving it for the next start, and a retry then has to ask again.
        val answerPending = !cameraRefreshPending && startup.reading && cameraLoad?.isActive == true
        if (waitingOnRoute && authState == AuthState.READY && answerPending) {
            if (!silent) cameraStatus.begin()
            return cameraLoad
        }
        if (path != cameraPath) cameraLoad?.cancel()
        cameraPath = path
        return startCameraRead(api, path, verified, silent)?.also { cameraLoad = it }
    }

    private fun startCameraRead(api: FrigateApi, path: RouteDecision, verified: LoginConfig?, silent: Boolean): Job? {
        val read = ++cameraRead
        startup.readStarted(silent)
        cameraRefreshPending = !path.isSettled || authState != AuthState.READY
        if (cameraRefreshPending) return null
        return sessionScope.launch {
            val pendingProfile = if (startup.cameras is Remote.Ready) profiles.load(api, quickRead = true) else null
            val config = verified?.onRoute(path)?.let { Remote.Ready(it) } ?: remote { remoteAccess.onCameraRoute(api::quickConfig) }
            val profile = if (startup.needsProfile(config)) profiles.resolveForConfig(api, config is Remote.Ready, pendingProfile) else null
            if (read != cameraRead) return@launch
            if (path != sessions.checks.route()) {
                refreshCameras(null, silent)
                return@launch
            }
            if (config is Remote.Failed && config.failure.endsSession) sessions.sessionLost(config.failure.signInReason)
            if (config is Remote.Ready) {
                sessions.checks.refreshWindow(config.value.refreshSeconds, sessions.isForeground)
                liveStreams = config.value.liveStreams
                configCameraEnabled = config.value.cameraEnabled
                reviewStore.objectAttributes = config.value.objectAttributes
                semanticSearch = config.value.semanticSearch
            }
            session?.settings?.let { startup.update(it, config, profile, sessions.isForeground) }
        }
    }

    /** The server's live feed; [App] follows it while the app is on screen. */
    val feed = sessionLiveFeed(
        onSessionLost = { sessions.sessionLost(null) },
        verifyClosure = sessions.checks::verifyFeedClosure,
        onRefused = { sessions.refusedResource = AuthResource.FEED },
    )
    internal val outageCollector: SessionOutageCollector = wireOutageSignals(feed)

    /** Fetches the whole review list, as pull to refresh and Retry do. */
    fun refreshReviews() {
        session?.api?.let(reviewStore::refresh)
    }

    /** Catches up with reviews changed lately, after a reconnect or while the live feed is down. */
    fun refreshRecentReviews() {
        session?.api?.let(reviewStore::refreshRecent)
    }

    fun hasLiveVideo(camera: Camera): Boolean = liveStreams?.contains(camera.primaryStream) ?: true

    fun cameraByName(name: String): Camera? = (cameras as? Remote.Ready)?.value?.firstOrNull { it.name == name }

    fun cameraLabel(name: String): String = cameraByName(name)?.label ?: name

    fun reviewsFor(camera: String): List<ReviewItem> = reviewStore.forCamera(camera)

    /** The current version of a review item, or the last one seen when it has left the list. */
    fun reviewById(id: String): ReviewItem? = reviewStore.byId(id) ?: historicalEvents.find(id)

    fun openEvent(item: ReviewItem) {
        historicalEvents.remember(item)
        nav.push(Overlay.Event(item.id))
        session?.let { reviewStore.opened(it.api, item, it.settings) }
    }

    /** Replaces the open event with another (previous or next) without growing the back stack. */
    fun showEvent(item: ReviewItem) {
        historicalEvents.remember(item)
        nav.replace(Overlay.Event(item.id))
        session?.let { reviewStore.opened(it.api, item, it.settings) }
    }

    fun chooseReviewSeverity(value: Severity) {
        severity = value
        if (nav.overlays.lastOrNull() !is Overlay.CameraReviews) sessions.updateSettings { it.copy(reviewSeverity = value) }
    }

    fun markAllReviewed() {
        session?.api?.let { reviewStore.markReviewed(it, filteredReviews, undoable = true) }
    }

    fun markReviewed(item: ReviewItem) = swipeReviewed(item)

    /** Marks [item] reviewed from a swipe, offering to undo it. */
    fun swipeReviewed(item: ReviewItem) {
        session?.api?.let { reviewStore.markReviewed(it, listOf(item), undoable = true) }
    }

    fun undoReview(notice: ReviewNotice) {
        session?.api?.let { reviewStore.undo(it, notice) }
    }

    fun showReviews(camera: String?, severity: Severity) = openReviewTab(camera, severity)

    fun sessionRefused(refused: Session) = sessions.sessionRefused(refused)

    private fun loadVersion() {
        val api = session?.api ?: return
        serverVersion = Remote.Loading
        sessionScope.launch { serverVersion = load(api::version) }
    }

    private suspend fun <T> load(block: suspend () -> T): Remote<T> = loadRemote(sessions::sessionLost, block)

    private fun sessionCallbacks(): SessionCallbacks = object : SessionCallbacks {
        override fun onSessionClientChanged() = images.clear()

        override fun onAppLockChanged(settings: ServerSettings, scope: CoroutineScope) {
            startup.attachPictures(settings, scope)
        }

        override fun onSessionStarted(started: StartedSession) {
            historicalEvents.clear()
            configCameraEnabled = null
            startup.begin(started.settings, started.cached, started.scope)
            outageCollector.onSessionStarted(started.foreground, started.scope)
            reviewStore.reset(started.settings.reviewSeverity)
            resumeCameraReviews()
            profiles.reset()
            // Read at once for the controls, even when the camera list cannot be.
            session?.let { profiles.load(it.api) }
            refreshCameras(started.verified, silent = started.cached != null)
            refreshReviews()
            loadVersion()
            session?.let { nav.resumeReview(reviewStore, it) }
            session?.api?.let { api ->
                nav.overlays.filterIsInstance<Overlay.Event>().forEach { historicalEvents.restore(api, it.reviewId) }
            }
        }

        override suspend fun onSessionEnded() {
            startup.end()
            // Thumbnails and shared snapshots stay on this phone no longer than the session.
            media?.clearCaches()
            historicalEvents.clear()
            savedClips.reset()
            inMemoryClips.reset()
            search.reset()
            controls.reset()
            profiles.reset()
            configCameraEnabled = null
            healthFallback.reset()
            health.reset()
            healthHistory.reset()
            healthRestart.reset()
            motion.reset()
            ptz.reset()
            nav.clear()
            nav.forgetReview()
            nav.tab = Tab.CAMERAS
        }

        override fun onNewVisit() = feed.newVisit()

        override fun onForegroundEnter(wasActive: Boolean) {
            if (!wasActive && cameraStatus.cachedAt != null && !startup.reading) refreshCameras(null, silent = true)
        }

        override fun onForegroundExit() {
            startup.cancelRetry()
        }

        override fun onForegroundChanged(active: Boolean, hasSession: Boolean, scope: CoroutineScope) {
            outageCollector.setForeground(active, hasSession, scope)
        }

        override fun onRetryVerified() {
            if (cameras is Remote.Failed) refreshCameras()
            if (reviews is Remote.Failed) refreshReviews()
            if (serverVersion is Remote.Failed) loadVersion()
        }

        override fun onVerificationValid() {
            if (cameraRefreshPending) resumeCameraRead()
        }
    }

    init {
        remoteAccess?.let { access ->
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                access.observeCameraRoutes(
                    currentSession = { session },
                    cancelStaleReads = {
                        cameraLoad?.cancel()
                        profiles.reset()
                    },
                ) { path, newlyReady ->
                    networkConsent.refresh()
                    if (path.status == TunnelStatus.Inactive) return@observeCameraRoutes
                    if (newlyReady) startup.snapshots.routeChanged()
                    if (sessions.isForeground && path.status is TunnelStatus.ServerRoute && authState == AuthState.RECONNECT) {
                        sessions.retryAuth("ROUTE")
                    }
                    resumeCameraRead()
                    if (!path.isSettled || authState != AuthState.READY) return@observeCameraRoutes
                    if (serverVersion is Remote.Failed) loadVersion()
                    refreshRecentReviews()
                }
            }
        }
        sessions.start()
    }
}

/** A camera's motion between [from] and [to] (epoch seconds), in slices of [scaleSeconds]. */
data class MotionRange(val camera: String, val from: Long, val to: Long, val scaleSeconds: Int)

internal suspend fun RemoteAccess.observeCameraRoutes(
    currentSession: () -> Session?,
    cancelStaleReads: () -> Unit,
    io: CoroutineDispatcher = Dispatchers.IO,
    update: (RouteDecision, Boolean) -> Unit,
) {
    var previousReady = readyGeneration
    routeDecision.drop(1).collect { decision ->
        val ready = readyGeneration
        val newlyReady = decision.routeReady && ready != previousReady
        if (newlyReady && decision.status != TunnelStatus.Inactive) cancelStaleReads()
        val owner = currentSession()
        if (owner != null && decision.status != TunnelStatus.Inactive) {
            // A TLS close can write to the network. Await it in this single StateFlow
            // collector so a burst retains only the latest decision while the pool drains.
            withContext(io) { owner.client.connectionPool.evictAll() }
            if (routeDecision.value != decision || currentSession() !== owner) return@collect
        }
        if (decision.routeReady) previousReady = ready
        update(decision, newlyReady)
    }
}
