package com.jtn.frigateviewer.ui

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.BuildConfig
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.InsecureLoginException
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.MotionBucket
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.ProtectedRequests
import com.jtn.frigateviewer.data.PtzInfo
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.SignIn
import com.jtn.frigateviewer.data.SignInResult
import com.jtn.frigateviewer.data.SignOutReason
import com.jtn.frigateviewer.data.StorageState
import com.jtn.frigateviewer.data.freshProfile
import com.jtn.frigateviewer.data.map
import com.jtn.frigateviewer.data.motionActivity
import com.jtn.frigateviewer.data.profile
import com.jtn.frigateviewer.data.ptzInfo
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.data.review
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelLog
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.IOException
import java.util.Base64
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
 * A sign-in over plain HTTP to a carrier-grade NAT address, such as
 * Tailscale's, waiting for the user to agree before the password is sent.
 * Not a data class, so the password never appears in `toString()`.
 */
class PendingHttpLogin(
    val host: String,
    internal val url: String,
    internal val user: String,
    internal val password: String,
) {
    override fun toString() = "PendingHttpLogin(host=$host, url=$url)"
}

class AppViewModel(
    saved: SavedStateHandle,
    private val store: SettingsStore,
    private val signIn: SignIn = SignIn(),
    private val media: MediaFiles? = null,
    /** The WireGuard tunnel used away from home; null where there is none, as in tests. */
    val remoteAccess: RemoteAccess? = null,
    /** Each camera's latest picture. */
    val snapshots: Snapshots = Snapshots(),
    /** Where clips are saved: in the background on a phone; in process, when null, as in tests. */
    clipJobs: ClipJobs? = null,
) : ViewModel() {

    /** False until settings load, so the login screen does not flash on start. */
    var loaded by mutableStateOf(false)
        private set
    var session by mutableStateOf<Session?>(null)
        private set
    var savedSettings by mutableStateOf(ServerSettings())
        private set

    val nav = Navigator(saved)

    /**
     * Events as last seen, so an open one stays up after it ages out of the
     * 24-hour list. Observable, so an event fetched to restore a screen shows up.
     */
    private val openedEvents = mutableStateMapOf<String, ReviewItem>()

    /** IDs of open events being fetched after Android restarted the app; their screens wait for them. */
    var restoringEvents by mutableStateOf<Set<String>>(emptySet())
        private set

    var cameras by mutableStateOf<Remote<List<Camera>>>(Remote.Loading)
        private set

    /**
     * The signed-in session's work. It is cancelled when the session ends, so
     * a request still running from it cannot sign out or change the next one.
     */
    private var sessionJob = SupervisorJob(viewModelScope.coroutineContext.job)

    /** Runs work in the current session's [sessionJob], read again at each launch. */
    private val sessionScope = object : CoroutineScope {
        override val coroutineContext: CoroutineContext get() = viewModelScope.coroutineContext + sessionJob
    }

    private val reviewStore = ReviewStore(sessionScope, onSessionLost = ::sessionLost)
    val reviews get() = reviewStore.reviews
    val refreshingReviews get() = reviewStore.refreshing
    var severity by reviewStore::severity
    var cameraFilter by reviewStore::cameraFilter
    val filteredReviews get() = reviewStore.filtered
    val reviewCounts get() = reviewStore.counts
    val unreviewedAlerts get() = reviewStore.unreviewedAlerts
    val reviewsCapped get() = reviewStore.capped
    val reviewMessage get() = reviewStore.message

    /** Each camera's unreviewed count and latest item, worked out once per change of the list. */
    fun reviewSummary(camera: String): CameraSummary = reviewStore.summaries[camera] ?: CameraSummary.NONE

    fun reviewMessageShown() = reviewStore.messageShown()

    /** Clips being saved and snapshots being shared. */
    val clips = Clips(sessionScope, onSessionLost = ::sessionLost, media, clipJobs ?: media?.let(::ScopedClipJobs))

    /** The server can find tracked objects from a description. */
    var semanticSearch by mutableStateOf(false)
        private set

    /** Switching cameras' detection and recording, and moving PTZ cameras, for admins. */
    val controls = CameraControl(sessionScope)

    /** The account's profile, read once a session for both the camera list and [controls]. */
    private var profile: Deferred<Remote<Profile>>? = null

    /** The last read of [profile] did not reach the server, so the next refresh reads it again. */
    private var profileUnreached = false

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

    var loginError by mutableStateOf<UiText?>(null)
        private set
    var loggingIn by mutableStateOf(false)
        private set

    fun clearLoginError() {
        loginError = null
    }

    var authState by mutableStateOf(AuthState.READY)
        private set
    private var pendingEnd: PendingEnd? = null
    private var retriedPlayback = false
    private var protectedRequests: ProtectedRequests? = null
    var refusedResource by mutableStateOf<AuthResource?>(null)
        private set

    fun resourceNoticeShown() {
        refusedResource = null
    }

    private var verifier: Deferred<Boolean>? = null
    private var storageJob: Job? = null
    private var keepAliveJob: Job? = null
    private var foreground = false
    private var wasForeground = false
    private var keepAliveMs = MAX_KEEP_ALIVE_MS
    private var lastKeepAlive = TimeSource.Monotonic.markNow()
    val authHistory = TunnelLog(capacity = 40, echo = {
        if (BuildConfig.DEBUG &&
            android.os.Build.VERSION.SDK_INT > 0
        ) {
            Log.i("FrigateAuth", it)
        }
    })

    private fun authEvent(code: String) = authHistory.add(code)

    private fun restoreSession() {
        if (storageJob?.isActive == true) return
        storageJob = viewModelScope.launch {
            val migration = store.encryptLegacyToken()
            if (migration == StorageState.TEMPORARY) {
                authState = AuthState.STORAGE_RETRY
                authEvent("READ_TEMPORARY")
                return@launch
            }
            store.settings.distinctUntilChanged { old, new ->
                old.generation == new.generation && old.token == new.token && old.storage == new.storage
            }.collect { stored ->
                val settings = if (!loaded && migration == StorageState.UNREADABLE) stored.copy(storage = migration) else stored
                if (!loaded) {
                    savedSettings = settings
                    authEvent("READ_${settings.storage.name}")
                    if (settings.storage == StorageState.TEMPORARY) {
                        authState = AuthState.STORAGE_RETRY
                        return@collect
                    }
                    authState = AuthState.READY
                    val reason = if (settings.storage == StorageState.UNREADABLE) SignOutReason.UNREADABLE else settings.reason
                    loginError = reason.message
                    if (settings.canResume) startSession(settings)
                    loaded = true
                } else {
                    session?.takeIf { it.settings.sameSession(settings) && settings.token.isNotEmpty() }?.adoptToken(settings.token)
                }
            }
        }
    }

    fun foreground(active: Boolean) {
        foreground = active
        if (active) {
            authEvent(if (wasForeground) "WARM_START" else "FIRST_FOREGROUND")
            wasForeground = true
            protectedRequests?.reset()
            feed.newVisit()
            retriedPlayback = false
            if (authState == AuthState.STORAGE_RETRY) retryAuth()
        }
        scheduleKeepAlive()
    }

    fun retryAuth() {
        pendingEnd?.let { ending ->
            finishEnd(ending)
            return
        }
        if (authState == AuthState.STORAGE_RETRY) {
            storageJob?.cancel()
            storageJob = null
            restoreSession()
        } else {
            retriedPlayback = false
            protectedRequests?.reset()
            feed.newVisit()
            remoteAccess?.check()
            session?.let { current ->
                sessionScope.launch {
                    if (startVerification(current, AuthResource.API, "RETRY").await()) {
                        if (cameras is Remote.Failed) refreshCameras()
                        if (reviews is Remote.Failed) refreshReviews()
                        if (serverVersion is Remote.Failed) loadVersion()
                    }
                }
            }
        }
    }

    private fun scheduleKeepAlive() {
        keepAliveJob?.cancel()
        val current = session ?: return
        if (!foreground || current.token.isEmpty()) return
        keepAliveJob = sessionScope.launch {
            while (true) {
                delay((keepAliveMs - lastKeepAlive.elapsedNow().inWholeMilliseconds).coerceAtLeast(0))
                lastKeepAlive = TimeSource.Monotonic.markNow()
                if (authState == AuthState.READY && route().settled) {
                    val result = probe(current)
                    when (result) {
                        ProbeResult.REFUSED -> startVerification(current, AuthResource.API)
                        ProbeResult.CERT_CHANGED -> endSession(SignOutReason.CERTIFICATE_CHANGED)
                        ProbeResult.CERT_UNTRUSTED -> endSession(SignOutReason.CERTIFICATE_UNTRUSTED)
                        ProbeResult.WRONG_ACCOUNT -> authState = AuthState.RECONNECT
                        else -> Unit
                    }
                }
            }
        }
    }

    var pendingCertificate by mutableStateOf<PendingCertificate?>(null)
        private set

    var pendingHttpLogin by mutableStateOf<PendingHttpLogin?>(null)
        private set

    /**
     * Signs in. For a self-signed server the certificate is checked first: an
     * unknown or changed one is shown as [pendingCertificate], and nothing is
     * sent until the user trusts it with [trustCertificate]. Plain HTTP to a
     * carrier-grade NAT address waits as [pendingHttpLogin] for [allowHttpLogin].
     */
    fun login(
        url: String,
        user: String,
        password: String,
        selfSignedCert: Boolean,
        trustedFingerprint: String? = null,
        httpConsent: Boolean = false,
    ) {
        if (loggingIn) return
        loggingIn = true
        loginError = null
        viewModelScope.launch {
            try {
                when (val result = signIn.signIn(savedSettings, url, user, password, selfSignedCert, trustedFingerprint, httpConsent)) {
                    is SignInResult.NeedsTrust ->
                        pendingCertificate = PendingCertificate(result.fingerprint, result.changed, url, user, password)
                    is SignInResult.NeedsHttpConsent -> pendingHttpLogin = PendingHttpLogin(result.host, url, user, password)
                    is SignInResult.SignedIn -> {
                        val saved = try {
                            store.save(result.settings)
                        } catch (_: IOException) {
                            loginError = uiText(R.string.auth_save_failed)
                            authEvent("SAVE_FAILED")
                            return@launch
                        }
                        savedSettings = saved
                        startSession(saved)
                    }
                }
            } catch (_: AuthException) {
                loginError = if (user.isBlank()) {
                    uiText(R.string.login_needs_user)
                } else {
                    uiText(R.string.login_wrong_password)
                }
            } catch (e: InsecureLoginException) {
                loginError = uiText(R.string.login_insecure_http, e.host)
            } catch (e: IOException) {
                loginError = describeError(e)
            } catch (e: IllegalArgumentException) {
                // An address that cannot be parsed, or a reply that is not Frigate's.
                loginError = describeError(e)
            } finally {
                loggingIn = false
            }
        }
    }

    /** Trusts the pending certificate and finishes signing in with it. */
    fun trustCertificate() {
        val pending = pendingCertificate ?: return
        pendingCertificate = null
        login(pending.url, pending.user, pending.password, selfSignedCert = true, trustedFingerprint = pending.fingerprint)
    }

    fun rejectCertificate() {
        pendingCertificate = null
    }

    /** Sends the pending password over plain HTTP, as the user agreed. */
    fun allowHttpLogin() {
        val pending = pendingHttpLogin ?: return
        pendingHttpLogin = null
        login(pending.url, pending.user, pending.password, selfSignedCert = false, httpConsent = true)
    }

    fun rejectHttpLogin() {
        pendingHttpLogin = null
    }

    /** An explicit way back to sign-in when an unverifiable endpoint keeps refusing the account. */
    fun leaveReconnectingSession() = endSession()

    /** Signs out here and, best effort, on the server. */
    fun logout() {
        session?.let { current ->
            val logoutSession = Session(current.settings.copy(token = current.token))
            viewModelScope.launch {
                try {
                    logoutSession.api.logout()
                } catch (_: IOException) {
                    // Unreachable: the token still expires on its own.
                }
            }
        }
        endSession()
    }

    /** Forgets the session here, keeping the address for signing in again. */
    private fun endSession(
        reason: SignOutReason = SignOutReason.NONE,
        checkedRoute: VerificationRoute? = null,
        checkedToken: String? = null,
    ) {
        if (pendingEnd != null) return
        val current = session ?: return
        finishEnd(PendingEnd(reason, current.settings.copy(token = checkedToken ?: current.token), checkedRoute))
    }

    private fun finishEnd(ending: PendingEnd) {
        val (reason, expected, checkedRoute) = ending
        pendingEnd = ending
        verifier = null
        authState = AuthState.VERIFYING
        // At once, so nothing from this session runs on while the store is cleared.
        sessionJob.cancel()
        viewModelScope.launch {
            val cleared = try {
                store.clearSession(reason, expected) {
                    checkedRoute == null || (route() == checkedRoute && session?.token == expected.token)
                }
            } catch (_: IOException) {
                authState = AuthState.RECONNECT
                authEvent("CLEAR_RETRY")
                return@launch
            }
            pendingEnd = null
            if (!cleared) {
                // A widget renewed between the profile reply and the DataStore transaction.
                session = null
                loaded = false
                authState = AuthState.STORAGE_RETRY
                retryAuth()
                return@launch
            }
            authEvent("SIGNED_OUT_${reason.name}")
            authState = AuthState.READY
            loginError = reason.message
            savedSettings = savedSettings.copy(token = "", signedOut = true, reason = reason)
            session = null
            // Thumbnails and shared snapshots stay on this phone no longer than the session.
            media?.clearCaches()
            openedEvents.clear()
            restoringEvents = emptySet()
            clips.reset()
            search.reset()
            controls.reset()
            profile = null
            health.reset()
            motion.reset()
            ptz.reset()
            snapshots.reset()
            nav.clear()
            nav.tab = Tab.CAMERAS
        }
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

    /** Whether to ask for unlocking; like the theme, it is kept through signing out. */
    val appLock: Boolean get() = savedSettings.appLock

    fun setAppLock(enabled: Boolean) {
        updateSettings { it.copy(appLock = enabled) }
    }

    /** Whether to show review status; off for people who browse activity without reviewing it. */
    val trackReviews: Boolean get() = session?.settings?.trackReviews ?: true

    /** Saves a preference change; the session keeps its client because only preferences changed. */
    private fun updateSettings(change: (ServerSettings) -> ServerSettings) {
        val current = session ?: return
        val settings = change(current.settings)
        savedSettings = settings
        session = current.withSettings(settings)
        // Applied to the stored settings, so a token the widget renewed meanwhile is kept.
        viewModelScope.launch { store.update(change) }
    }

    fun refreshCameras() {
        val api = session?.api ?: return
        sessionScope.launch {
            if (cameras !is Remote.Ready) cameras = Remote.Loading
            val config = load(api::config)
            if (config is Remote.Ready) {
                val interval = keepAliveInterval(config.value.refreshSeconds)
                if (interval != keepAliveMs) {
                    keepAliveMs = interval
                    scheduleKeepAlive()
                }
                liveStreams = config.value.liveStreams
                semanticSearch = config.value.semanticSearch
            }
            // A role limited to some cameras would only get 403s from the others.
            val allowed = if (config is Remote.Ready) (profile(api).await() as? Remote.Ready)?.value?.allowedCameras else null
            cameras = config.map { it.cameras.filter { camera -> allowed == null || camera.name in allowed } }
        }
    }

    /**
     * The session's profile: read on the first call and shared after that, so
     * starting a session and refreshing the cameras do not each ask again. A
     * read that did not reach the server is tried again on the next call.
     */
    private fun profile(api: FrigateApi): Deferred<Remote<Profile>> {
        profile?.takeUnless { profileUnreached }?.let { return it }
        profileUnreached = false
        return sessionScope.async { load { api.profile() }.also { profileUnreached = it.unreached } }.also {
            profile = it
            controls.loadRole(it)
        }
    }

    /** The server's live feed; [App] follows it while the app is on screen. */
    val feed = LiveFeed(
        api = { session?.api },
        onReview = reviewStore::upsert,
        onCommands = { controls.commands = it },
        onReconnect = ::refreshRecentReviews,
        onSessionLost = { sessionLost(null) },
        verifyClosure = { session?.let { startVerification(it, AuthResource.FEED, "4401").await() } == true },
        onRefused = { refusedResource = AuthResource.FEED },
    )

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
    fun reviewById(id: String): ReviewItem? = reviewStore.byId(id) ?: openedEvents[id]

    fun openEvent(item: ReviewItem) {
        openedEvents[item.id] = item
        nav.push(Overlay.Event(item.id))
        session?.let { reviewStore.opened(it.api, item, it.settings) }
    }

    /** Replaces the open event with another (previous or next) without growing the back stack. */
    fun showEvent(item: ReviewItem) {
        openedEvents[item.id] = item
        nav.replace(Overlay.Event(item.id))
        session?.let { reviewStore.opened(it.api, item, it.settings) }
    }

    fun markAllReviewed() {
        markReviewed(filteredReviews)
    }

    fun markReviewed(item: ReviewItem) {
        markReviewed(listOf(item))
    }

    /** Marks [item] reviewed from a swipe, offering to undo it. */
    fun swipeReviewed(item: ReviewItem) {
        session?.api?.let { reviewStore.markReviewed(it, listOf(item), undoable = true) }
    }

    fun undoReview(notice: ReviewNotice) {
        session?.api?.let { reviewStore.undo(it, notice) }
    }

    /** Leaves any open screens for the Review tab, filtered to one camera and severity. */
    fun showReviews(camera: String, severity: Severity) {
        nav.clear()
        cameraFilter = camera
        this.severity = severity
        nav.tab = Tab.REVIEW
    }

    private fun markReviewed(items: List<ReviewItem>) {
        session?.api?.let { reviewStore.markReviewed(it, items) }
    }

    private fun startSession(settings: ServerSettings) {
        sessionJob.cancel()
        sessionJob = SupervisorJob(viewModelScope.coroutineContext.job)
        // Bound to this session's job: a token renewed for an ended session is not saved over the next one's.
        val ownScope = CoroutineScope(viewModelScope.coroutineContext + sessionJob)
        val original = Session.saving(settings) { change ->
            ownScope.launch { authEvent("RENEWAL_${store.update(change).name}") }
        }
        val owner = sessionJob
        refusedResource = null
        retriedPlayback = false
        feed.newVisit()
        val requests = ProtectedRequests(
            permitted = {
                owner.isActive && when (authState) {
                    AuthState.READY -> true
                    AuthState.VERIFYING -> onNetworkThread { verifier?.await() == true }
                    else -> false
                }
            },
            verify = { category ->
                onNetworkThread {
                    owner.isActive && authState != AuthState.RECONNECT && startVerification(original, category).await()
                }
            },
            refused = { category -> ownScope.launch { refusedResource = category } },
        )
        protectedRequests = requests
        session = original.withInterceptor(requests)
        keepAliveMs = MAX_KEEP_ALIVE_MS
        lastKeepAlive = TimeSource.Monotonic.markNow()
        scheduleKeepAlive()
        authEvent("SIGNED_IN")
        cameras = Remote.Loading
        reviewStore.reset()
        profile = null
        // Read at once for the controls, even when the camera list cannot be.
        session?.let { profile(it.api) }
        refreshCameras()
        refreshReviews()
        loadVersion()
        restoreEvents()
    }

    /**
     * Fetches the events of screens restored after Android stopped the app. Only
     * the last 24 hours are listed, so one opened from Search would be missing.
     */
    private fun restoreEvents() {
        val api = session?.api ?: return
        val missing = nav.overlays.filterIsInstance<Overlay.Event>().map { it.reviewId }.filter { it !in openedEvents }.toSet()
        restoringEvents = missing
        missing.forEach { id ->
            sessionScope.launch {
                (load { api.review(id) } as? Remote.Ready)?.let { openedEvents[id] = it.value }
                restoringEvents = restoringEvents - id
            }
        }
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
            else -> session?.let { startVerification(it, AuthResource.API) }
        }
    }

    fun sessionRefused(refused: Session) {
        if (session?.client !== refused.client || !sessionJob.isActive) return
        if (retriedPlayback && authState == AuthState.READY) {
            refusedResource = AuthResource.PLAYBACK
            return
        }
        retriedPlayback = true
        startVerification(refused, AuthResource.PLAYBACK, "4401")
    }

    private fun route() = remoteAccess.authRoute()

    private fun startVerification(current: Session, category: AuthResource, status: String = "401"): Deferred<Boolean> {
        verifier?.takeIf { it.isActive }?.let { return it }
        authEvent("${category.name} $status ${route().state}")
        authState = AuthState.VERIFYING
        return sessionScope.async {
            val settled = withTimeoutOrNull(ROUTE_WAIT_MS) { snapshotFlow { route() }.first { it.settled } }
            val token = current.token
            val result = if (settled == null) ProbeResult.UNREACHED else probe(current, settled, token)
            authEvent("PROFILE_${result.name} ${route().state}")
            when (result) {
                ProbeResult.VALID -> authState = AuthState.READY
                ProbeResult.REFUSED -> endSession(expiryReason(token), settled, token)
                ProbeResult.CERT_CHANGED -> endSession(SignOutReason.CERTIFICATE_CHANGED)
                ProbeResult.CERT_UNTRUSTED -> endSession(SignOutReason.CERTIFICATE_UNTRUSTED)
                else -> authState = AuthState.RECONNECT
            }
            if (pendingEnd == null) authEvent("TRANSITION_${authState.name}")
            result == ProbeResult.VALID
        }.also { verifier = it }
    }

    private suspend fun probe(
        current: Session,
        path: VerificationRoute = route(),
        token: String = current.token,
    ): ProbeResult {
        val isolated = Session(current.settings.copy(token = token))
        val response = remote { isolated.freshProfile() }
        authEvent("PROFILE ${response.httpStatus()} ${path.state}")
        val sameLogin = session?.settings?.let(current.settings::sameSession) == true
        if (!sameLogin || current.token != token || route() != path) {
            return ProbeResult.STALE
        }
        return when (response) {
            is Remote.Ready -> {
                if (current.settings.username.isEmpty() || response.value.username == current.settings.username) {
                    current.acceptRenewal(token, isolated.token)
                    ProbeResult.VALID
                } else {
                    ProbeResult.WRONG_ACCOUNT
                }
            }
            is Remote.Failed -> response.failure.probeResult(path.settled && current.trustedRoute(path))
            Remote.Loading -> ProbeResult.UNREACHED
        }
    }

    init {
        authEvent("COLD_START")
        restoreSession()
        remoteAccess?.let { remote ->
            viewModelScope.launch {
                // Connections made before the tunnel went up or down will not work on the new route.
                snapshotFlow { remote.routeChanges }.drop(1).collect {
                    session?.client?.connectionPool?.evictAll()
                    if (authState != AuthState.READY) return@collect
                    if (serverVersion is Remote.Failed) loadVersion()
                    refreshCameras()
                    refreshRecentReviews()
                }
            }
        }
    }
}

