package com.jtn.frigateviewer.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.outlined.EventBusy
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.update.AppUpdater
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

@Composable
fun App(vm: AppViewModel, updater: AppUpdater? = null) {
    // The 12/24-hour setting can change while the app is away, so it is read again on each return.
    val context = LocalContext.current
    val appLocked = LocalLocked.current || vm.locked || (vm.session != null && !vm.authState.allowsViewer)
    LaunchedEffect(updater, appLocked) {
        updater?.onLockChanged(appLocked)
    }
    LifecycleStartEffect(context) {
        use24HourClock = DateFormat.is24HourFormat(context)
        vm.foreground(true)
        onStopOrDispose { vm.foreground(false) }
    }
    Surface(Modifier.fillMaxSize()) {
        val session = vm.session
        if (session != null && !vm.locked) NetworkConsentDialog(vm)
        when {
            !vm.loaded -> SessionProgress(vm)
            session == null -> LoginScreen(vm)
            else -> LockGate(isLocked = { !vm.authState.allowsViewer }, lock = { SessionProgress(vm) }) {
                Column {
                    if (vm.unsavedSession) UnsavedSessionNotice()
                    SignedIn(vm, session, updater)
                }
            }
        }
    }
}

@Composable
private fun SessionProgress(vm: AppViewModel) {
    val retry = vm.authState in setOf(AuthState.STORAGE_RETRY, AuthState.RECONNECT, AuthState.REFUSED)
    Box(Modifier.fillMaxSize().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!retry) CircularProgressIndicator()
            Text(
                stringResource(
                    when {
                        vm.authState == AuthState.REFUSED -> R.string.auth_uncertain_refusal
                        vm.authState == AuthState.STORAGE_RETRY && vm.canReplaceKey -> R.string.auth_replace_saved
                        vm.authState == AuthState.STORAGE_RETRY -> R.string.auth_storage_retry
                        vm.loaded -> R.string.auth_reconnecting
                        else -> R.string.auth_loading
                    },
                ),
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (retry) {
                TextButton(onClick = vm::retryAuth) { Text(stringResource(R.string.retry)) }
                if (!vm.loaded && vm.canReplaceKey) {
                    TextButton(onClick = vm::replaceSavedSession) { Text(stringResource(R.string.auth_sign_in_again)) }
                } else if (vm.loaded) {
                    TextButton(onClick = vm::leaveReconnectingSession) {
                        Text(stringResource(if (vm.authState == AuthState.REFUSED) R.string.auth_sign_in_again else R.string.set_sign_out))
                    }
                }
            }
        }
    }
}

