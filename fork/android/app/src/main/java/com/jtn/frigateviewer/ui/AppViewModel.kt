package com.jtn.frigateviewer.ui

import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.MotionBucket
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.ProtectedRequests
import com.jtn.frigateviewer.data.PtzInfo
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.RenewalWriter
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerConfig
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.SignIn
import com.jtn.frigateviewer.data.SignOutReason
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.StorageState
import com.jtn.frigateviewer.data.cleartextAccess
import com.jtn.frigateviewer.data.freshProfile
import com.jtn.frigateviewer.data.motionActivity
import com.jtn.frigateviewer.data.profile
import com.jtn.frigateviewer.data.ptzInfo
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.data.review
import com.jtn.frigateviewer.data.updateSession
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.RouteDecision
import com.jtn.frigateviewer.tunnel.TunnelLog
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.IOException
import java.util.Base64
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * A self-signed certificate waiting for the user to trust it before the
 * password is sent. Not a data class, so the password never appears in
 * `toString()` and so in a log or crash report.
 */
class PendingCertificate(
    val fingerprint: String,
    /** A different certificate was trusted for this server before. */
    val changed: Boolean,
    internal val url: String,
    internal val user: String,
    internal val password: String,
) {
    override fun toString() = "PendingCertificate(fingerprint=$fingerprint, changed=$changed, url=$url)"
}

/**
 * A sign-in over plain HTTP to a private or shared address, waiting for the user to agree before the password is sent.
 * Not a data class, so the password never appears in `toString()`.
 */
class PendingHttpLogin(
    val host: String,
    internal val url: String,
    internal val user: String,
    internal val password: String,
    internal val networkKey: String,
    internal val kind: com.jtn.frigateviewer.data.NetworkKind,
) {
    override fun toString() = "PendingHttpLogin(host=$host, url=$url)"
}