/** A read that never got an answer from the server, so asking again may work. */
private val Remote<*>.unreached: Boolean
    get() = this is Remote.Failed &&
        (failure is Failure.Offline || failure is Failure.Timeout || failure is Failure.ServerNotFound || failure is Failure.Other)

/** A camera's motion between [from] and [to] (epoch seconds), in slices of [scaleSeconds]. */
data class MotionRange(val camera: String, val from: Long, val to: Long, val scaleSeconds: Int)

enum class AuthState { READY, VERIFYING, RECONNECT, STORAGE_RETRY }

private data class PendingEnd(val reason: SignOutReason, val expected: ServerSettings, val route: VerificationRoute?)

private data class VerificationRoute(val generation: Int, val state: String, val settled: Boolean)
private enum class ProbeResult { VALID, REFUSED, UNREACHED, STALE, WRONG_ACCOUNT, CERT_CHANGED, CERT_UNTRUSTED }

private val SETTLED_ROUTES = setOf(
    TunnelStatus.NotSetUp,
    TunnelStatus.Off,
    TunnelStatus.Home,
    TunnelStatus.OtherVpn,
    TunnelStatus.Connected,
)
private const val ROUTE_WAIT_MS = 18_000L
private const val MAX_KEEP_ALIVE_MS = 600_000L