@Composable
private fun SignedIn(vm: AppViewModel, session: Session, updater: AppUpdater?) {
    val context = LocalContext.current
    // Thumbnails go through the session's client so they carry the login token; memory only, never on disk.
    val imageLoader = remember(vm, session.client) { vm.images.get(context, session.client) }

    // Back closes the top screen; with none, another tab returns to Cameras, and only there leaves the app.
    BackHandler(enabled = vm.nav.overlays.isNotEmpty() || vm.nav.tab != Tab.CAMERAS) {
        if (!vm.nav.back()) vm.nav.tab = Tab.CAMERAS
    }

    // Keep counts and badges current while the app is on screen: the live feed
    // pushes changes as they happen, and polling stands in while it is down.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val clock = LocalClock.current
    // Also restarted when the tunnel goes up or down, since the open feed is on the old route.
    LaunchedEffect(session.client, vm.remoteAccess?.routeChanges) {
        // The feed is closed while the app is away, so on each return after the first start
        // it also fetches what changed meanwhile; the first start has just loaded everything.
        var started = false
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            vm.reviewStore.calendar.onForeground(vm.reviewStore.today(clock()))
            val returning = started
            started = true
            if (returning) vm.reviewStore.expire()
            launch { vm.reviewStore.followExpiry() }
            launch {
                context.timeChanges().collectLatest {
                    vm.reviewStore.fetches.recheckClock(session.api)
                    vm.reviewStore.expire()
                }
            }
            launch { vm.feed.follow(returning) }
            while (true) {
                delay(60_000)
                vm.reviewStore.expire()
                if (vm.reviewStore.needsPoll(vm.feed.connected)) vm.refreshRecentReviews()
            }
        }
    }
    val reportCameraOutage = vm.hasUnreachableCameraLoad && vm.allowAutomaticRouteChecks
    LaunchedEffect(vm, reportCameraOutage) {
        if (reportCameraOutage) vm.remoteAccess?.outage?.reportUnreachable()
    }
    val locked = LocalLocked.current
    LaunchedEffect(updater, locked) {
        if (updater != null && !locked) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                updater.checkIfDue()
            }
        }
    }

    val snackbar = remember { SnackbarHostState() }
    val res = LocalResources.current
    LaunchedEffect(vm.settingsSaveFailed) {
        if (vm.settingsSaveFailed) {
            snackbar.showSnackbar(res.getString(R.string.settings_save_failed), withDismissAction = true)
            vm.settingsSaveFailed = false
        }
    }
    LaunchedEffect(vm.refusedResource) {
        vm.refusedResource?.let { resource ->
            snackbar.showSnackbar(res.getString(resource.message), withDismissAction = true)
            vm.resourceNoticeShown()
        }
    }
    LaunchedEffect(vm.reviewMessage) {
        vm.reviewMessage?.let { notice ->
            val undoable = notice.undoIds.isNotEmpty()
            val result = snackbar.showSnackbar(
                notice.text.resolve(res),
                actionLabel = if (undoable) res.getString(R.string.rev_undo) else null,
                withDismissAction = !undoable,
                // Long either way: an Undo needs time to read and reach.
                duration = SnackbarDuration.Long,
            )
            vm.reviewMessageShown()
            if (result == SnackbarResult.ActionPerformed) vm.undoReview(notice)
        }
    }

    LaunchedEffect(vm.search.notice) {
        vm.search.notice?.let { text ->
            snackbar.showSnackbar(text.resolve(res), withDismissAction = true, duration = SnackbarDuration.Long)
            vm.search.noticeShown()
        }
    }
    LaunchedEffect(vm.clips.notice) {
        vm.clips.notice?.let { text ->
            snackbar.showSnackbar(text.resolve(res), withDismissAction = true, duration = SnackbarDuration.Long)
            vm.clips.noticeShown()
        }
    }
    ShareSheet(vm.clips.share, onShown = { vm.clips.shared() })

    Box(Modifier.fillMaxSize()) {
        val sessionLost = remember(vm, session) { { vm.sessionRefused(session) } }
        CompositionLocalProvider(
            LocalSnapshots provides vm.snapshots,
            LocalSnapshotIntervals provides rememberSnapshotIntervals(vm.remoteAccess?.status),
            LocalSessionLost provides sessionLost,
            LocalSessionExit provides confirmedSessionExit(session.settings.username.isEmpty(), vm::logout),
            LocalObjectAttributes provides vm.reviewStore.objectAttributes,
            LocalReviewPeek provides remember(session) { ReviewPeek() },
        ) {
            ProvideTickingNow { Screens(vm, session, imageLoader, updater) }
        }
        AppSnackbarHost(
            snackbar,
            Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                // Clear the bottom bar on the tabs.
                .padding(bottom = if (vm.nav.overlays.isEmpty()) 80.dp else 0.dp),
        )
    }
}

/** A floating, rounded toast like T3 Code's, lifted off the sheet. */
@Composable
internal fun AppSnackbarHost(state: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(state, modifier) { data ->
        Snackbar(
            data,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            shape = RoundedCornerShape(26.dp),
            containerColor = Palette.SurfaceHigh,
            contentColor = Palette.TextPrimary,
            actionColor = Palette.AccentText,
            dismissActionContentColor = Palette.TextSecondary,
        )
    }
}