class AppViewModel(
    saved: SavedStateHandle,
    private val store: SettingsStore,
    private val signIn: SignIn = SignIn(store.routes),
    internal val media: MediaFiles? = null,
    /** The WireGuard tunnel used away from home; null where there is none, as in tests. */
    val remoteAccess: RemoteAccess? = null,
    /** Each camera's latest picture. */
    snapshots: Snapshots = Snapshots(),
    /** Where clips are saved: in the background on a phone; in process, when null, as in tests. */
    clipJobs: ClipJobs? = null,
    private val trustedRoute: (Session, String) -> Boolean = Session::trustedRoute,
    elapsed: () -> Long = SystemClock::elapsedRealtime,
    isMainThread: () -> Boolean = ::isAndroidMainThread,
    /** Sign-in checks for Settings; the app's own also goes to logcat in debug builds. */
    val authHistory: TunnelLog = TunnelLog(capacity = AUTH_HISTORY_ENTRIES),
) : ViewModel() {

    /** False until settings load, so the login screen does not flash on start. */
    var loaded by mutableStateOf(false)
        private set
    internal val images = SessionImageLoader().also(::addCloseable)
    private val viewerSettings = ViewerSettings(viewModelScope, images::clear)
    private var currentSession by viewerSettings::session
    val session get() = currentSession
    val savedSettings get() = viewerSettings.saved
    internal val alertPreferences get() = store.alerts

    internal val startup = CameraStartup(store.startup, snapshots) { refreshCameras(null, silent = true) }
    val snapshots get() = startup.snapshots

    val nav = Navigator(saved) { if (it is Overlay.CameraReviews) restoreReviewFilters(it) }

    val cameraStatus get() = startup.status
    private var cameraRead = 0
    private var cameraRefreshPending = false
    val cameras get() = startup.cameras

    /**
     * The signed-in session's work. It is cancelled when the session ends, so
     * a request still running from it cannot sign out or change the next one.
     */
    private var sessionJob = SupervisorJob(viewModelScope.coroutineContext.job)

    /** Runs work in the current session's [sessionJob], read again at each launch. */
    internal val sessionScope = object : CoroutineScope {
        override val coroutineContext: CoroutineContext get() = viewModelScope.coroutineContext + sessionJob
    }

    internal val historicalEvents = HistoricalEvents(sessionScope, ::sessionLost)
    val restoringEvents get() = historicalEvents.loading

    internal val reviewStore = ReviewStore(sessionScope, elapsed = elapsed, onMark = historicalEvents::mark, onSessionLost = ::sessionLost)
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
    private val savedClips = Clips(sessionScope, onSessionLost = ::sessionLost, media, clipJobs ?: media?.let(::ScopedClipJobs))
    private val inMemoryClips = Clips(sessionScope, onSessionLost = ::sessionLost, media)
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
    val search = ReviewSearch(sessionScope, onSessionLost = ::sessionLost)

    /** The server's health, refreshed while its screen is open. */
    val health = Polled(sessionScope, onSessionLost = ::sessionLost) { it.stats() }

    /** Each camera's motion for a timeline's day. */
    val motion = RemoteCache<MotionRange, List<MotionBucket>>(sessionScope, onSessionLost = ::sessionLost) { api, range ->
        api.motionActivity(range.camera, range.from, range.to, range.scaleSeconds)
    }

    /** What each PTZ camera's motor can do. */
    val ptz = RemoteCache<String, PtzInfo>(sessionScope, onSessionLost = ::sessionLost) { api, camera -> api.ptzInfo(camera) }

    /** go2rtc streams; null when unknown, in which case live video is attempted anyway. */
    private var liveStreams by mutableStateOf<Set<String>?>(null)

    /** Frigate's version, or why it could not be read, for Settings. */
    var serverVersion by mutableStateOf<Remote<String>>(Remote.Loading)
        private set

    val loginError get() = form.loginError
    val loggingIn get() = form.loggingIn
    fun clearLoginError() = form.clearLoginError()

    private val checks = SessionVerifier(
        sessionScope,
        remoteAccess,
        { session },
        trustedRoute,
        ::authEvent,
        ::verificationFinished,
        { renewal?.retry() },
        isMainThread,
    )
    var authState: AuthState
        get() = checks.authState
        private set(value) {
            checks.authState = value
        }
    private var storageFailures by mutableStateOf(0)
    val canReplaceKey get() = storageFailures >= STORAGE_RECOVERY_ATTEMPTS
    val unsavedSession get() = session != null && savedSettings.generation == UNSAVED_GENERATION
    private var endWrite: Job? = null
    private var clearOutstanding = false
    private var retryJob: Job? = null
    private var retryDelay = INITIAL_RETRY_MS
    private var renewal: RenewalWriter? = null
    private var pendingEnd: PendingEnd? = null
    private var retriedPlayback = false
    private var protectedRequests: ProtectedRequests? = null
    var refusedResource by mutableStateOf<AuthResource?>(null)
        private set

    fun resourceNoticeShown() {
        refusedResource = null
    }

    private var foreground = false
    private var wasForeground = false

    private fun authEvent(code: String) = authHistory.add(code)

    private val reader = SavedSessionReader(viewModelScope, store) { settings ->
        if (!loaded) {
            restoreStored(settings)
        } else {
            val current = session
            if (current == null) {
                viewerSettings.disconnected = settings
            } else if (settings.canResume && current.settings.sameSession(settings)) {
                if (!current.canReuseClient(settings)) {
                    startSession(settings)
                    return@SavedSessionReader
                }
                if (settings.token.isNotEmpty() && renewal?.observed(settings.token) == true) current.adoptToken(settings.token)
                val trustChanged = settings.trustedNetworks != current.settings.trustedNetworks
                viewerSettings.apply(current, settings) { startup.attachPictures(settings, sessionScope) }
                if (trustChanged) {
                    networkConsent.refresh()
                    retryAuth()
                }
            }
        }
    }

    private suspend fun restoreStored(settings: ServerSettings) {
        viewerSettings.disconnected = settings
        authEvent("READ_${settings.storage.name}")
        if (!settings.canResume) store.startup.sweepUnavailable(store.settings)
        if (settings.storage != StorageState.READY) {
            storageFailures = if (settings.storage == StorageState.UNREADABLE) storageFailures + 1 else 0
            authState = AuthState.STORAGE_RETRY
            return
        }
        authState = AuthState.READY
        form.loginError = settings.reason.message
        if (settings.canResume) startSession(settings, cached = store.startup.restore(settings))
        loaded = true
    }

    fun foreground(active: Boolean) {
        val wasActive = foreground
        foreground = active
        if (active) {
            authEvent(if (wasForeground) "WARM_START" else "FIRST_FOREGROUND")
            wasForeground = true
            protectedRequests?.reset()
            feed.newVisit()
            retriedPlayback = false
            if (!wasActive && cameraStatus.cachedAt != null && !startup.reading) refreshCameras(null, silent = true)
            renewal?.retry(onForeground = !wasActive)
            if (clearOutstanding) clearExplicitly()
            if (pendingEnd != null || authState == AuthState.STORAGE_RETRY || authState == AuthState.RECONNECT) retryAuth("FOREGROUND")
        } else {
            retryJob?.cancel()
            startup.cancelRetry()
        }
        outageCollector.setForeground(active, session != null, sessionScope)
        checks.scheduleKeepAlive(foreground)
    }

    fun replaceSavedSession() {
        if (authState != AuthState.STORAGE_RETRY || !canReplaceKey) return
        authState = AuthState.VERIFYING
        reader.replaceKey { reason ->
            if (reason == null) {
                authEvent("KEY_RESET_FAILED")
                authState = AuthState.STORAGE_RETRY
            } else {
                loaded = true
                authState = AuthState.READY
                form.loginError = reason.message
            }
        }
    }

    private fun scheduleRetry() {
        retryJob?.cancel()
        if (!foreground) return
        val wait = retryDelay
        retryDelay = (retryDelay * 2).coerceAtMost(MAX_RETRY_MS)
        retryJob = viewModelScope.launch {
            delay(wait)
            if (clearOutstanding) clearExplicitly()
            if (pendingEnd != null || authState == AuthState.RECONNECT) retryAuth("BACKOFF")
        }
    }

    fun retryAuth() = retryAuth("RETRY")

    private fun retryAuth(trigger: String) {
        pendingEnd?.let { ending ->
            finishEnd(ending)
            return
        }
        if (authState == AuthState.STORAGE_RETRY) {
            authState = AuthState.VERIFYING
            reader.start()
        } else {
            retriedPlayback = false
            protectedRequests?.reset()
            feed.newVisit()
            if (trigger == "RETRY" && checks.route().status !is TunnelStatus.ServerRoute) remoteAccess?.check(reusePending = true)
            session?.let { current ->
                val verification = checks.start(current, AuthResource.API, trigger)
                sessionScope.launch {
                    if (verification.await()) {
                        if (cameras is Remote.Failed) refreshCameras()
                        if (reviews is Remote.Failed) refreshReviews()
                        if (serverVersion is Remote.Failed) loadVersion()
                    }
                }
            }
        }
    }

    internal val form = ViewerLogin(viewModelScope, signIn, { savedSettings }, checks::route, remoteAccess) { result, route ->
        startSession(saveLogin(result.settings), LoginConfig(result.config, route))
    }
    val pendingCertificate get() = form.pendingCertificate
    val pendingHttpLogin get() = form.pendingHttpLogin
    fun login(
        url: String,
        user: String,
        password: String,
        selfSignedCert: Boolean,
        trustedFingerprint: String? = null,
        consentKey: String? = null,
    ) = form.login(url, user, password, selfSignedCert, trustedFingerprint, consentKey)

    private suspend fun saveLogin(settings: ServerSettings): ServerSettings {
        // No delayed unconditional clear may join the DataStore queue behind this new login.
        val stillNeedsClear = clearOutstanding
        clearOutstanding = false
        endWrite?.cancelAndJoin()
        return try {
            store.save(settings)
        } catch (_: IOException) {
            authEvent("SAVE_FAILED")
            clearOutstanding = stillNeedsClear
            if (clearOutstanding) scheduleRetry()
            settings.copy(
                generation = UNSAVED_GENERATION,
                gridColumns = settings.columnsForLogin(savedSettings),
                reason = SignOutReason.NONE,
                storage = StorageState.READY,
            )
        }
    }

    fun trustCertificate() = form.trustCertificate()
    fun rejectCertificate() = form.rejectCertificate()
    fun allowHttpLogin() = form.allowHttpLogin()

    internal val networkConsent = NetworkConsent(sessionScope, { session }, checks::route, store.routes)

    internal fun trustNetwork(key: String) = networkConsent.confirm(key) {
        if (!locked) updateSettings(onFailure = { networkConsent.failed(key) }) { it.copy(trustedNetworks = it.trustedNetworks + key) }
    }

    fun rejectHttpLogin() = form.rejectHttpLogin()

    /** Verify the current credential before acting on a background refusal. */
    internal fun openExpiredAlert(generation: Long) {
        val current = session ?: return
        if (!locked && current.settings.generation == generation && current.settings.alertLoginRequired) {
            retryAuth("ALERT")
        }
    }

    fun leaveReconnectingSession() {
        endWrite?.cancel()
        pendingEnd = null
        sessionJob.cancel()
        clearOutstanding = true
        authState = AuthState.VERIFYING
        clearExplicitly(leave = true)
    }

    private fun clearExplicitly(leave: Boolean = false) {
        if (!leave && endWrite?.isActive == true) return
        endWrite = viewModelScope.launch {
            try {
                store.clearSession()
                clearOutstanding = false
            } catch (_: IOException) {
                authEvent("CLEAR_RETRY")
                scheduleRetry()
            }
            if (leave) showLogin(SignOutReason.NONE)
        }
    }

    /** Signs out here and, best effort, on the server. */
    fun logout() {
        session?.let { current ->
            val logoutSession = current.isolated()
            viewModelScope.launch {
                try {
                    logoutSession.api.logout()
                } catch (_: IOException) {
                    // Unreachable: the token still expires on its own.
                }
            }
        }
        leaveReconnectingSession()
    }

    /** Forgets the session here, keeping the address for signing in again. */
    private fun endSession(
        reason: SignOutReason = SignOutReason.NONE,
        checkedRoute: RouteDecision? = null,
        checkedToken: String? = null,
    ) {
        if (pendingEnd != null) return
        val current = session ?: return
        finishEnd(PendingEnd(reason, current.settings.copy(token = checkedToken ?: current.token), checkedRoute))
    }

    private fun finishEnd(ending: PendingEnd) {
        if (pendingEnd === ending && endWrite?.isActive == true) return
        val (reason, expected, checkedRoute) = ending
        pendingEnd = ending
        authState = AuthState.VERIFYING
        sessionJob.cancel()
        endWrite = viewModelScope.launch {
            val cleared = try {
                expected.generation == UNSAVED_GENERATION || store.clearSession(reason, expected) {
                    pendingEnd === ending && (checkedRoute == null || (checks.route() == checkedRoute && session?.token == expected.token))
                }
            } catch (_: IOException) {
                authState = AuthState.RECONNECT
                scheduleRetry()
                authEvent("CLEAR_RETRY")
                return@launch
            }
            pendingEnd = null
            if (!cleared) {
                // A widget renewed between the profile reply and the DataStore transaction.
                currentSession = null
                loaded = false
                authState = AuthState.STORAGE_RETRY
                retryAuth()
                return@launch
            }
            showLogin(reason)
        }
    }

    private suspend fun showLogin(reason: SignOutReason) {
        authEvent("SIGNED_OUT_${reason.name}")
        authState = AuthState.READY
        form.loginError = reason.message
        viewerSettings.disconnected = savedSettings.copy(token = "", signedOut = true, reason = reason)
        currentSession = null
        startup.end()
        // Thumbnails and shared snapshots stay on this phone no longer than the session.
        media?.clearCaches()
        historicalEvents.clear()
        savedClips.reset()
        inMemoryClips.reset()
        search.reset()
        controls.reset()
        profiles.reset()
        health.reset()
        motion.reset()
        ptz.reset()
        nav.clear()
        nav.forgetReview()
        nav.tab = Tab.CAMERAS
    }

    fun chooseCameraStream(camera: String, stream: String) {
        updateSettings { it.copy(cameraStreams = it.cameraStreams + (camera to stream)) }
    }

    fun toggleGridColumns() {
        updateSettings { it.copy(gridColumns = if (it.gridColumns == 1) 2 else 1) }
    }

    fun setMarkReviewedOnOpen(enabled: Boolean) {
        updateSettings { it.copy(markReviewedOnOpen = enabled) }
    }

    fun setTrackReviews(enabled: Boolean) {
        updateSettings { it.copy(trackReviews = enabled) }
    }

    /** The color theme, kept through signing out like the server's address. */
    val theme: AppTheme get() = AppTheme.byId(savedSettings.theme)

    fun setTheme(theme: AppTheme) {
        updateSettings { it.copy(theme = theme.id) }
    }

    /** Kept here, not in the activity, so recreating the activity does not lock the app again. */
    val lock = AppLock()

    internal val locked get() = appLock && lock.locked

    /** Whether to ask for unlocking; like the theme, it is kept through signing out. */
    val appLock: Boolean get() = savedSettings.appLock

    fun setAppLock(enabled: Boolean) {
        updateSettings { it.copy(appLock = enabled) }
    }

    /** Whether to show review status; off for people who browse activity without reviewing it. */
    val trackReviews: Boolean get() = if (session != null) savedSettings.trackReviews else true

    /** Saves a preference change; the session keeps its client because only preferences changed. */
    var settingsSaveFailed by mutableStateOf(false)
        internal set

    private fun updateSettings(onFailure: () -> Unit = {}, change: (ServerSettings) -> ServerSettings) {
        val current = session ?: return
        if (unsavedSession) {
            val next = change(current.settings)
            viewerSettings.apply(current, next) { startup.attachPictures(next, sessionScope) }
            networkConsent.refresh()
        } else {
            sessionScope.launch {
                if (store.updateSession(current.settings, change) != StorageState.READY) {
                    settingsSaveFailed = true
                    onFailure()
                }
            }
        }
    }

    private var cameraLoad: Job? = null
    private var cameraPath: RouteDecision? = null

    fun refreshCameras(): Job? = refreshCameras(null)

    internal fun refreshCameras(verified: LoginConfig?, silent: Boolean = false): Job? {
        val api = session?.api
        val path = checks.route()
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
            if (path != checks.route()) {
                refreshCameras(null, silent)
                return@launch
            }
            if (config is Remote.Failed && config.failure.endsSession) sessionLost(config.failure.signInReason)
            if (config is Remote.Ready) {
                checks.refreshWindow(config.value.refreshSeconds, foreground)
                liveStreams = config.value.liveStreams
                reviewStore.objectAttributes = config.value.objectAttributes
                semanticSearch = config.value.semanticSearch
            }
            session?.settings?.let { startup.update(it, config, profile, foreground) }
        }
    }

    /** The server's live feed; [App] follows it while the app is on screen. */
    val feed = LiveFeed(
        api = { session?.api },
        onReview = reviewStore::upsert,
        onCommands = { controls.commands = it },
        onReconnect = ::refreshRecentReviews,
        onSessionLost = { sessionLost(null) },
        verifyClosure = { session?.let { checks.start(it, AuthResource.FEED, "4401").await() } == true },
        onRefused = { refusedResource = AuthResource.FEED },
    )

    internal val outageCollector: SessionOutageCollector = wireOutageSignals(feed)

    /** Fetches the whole review list, as pull to refresh and Retry do. */
    fun refreshReviews() = session?.api?.let(reviewStore::refresh).let {}

    /** Catches up with reviews changed lately, after a reconnect or while the live feed is down. */
    fun refreshRecentReviews() = session?.api?.let(reviewStore::refreshRecent).let {}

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
        if (nav.overlays.lastOrNull() !is Overlay.CameraReviews) updateSettings { it.copy(reviewSeverity = value) }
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

    private fun startSession(settings: ServerSettings, verified: LoginConfig? = null, cached: StartupGrid? = null) {
        sessionJob.cancel()
        sessionJob = SupervisorJob(viewModelScope.coroutineContext.job)
        // Bound to this session's job: a token renewed for an ended session is not saved over the next one's.
        val ownScope = CoroutineScope(viewModelScope.coroutineContext + sessionJob)
        val writer = RenewalWriter(ownScope, store, settings) { authEvent("RENEWAL_${it.name}") }
        renewal = writer
        networkConsent.reset()
        val access = settings.cleartextAccess(store.routes) { ownScope.launch { networkConsent.refresh() } }
        val original = Session(settings, access) { token -> ownScope.launch { if (session?.token == token) writer.renewed(token) } }
        authState = AuthState.READY
        retryDelay = INITIAL_RETRY_MS
        refusedResource = null
        retriedPlayback = false
        feed.newVisit()
        val requests = checks.requests(original, ownScope, writer) { refusedResource = it }
        protectedRequests = requests
        currentSession = original.withInterceptor(requests)
        networkConsent.refresh()
        checks.newSession(foreground)
        authEvent("SIGNED_IN")
        historicalEvents.clear()
        startup.begin(settings, cached, ownScope)
        outageCollector.onSessionStarted(foreground, ownScope)
        reviewStore.reset(settings.reviewSeverity)
        resumeCameraReviews()
        profiles.reset()
        // Read at once for the controls, even when the camera list cannot be.
        session?.let { profiles.load(it.api) }
        refreshCameras(verified, silent = cached != null)
        refreshReviews()
        loadVersion()
        session?.let { nav.resumeReview(reviewStore, it) }
        session?.api?.let { api -> nav.overlays.filterIsInstance<Overlay.Event>().forEach { historicalEvents.restore(api, it.reviewId) } }
    }

    private fun loadVersion() {
        val api = session?.api ?: return
        serverVersion = Remote.Loading
        sessionScope.launch { serverVersion = load(api::version) }
    }

    private suspend fun <T> load(block: suspend () -> T): Remote<T> = loadRemote(::sessionLost, block)

    /** The server stopped accepting this session; sign in again, showing [reason] if there is one. */
    private fun sessionLost(reason: UiText?) {
        when (reason) {
            Failure.CertificateChanged.text -> endSession(SignOutReason.CERTIFICATE_CHANGED)
            Failure.CertificateUntrusted.text -> endSession(SignOutReason.CERTIFICATE_UNTRUSTED)
            else -> session?.let { checks.start(it, AuthResource.API) }
        }
    }

    fun sessionRefused(refused: Session) {
        if (session?.client !== refused.client || !sessionJob.isActive) return
        if (retriedPlayback && authState == AuthState.READY) {
            refusedResource = AuthResource.PLAYBACK
            return
        }
        retriedPlayback = true
        checks.start(refused, AuthResource.PLAYBACK, "4401")
    }

    private fun verificationFinished(result: ProbeResult, path: RouteDecision?, token: String) {
        when (result) {
            ProbeResult.VALID -> {
                authState = AuthState.READY
                retryDelay = INITIAL_RETRY_MS
                renewal?.retry()
                if (cameraRefreshPending) resumeCameraRead()
            }
            ProbeResult.CERT_CHANGED -> endSession(SignOutReason.CERTIFICATE_CHANGED)
            ProbeResult.CERT_UNTRUSTED -> endSession(SignOutReason.CERTIFICATE_UNTRUSTED)
            ProbeResult.UNTRUSTED_REFUSAL -> authState = AuthState.REFUSED
            ProbeResult.REFUSED -> {
                remoteAccess?.observations?.sessionRefused()
                endSession(expiryReason(token), path, token)
            }
            else -> {
                authState = AuthState.RECONNECT
                scheduleRetry()
            }
        }
        if (pendingEnd == null) authEvent("TRANSITION_${authState.name}")
    }

    init {
        authEvent("COLD_START")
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
                    if (foreground && path.status is TunnelStatus.ServerRoute && authState == AuthState.RECONNECT) retryAuth("ROUTE")
                    resumeCameraRead()
                    if (!path.isSettled || authState != AuthState.READY) return@observeCameraRoutes
                    if (serverVersion is Remote.Failed) loadVersion()
                    refreshRecentReviews()
                }
            }
        }
        reader.start()
    }
}