internal fun keepAliveInterval(refreshSeconds: Int?): Long =
    refreshSeconds?.takeIf { it > 0 }?.let { minOf(MAX_KEEP_ALIVE_MS, it * 500L) } ?: MAX_KEEP_ALIVE_MS

private fun Session.trustedRoute(route: VerificationRoute): Boolean =
    api.base.isHttps || api.base.host in setOf("localhost", "127.0.0.1", "::1") ||
        route.state == "TUNNEL"

// The issuer's expiry only chooses wording after an authoritative refusal. It never decides access.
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
        SignOutReason.UNREADABLE -> uiText(R.string.auth_unreadable)
        SignOutReason.CERTIFICATE_CHANGED -> Failure.CertificateChanged.text
        SignOutReason.CERTIFICATE_UNTRUSTED -> Failure.CertificateUntrusted.text
        SignOutReason.NONE -> null
    }

private fun Failure.probeResult(trusted: Boolean): ProbeResult = when (this) {
    Failure.SessionExpired -> if (trusted) ProbeResult.REFUSED else ProbeResult.UNREACHED
    Failure.CertificateChanged -> ProbeResult.CERT_CHANGED
    Failure.CertificateUntrusted -> ProbeResult.CERT_UNTRUSTED
    else -> ProbeResult.UNREACHED
}

// OkHttp interceptors run synchronously on transport threads. The verifier belongs
// to the session scope, so closing a single snapshot or socket cannot cancel it.
private fun onNetworkThread(block: suspend () -> Boolean): Boolean = try {
    runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
} catch (_: CancellationException) {
    false
}

/** AN23 supplies the validated managed-route generation here once the tunnel branches join. */
private fun RemoteAccess?.authRoute(): VerificationRoute {
    if (this == null) return VerificationRoute(0, "DIRECT", true)
    val status = status
    return VerificationRoute(routeChanges, status.routeName(), status in SETTLED_ROUTES)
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