@Composable
private fun Screens(vm: AppViewModel, session: Session, imageLoader: ImageLoader, updater: AppUpdater?) {
    // Each screen keeps what it saves (its scroll position and folded days) while
    // others are pushed over it, and forgets it once closed, so opening it again starts afresh.
    val states = rememberSaveableStateHolder()
    val overlays = vm.nav.overlays
    val keys = overlays.mapIndexed(::screenKey)
    val composed = remember { mutableSetOf<String>() }
    LaunchedEffect(keys) {
        (composed - keys.toSet()).forEach(states::removeState)
        composed.retainAll(keys.toSet())
        composed += keys
    }
    val kept = rememberKeptGrid(overlays, keys)
    // Keyed, so a grid kept beneath carries on as it was when Back brings it to the top.
    Box(Modifier.fillMaxSize()) {
        listOfNotNull(kept, keys.lastOrNull() ?: TABS_KEY).forEach { screen ->
            key(screen) {
                val covered = screen == kept
                states.SaveableStateProvider(screen) {
                    Layer(covered) {
                        val overlay = overlays.getOrNull(keys.indexOf(screen))
                        if (overlay == null) {
                            Tabs(vm, session, imageLoader, updater)
                        } else {
                            OverlayScreen(vm, session, imageLoader, overlay, covered)
                        }
                    }
                }
            }
        }
    }
}

/**
 * What a pushed screen's state is kept under. Stepping to an older or newer item
 * keeps the event screen itself, so fullscreen and its turn of the screen carry on.
 */
private fun screenKey(index: Int, overlay: Overlay): String = if (overlay is Overlay.Event) "$index:event" else "$index:$overlay"

@Composable
private fun OverlayScreen(vm: AppViewModel, session: Session, imageLoader: ImageLoader, overlay: Overlay, covered: Boolean) {
    when (overlay) {
        is Overlay.CameraReviews -> Box(Modifier.fillMaxSize().background(Palette.Chrome).navigationBarsPadding()) {
            ReviewScreen(vm, session, imageLoader)
        }
        is Overlay.CameraDetail -> vm.cameraByName(overlay.camera)
            ?.let { CameraDetailScreen(vm, session, it, imageLoader) }
            ?: Unavailable(vm, vm.cameras, onRetry = vm::refreshCameras)
        is Overlay.Event -> vm.reviewById(overlay.reviewId)
            ?.let { EventScreen(vm, session, it, imageLoader) }
            // An event open before a restart may still be on its way back from the server.
            ?: Unavailable(
                vm,
                vm.historicalEvents.unavailable(overlay.reviewId),
                onRetry = { vm.historicalEvents.restore(session.api, overlay.reviewId) },
            )
        is Overlay.Recording -> vm.cameraByName(overlay.camera)
            ?.let { RecordingScreen(vm, session, it, overlay.minutes, overlay.end) }
            ?: Unavailable(vm, vm.cameras, onRetry = vm::refreshCameras)
        is Overlay.Timeline -> vm.cameraByName(overlay.camera)
            ?.let { TimelineScreen(vm, session, it, overlay) }
            ?: Unavailable(vm, vm.cameras, onRetry = vm::refreshCameras)
        is Overlay.Moment -> MomentScreen(vm, session, overlay, imageLoader)
        is Overlay.LiveGrid -> LiveGridScreen(vm, session, overlay.cameras, covered)
        Overlay.Health -> {
            val tunnelStatus = vm.remoteAccess?.status
            val usingAppTunnel = tunnelStatus == TunnelStatus.Connected || tunnelStatus == TunnelStatus.Connecting
            HealthScreen(
                health = vm.health.value,
                refreshing = vm.health.manualRefreshing,
                updatedAt = vm.health.status.updatedAt,
                cachedAt = vm.health.status.cachedAt,
                cameraLabel = vm::cameraLabel,
                onOpenCamera = { vm.nav.push(Overlay.CameraDetail(it)) },
                onRefresh = {
                    vm.health.refreshNow(session.api)
                    vm.healthHistory.refreshNow(session.api)
                },
                onRetry = { vm.health.retry(session.api) },
                onBack = vm.nav::back,
                followKey = session.client,
                follow = { vm.health.follow(session.api, HEALTH_REFRESH_MS) },
                history = vm.healthHistory.history,
                historyRange = vm.healthHistory.range,
                historyLoading = vm.healthHistory.loadingRange,
                onSelectHistoryRange = { vm.healthHistory.selectRange(it, session.api) },
                followHistory = { vm.healthHistory.follow(session.api) },
                isAdmin = vm.controls.isAdmin,
                usingAppTunnel = usingAppTunnel,
                serverBaseUrl = session.settings.baseUrl,
                restartState = vm.healthRestart.state,
                onRestart = {
                    val uptime = (vm.health.value as? Remote.Ready)?.value?.service?.uptimeSeconds
                    vm.healthRestart.restart(session.api, uptime)
                },
                onClearRestartTransient = vm.healthRestart::clearTransient,
            )
        }
        Overlay.TunnelLog -> vm.remoteAccess?.let { TunnelLogScreen(it, vm.savedSettings.baseUrl, onBack = vm.nav::back) }
            ?: Unavailable(vm, source = null)
        is Overlay.SavedClips -> SavedClipsScreen(vm, session, overlay.playingId)
        Overlay.Search -> SearchScreen(vm, session, imageLoader)
    }
}