private class ViewerSettings(private val scope: CoroutineScope, private val onSessionChange: () -> Unit) {
    private var current by mutableStateOf<Session?>(null)
    var session: Session?
        get() = current
        set(value) {
            val previous = current
            if (value != null) active = value.settings
            current = value
            if (previous?.client !== value?.client) onSessionChange()
            // Evict idle connections in the shared pool on sign-out so dead sockets do not linger.
            if (previous != null && value == null) scope.launch(Dispatchers.IO) { previous.client.connectionPool.evictAll() }
        }
    var disconnected by mutableStateOf(ServerSettings())
    private var active by mutableStateOf(ServerSettings())
    val saved get() = if (current != null) active else disconnected

    fun apply(session: Session, next: ServerSettings, lockChanged: () -> Unit) {
        if (session.settings == next) return
        val changed = session.settings.appLock != next.appLock
        session.applySettings(next)
        if (current === session) active = next
        if (changed) lockChanged()
    }
}

/** A camera's motion between [from] and [to] (epoch seconds), in slices of [scaleSeconds]. */
data class MotionRange(val camera: String, val from: Long, val to: Long, val scaleSeconds: Int)

enum class AuthState {
    READY,
    CHECKING,
    VERIFYING,
    RECONNECT,
    REFUSED,
    STORAGE_RETRY,
    ;

    val allowsViewer: Boolean get() = this == READY || this == CHECKING
}

internal const val AUTH_HISTORY_ENTRIES = 40

internal class LoginConfig(private val config: ServerConfig, private val route: RouteDecision) {
    fun onRoute(current: RouteDecision) = config.takeIf { current == route && current.status is TunnelStatus.ServerRoute }
}

private data class PendingEnd(val reason: SignOutReason, val expected: ServerSettings, val route: RouteDecision?)

private val DIRECT_ROUTE = MutableStateFlow(RouteDecision(0, TunnelStatus.NotSetUp, false))
private val RouteDecision.state get() = status?.routeName() ?: "SETTLING"

private enum class ProbeResult {
    VALID,
    REFUSED,
    UNTRUSTED_REFUSAL,
    ANONYMOUS,
    UNREACHED,
    STALE,
    WRONG_ACCOUNT,
    CERT_CHANGED,
    CERT_UNTRUSTED,
}

private const val QUIET_VERIFY_MS = 2000L
private const val MAX_PROBE_ATTEMPTS = 2
private const val STORAGE_RECOVERY_ATTEMPTS = 3
private const val INITIAL_RETRY_MS = 1000L
private const val MAX_RETRY_MS = 30_000L
private const val UNSAVED_GENERATION = -1L
private const val ROUTE_WAIT_MS = 18_000L
private const val CANCEL_POLL_MS = 250L
private const val MAX_KEEP_ALIVE_MS = 600_000L