/** The tabs and the bar to switch between them; each tab keeps its state while another shows. */
@Composable
private fun Tabs(vm: AppViewModel, session: Session, imageLoader: ImageLoader, updater: AppUpdater?) {
    val states = rememberSaveableStateHolder()
    Scaffold(
        bottomBar = {
            NavigationBar(containerColor = Palette.Chrome) {
                Tab.entries.forEach { tab ->
                    val selected = vm.nav.tab == tab
                    NavigationBarItem(
                        selected = selected,
                        onClick = { vm.nav.selectTab(tab) },
                        icon = {
                            val badge = if (tab == Tab.REVIEW && vm.trackReviews) vm.unreviewedAlerts else 0
                            val showUpdateDot = tab == Tab.SETTINGS && updater?.hasUpdate == true
                            val badgeText = when {
                                badge > 99 -> stringResource(R.string.rev_badge_more, 99)
                                else -> vm.reviewStore.countLabel(badge)
                            }
                            val updateDotDescription = stringResource(R.string.update_available_dot)
                            BadgedBox(
                                badge = {
                                    when {
                                        badge > 0 -> Badge { Text(badgeText) }
                                        showUpdateDot -> Badge(
                                            containerColor = Palette.Accent,
                                            modifier = Modifier.semantics { contentDescription = updateDotDescription },
                                        )
                                    }
                                },
                            ) {
                                Icon(tab.icon(selected), contentDescription = null)
                            }
                        },
                        label = { Text(stringResource(tab.title)) },
                        colors = NavigationBarItemDefaults.colors(indicatorColor = Palette.Outline),
                    )
                }
            }
        },
    ) { padding ->
        // Only the bottom bar's space is taken here; each screen pads for the status bar itself.
        // The header band shares the bottom bar's color, so each tab's sheet sits framed between them.
        Box(Modifier.fillMaxSize().background(Palette.Chrome).padding(bottom = padding.calculateBottomPadding())) {
            states.SaveableStateProvider(vm.nav.tab.name) {
                when (vm.nav.tab) {
                    Tab.CAMERAS -> CamerasScreen(vm, session)
                    Tab.REVIEW -> ReviewScreen(vm, session, imageLoader)
                    Tab.SETTINGS -> SettingsScreen(vm, session, updater)
                }
            }
        }
    }
}

/** Opens the share sheet for [request], once. */
@Composable
private fun ShareSheet(request: ShareRequest?, onShown: () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(request) {
        request ?: return@LaunchedEffect
        onShown()
        val uri = request.uri.toUri()
        val send = Intent(Intent.ACTION_SEND)
            .setType(request.mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // The clip data carries the read grant through the chooser to the app picked.
        send.clipData = ClipData.newRawUri(null, uri)
        context.startActivity(Intent.createChooser(send, null))
    }
}

/**
 * A restored screen whose camera or event is not in [source], the list it comes from:
 * still loading, failed to load (with the reason and a retry), or gone from the server.
 */
@Composable
private fun Unavailable(vm: AppViewModel, source: Remote<*>?, onRetry: () -> Unit = {}) {
    Column(Modifier.fillMaxSize()) {
        IconButton(onClick = { vm.nav.back() }, modifier = Modifier.statusBarsPadding().padding(start = 4.dp, top = 4.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.navigate_back))
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when (source) {
                Remote.Loading -> CircularProgressIndicator()
                // The list did not load, so whether it is still there is not known yet.
                is Remote.Failed -> RemoteContent(source, onRetry = onRetry) {}
                else -> EmptyState(
                    Icons.Outlined.EventBusy,
                    stringResource(R.string.rev_unavailable_title),
                    detail = stringResource(R.string.rev_unavailable_detail),
                    action = EmptyAction(stringResource(R.string.rev_go_back)) { vm.nav.back() },
                )
            }
        }
    }
}