internal fun keepAliveInterval(refreshSeconds: Int?): Long =
    refreshSeconds?.takeIf { it > 0 }?.let { minOf(MAX_KEEP_ALIVE_MS, it * 500L) } ?: MAX_KEEP_ALIVE_MS

private fun Session.trustedRoute(route: String): Boolean =
    api.base.isHttps || api.base.host in setOf("localhost", "127.0.0.1", "::1") ||
        route == "TUNNEL"

// Only consult the credential lifetime after a settled profile refusal.
internal fun expiryReason(token: String): SignOutReason {
    val exp = runCatching {
        val payload = Base64.getUrlDecoder().decode(token.split('.')[1]).decodeToString()
        Json.parseToJsonElement(payload).jsonObject["exp"]?.jsonPrimitive?.longOrNull
    }.getOrNull()
    return if (exp != null && exp <= System.currentTimeMillis() / 1000) SignOutReason.EXPIRED else SignOutReason.SERVER_ENDED
}

private val SignOutReason.message: UiText?
    get() = when (this) {
        SignOutReason.SERVER_ENDED -> uiText(R.string.auth_server_ended)
        SignOutReason.EXPIRED -> uiText(R.string.failure_session_expired)
        SignOutReason.TUNNEL_REIMPORT -> uiText(R.string.auth_tunnel_reimport)
        SignOutReason.UNREADABLE -> uiText(R.string.auth_unreadable)
        SignOutReason.CERTIFICATE_CHANGED -> Failure.CertificateChanged.text
        SignOutReason.CERTIFICATE_UNTRUSTED -> Failure.CertificateUntrusted.text
        SignOutReason.NONE -> null
    }