@get:StringRes
private val Tab.title: Int
    get() = when (this) {
        Tab.CAMERAS -> R.string.rev_tab_cameras
        Tab.REVIEW -> R.string.rev_tab_review
        Tab.SETTINGS -> R.string.rev_tab_settings
    }

private fun Tab.icon(selected: Boolean): ImageVector = when (this) {
    Tab.CAMERAS -> if (selected) Icons.Filled.Videocam else Icons.Outlined.Videocam
    Tab.REVIEW -> if (selected) Icons.Filled.VideoLibrary else Icons.Outlined.VideoLibrary
    Tab.SETTINGS -> if (selected) Icons.Filled.Settings else Icons.Outlined.Settings
}

private const val TABS_KEY = "tabs"

/**
 * Owned by [AppViewModel] so the memory-only [ImageLoader] survives activity recreations
 * (such as font or display size changes), while sign-out, server switches, and view-model
 * disposal empty the cache immediately without waiting for recomposition.
 */
internal class SessionImageLoader : AutoCloseable {
    private var client: OkHttpClient? = null
    private var cache: RetainedMemoryCache? = null
    private var loader: ImageLoader? = null

    fun get(context: Context, sessionClient: OkHttpClient): ImageLoader {
        if (client === sessionClient) loader?.let { return it }
        clear()
        val app = context.applicationContext
        val retained = RetainedMemoryCache(MemoryCache.Builder().maxSizePercent(app).build())
        val built = ImageLoader.Builder(app)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { sessionClient })) }
            .memoryCache(retained)
            .diskCache(null)
            .build()
        client = sessionClient
        cache = retained
        loader = built
        return built
    }

    fun clear() {
        val oldLoader = loader
        val oldCache = cache
        loader = null
        cache = null
        client = null
        // Release after shutdown: ImageLoader.shutdown() calls RetainedMemoryCache.clear(),
        // which only trims to the background budget, so release() must follow to empty it.
        oldLoader?.shutdown()
        oldCache?.release()
    }

    override fun close() = clear()
}

/**
 * Wraps Coil's [MemoryCache] for a memory-only loader (`diskCache(null)`).
 *
 * [clear] deliberately breaks the normal [MemoryCache.clear] contract: Coil's
 * `AndroidSystemCallbacks.onTrimMemory` (at `TRIM_MEMORY_BACKGROUND` and above),
 * `onLowMemory`, and `ImageLoader.shutdown()` all call [clear], which would otherwise
 * wipe every seen thumbnail as soon as the app goes to the background. Instead, [clear]
 * trims to [backgroundBytes] (4 MiB) so recently seen thumbnails survive an outage.
 * Callers tearing down a session MUST call [release] after `ImageLoader.shutdown()` to
 * empty the underlying cache completely.
 */
internal class RetainedMemoryCache(
    private val delegate: MemoryCache,
    private val backgroundBytes: Long = BACKGROUND_CACHE_BYTES,
) : MemoryCache by delegate {
    /** Trims to [backgroundBytes] rather than emptying; called by Coil on background trim and shutdown. */
    override fun clear() {
        delegate.trimToSize(minOf(backgroundBytes, delegate.maxSize))
    }

    /** Empties the underlying cache completely; must be called after `ImageLoader.shutdown()`. */
    fun release() = delegate.clear()

    private companion object {
        const val BACKGROUND_CACHE_BYTES = 4L * 1024 * 1024
    }
}