private fun Failure.probeResult(trusted: Boolean): ProbeResult = when (this) {
    Failure.SessionExpired -> if (trusted) ProbeResult.REFUSED else ProbeResult.UNTRUSTED_REFUSAL
    Failure.CertificateChanged -> ProbeResult.CERT_CHANGED
    Failure.CertificateUntrusted -> ProbeResult.CERT_UNTRUSTED
    else -> ProbeResult.UNREACHED
}

internal fun isAndroidMainThread(): Boolean = Looper.getMainLooper().isCurrentThread

// Only a refused request waits for the session's shared verification. New calls during
// a prolonged verification fail immediately, leaving transport threads free for the probe.
// A cancelled call stops waiting, so a closed screen does not hold a transport thread.
internal fun Deferred<Boolean>.transportResult(
    cancelled: () -> Boolean,
    isMainThread: () -> Boolean = ::isAndroidMainThread,
): Boolean {
    if (isMainThread()) return false
    return try {
        runBlocking {
            withTimeoutOrNull(ROUTE_WAIT_MS) {
                while (!isCompleted && !cancelled()) withTimeoutOrNull(CANCEL_POLL_MS) { join() }
                isCompleted && await()
            }
        } == true
    } catch (_: CancellationException) {
        false
    }
}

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

private fun TunnelStatus.routeName() = when (this) {
    TunnelStatus.NotSetUp, TunnelStatus.Off -> "DIRECT"
    TunnelStatus.Home -> "HOME"
    TunnelStatus.OtherVpn -> "OTHER_VPN"
    TunnelStatus.Connected -> "TUNNEL"
    TunnelStatus.Checking, TunnelStatus.Connecting -> "SETTLING"
    TunnelStatus.NoNetwork -> "NO_NETWORK"
    else -> "UNAVAILABLE"
}

private fun Remote<Profile>.httpStatus(): String = when (this) {
    is Remote.Ready -> "200"
    is Remote.Failed -> when (val why = failure) {
        Failure.SessionExpired -> "401"
        Failure.Forbidden -> "403"
        is Failure.Http -> why.code.toString()
        else -> "NO_VALID_RESPONSE"
    }
    Remote.Loading -> "PENDING"
}

/** One foreground challenge at a time. Each decision belongs to the same credential and settled route as its profile request. */
private class SessionVerifier(
    private val scope: CoroutineScope,
    private val access: RemoteAccess?,
    private val session: () -> Session?,
    private val trustedRoute: (Session, String) -> Boolean,
    private val authEvent: (String) -> Unit,
    private val onFinished: (ProbeResult, RouteDecision?, String) -> Unit,
    private val onRenewalRetry: () -> Unit,
    private val isMainThread: () -> Boolean = ::isAndroidMainThread,
) {
    private val transportState = MutableStateFlow(AuthState.READY)
    private var visibleState by mutableStateOf(AuthState.READY)
    var authState: AuthState
        get() = visibleState

        @Synchronized set(value) {
            transportState.value = value
            visibleState = value
        }
    private val decisions = access?.routeDecision ?: DIRECT_ROUTE
    fun route() = decisions.value

    @Volatile private var verifier: Deferred<Boolean>? = null
    private var keepAliveJob: Job? = null
    private var keepAliveMs = MAX_KEEP_ALIVE_MS
    private var lastKeepAlive = TimeSource.Monotonic.markNow()

    fun refreshWindow(seconds: Int?, foreground: Boolean) {
        val interval = keepAliveInterval(seconds)
        if (interval != keepAliveMs) {
            keepAliveMs = interval
            scheduleKeepAlive(foreground)
        }
    }

    @Synchronized
    fun newSession(foreground: Boolean) {
        verifier = null
        keepAliveMs = MAX_KEEP_ALIVE_MS
        lastKeepAlive = TimeSource.Monotonic.markNow()
        scheduleKeepAlive(foreground)
    }

    fun scheduleKeepAlive(foreground: Boolean) {
        keepAliveJob?.cancel()
        val current = session() ?: return
        if (!foreground || current.token.isEmpty()) return
        keepAliveJob = scope.launch {
            while (true) {
                delay((keepAliveMs - lastKeepAlive.elapsedNow().inWholeMilliseconds).coerceAtLeast(0))
                lastKeepAlive = TimeSource.Monotonic.markNow()
                if (authState == AuthState.READY && route().status is TunnelStatus.ServerRoute) {
                    val result = probe(current)
                    when (result) {
                        ProbeResult.REFUSED, ProbeResult.UNTRUSTED_REFUSAL -> start(current, AuthResource.API)
                        ProbeResult.CERT_CHANGED, ProbeResult.CERT_UNTRUSTED -> onFinished(result, null, current.token)
                        ProbeResult.WRONG_ACCOUNT, ProbeResult.ANONYMOUS -> authEvent("KEEP_ALIVE_${result.name}")
                        ProbeResult.VALID -> onRenewalRetry()
                        else -> Unit
                    }
                }
            }
        }
    }

    fun requests(original: Session, ownScope: CoroutineScope, writer: RenewalWriter, onRefusal: (AuthResource) -> Unit): ProtectedRequests {
        val owner = ownScope.coroutineContext.job
        return ProtectedRequests(
            permitted = { owner.isActive && transportState.value.allowsViewer },
            verify = { category, cancelled ->
                val state = transportState.value
                owner.isActive && (state.allowsViewer || state == AuthState.VERIFYING) &&
                    start(original, category, ownerScope = ownScope).transportResult(cancelled, isMainThread)
            },
            refused = { category -> ownScope.launch { onRefusal(category) } },
            settledGeneration = { route().takeIf { it.isSettled }?.settledGeneration },
            unreadyGeneration = { route().unconfirmedOrigin },
            successful = { generation ->
                if (generation != null || writer.pending) {
                    ownScope.launch {
                        if (generation != null) access?.authenticated(generation, original.settings)
                        writer.retry()
                    }
                }
            },
        )
    }

    @Synchronized
    fun start(
        current: Session,
        category: AuthResource,
        status: String = "401",
        ownerScope: CoroutineScope = CoroutineScope(scope.coroutineContext),
    ): Deferred<Boolean> {
        if (!ownerScope.coroutineContext.job.isActive) return CompletableDeferred(false)
        verifier?.takeIf { it.isActive }?.let { return it }
        authEvent("${category.name} $status ${route().state}")
        authState = if (authState.allowsViewer) AuthState.CHECKING else AuthState.VERIFYING
        return ownerScope.async(Dispatchers.Default, start = CoroutineStart.LAZY) {
            val challenge = coroutineContext.job
            val gate = ownerScope.launch {
                delay(QUIET_VERIFY_MS)
                showVerification(challenge)
            }
            try {
                var result: ProbeResult
                var attempts = 0
                var settled: RouteDecision?
                var token: String
                do {
                    settled = withTimeoutOrNull(ROUTE_WAIT_MS) { decisions.first { it.isSettled && it.status != TunnelStatus.Inactive } }
                    token = current.token
                    result = if (settled == null) ProbeResult.UNREACHED else probe(current, settled, token)
                    authEvent("PROFILE_${result.name} ${route().state}")
                    attempts++
                } while (result == ProbeResult.STALE && attempts < MAX_PROBE_ATTEMPTS)
                if (!publishResult(challenge, result)) return@async false
                ownerScope.launch {
                    if (verifier !== challenge) return@launch
                    // A late UI delivery cannot apply a refusal from a different route or credential.
                    val stale = result == ProbeResult.REFUSED && (route() != settled || current.token != token)
                    onFinished(if (stale) ProbeResult.STALE else result, settled, token)
                }
                result == ProbeResult.VALID
            } finally {
                gate.cancel()
            }
        }.also {
            verifier = it
            it.start()
        }
    }

    @Synchronized
    private fun showVerification(challenge: Job) {
        if (verifier === challenge && transportState.value == AuthState.CHECKING) authState = AuthState.VERIFYING
    }

    @Synchronized
    private fun publishResult(challenge: Job, result: ProbeResult): Boolean {
        if (challenge !== verifier || !challenge.isActive) return false
        // Transport retries can run before Main delivers the rest of the transition.
        if (result == ProbeResult.VALID) transportState.value = AuthState.READY
        return true
    }

    suspend fun probe(
        current: Session,
        path: RouteDecision = route(),
        token: String = current.token,
    ): ProbeResult {
        val isolated = current.isolated(token)
        val response = remote { isolated.freshProfile() }
        authEvent("PROFILE ${response.httpStatus()} ${path.state}")
        val sameLogin = session()?.settings?.let(current.settings::sameSession) == true
        if (!sameLogin || current.token != token || route() != path) {
            return ProbeResult.STALE
        }
        return when (response) {
            is Remote.Ready -> {
                if (current.settings.username.isEmpty() || response.value.username == current.settings.username) {
                    if (token.isNotEmpty()) path.unconfirmedOrigin?.let { access?.authenticated(it, current.settings) }
                    current.acceptRenewal(token, isolated.token)
                    ProbeResult.VALID
                } else if (response.value.username == "anonymous") {
                    ProbeResult.ANONYMOUS
                } else {
                    ProbeResult.WRONG_ACCOUNT
                }
            }
            is Remote.Failed -> if (path.status is TunnelStatus.ServerRoute) {
                response.failure.probeResult(trustedRoute(current, path.state) || expiryReason(token) == SignOutReason.EXPIRED)
            } else {
                // A failed route can end the wait, but cannot establish a refusal by the configured server.
                ProbeResult.UNREACHED
            }
            Remote.Loading -> ProbeResult.UNREACHED
        }
    }
}

/** Re-subscribing after unlock retries both a legacy migration and the Keystore read. */
private class SavedSessionReader(
    private val scope: CoroutineScope,
    private val store: SettingsStore,
    private val onRead: suspend (ServerSettings) -> Unit,
) {
    private var job: Job? = null

    fun replaceKey(completed: (SignOutReason?) -> Unit) {
        scope.launch {
            job?.cancelAndJoin()
            val reason = try {
                store.replaceSessionKey()
            } catch (_: IOException) {
                completed(null)
                return@launch
            }
            completed(reason)
            start()
        }
    }

    fun start() {
        job?.cancel()
        job = scope.launch {
            val migration = store.encryptLegacyToken()
            if (migration == StorageState.TEMPORARY) {
                onRead(ServerSettings(storage = migration))
                return@launch
            }
            store.settings.distinctUntilChanged().collect { stored ->
                onRead(if (migration == StorageState.UNREADABLE) stored.copy(storage = migration) else stored)
            }
        }
    }
}
