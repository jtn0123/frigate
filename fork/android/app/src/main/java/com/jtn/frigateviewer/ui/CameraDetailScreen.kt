package com.jtn.frigateviewer.ui

import android.graphics.Rect
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.NightsStay
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.Severity
import kotlinx.coroutines.delay

@Composable
fun CameraDetailScreen(vm: AppViewModel, session: Session, camera: Camera, imageLoader: ImageLoader) {
    val landscape = isLandscape()
    val setFullscreen = rememberFullscreenToggle()
    var muted by rememberSaveable { mutableStateOf(true) }
    // Sub streams start faster and use far less data; main is full resolution.
    val streams = camera.liveStreams.values.toList().ifEmpty { listOf(camera.name) }
    val streamNames = camera.liveStreams.keys.toList()
    val streamIndex = streams.indexOf(vm.savedSettings.cameraStreams[camera.name]).coerceAtLeast(0)
    val stream = streams[streamIndex]
    var liveState by remember(stream) { mutableStateOf(LiveState.CONNECTING) }
    val hasLive = vm.hasLiveVideo(camera)
    // Each tap on a failed stream's status starts it again, as a new route to the server would.
    var liveRetries by remember(stream) { mutableIntStateOf(0) }
    // Tapping the video shows it alone, larger, to pinch and zoom into.
    var expanded by rememberSaveable(camera.name) { mutableStateOf(false) }
    val zoom = remember(camera.name) { ZoomState() }
    val zoomable = expanded || landscape
    LaunchedEffect(zoomable) { if (!zoomable) zoom.reset() }
    BackHandler(enabled = expanded && !landscape) { expanded = false }
    // Back leaves fullscreen before it leaves the camera.
    FullscreenBackHandler(landscape, setFullscreen)
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val hasSettings = (hasLive && streams.size > 1) || vm.controls.isAdmin

    ImmersiveEffect(landscape || expanded)

    // Leaving the app while live video plays keeps it going in a floating window.
    val pip = LocalPip.current
    val inPip = pip?.inPip == true
    val canFloat = hasLive && liveState.showsVideo
    // Short refills still show their status to anyone who focuses the badge.
    var announceStatus by remember(liveState) { mutableStateOf(liveState != LiveState.BUFFERING) }
    LaunchedEffect(liveState) {
        if (liveState == LiveState.BUFFERING) {
            delay(BUFFERING_ANNOUNCEMENT_MS - LiveRetry.REFILL_GRACE_MS)
            announceStatus = true
        }
    }
    DisposableEffect(pip, camera.name, canFloat) {
        pip?.offer(if (canFloat) camera.aspectRatio else null)
        onDispose { pip?.offer(null) }
    }

    val fullControls = (landscape || expanded) && !inPip
    val layoutDirection = LocalLayoutDirection.current
    val videoContent: @Composable (Modifier, PaddingValues) -> Unit = { modifier, overlap ->
        Box(
            modifier
                .background(Color.Black)
                .onGloballyPositioned { coordinates ->
                    val box = coordinates.boundsInWindow()
                    pip?.videoBounds(Rect(box.left.toInt(), box.top.toInt(), box.right.toInt(), box.bottom.toInt()))
                },
        ) {
            val showLarger = stringResource(R.string.cam_show_larger)
            val media = if (zoomable) {
                Modifier.zoomable(zoom)
            } else {
                Modifier.clickable(interactionSource = null, indication = null, onClickLabel = showLarger) { expanded = true }
            }
            val viewLabel = when {
                hasLive && liveState == LiveState.PLAYING -> R.string.cam_live_view
                hasLive && liveState == LiveState.BUFFERING -> R.string.status_camera_buffering
                else -> R.string.status_camera_preview
            }
            val liveView = stringResource(viewLabel, camera.label)
            Box(Modifier.fillMaxSize().then(media).semantics { contentDescription = liveView }) {
                if (hasLive) {
                    LiveVideo(
                        session = session,
                        camera = camera.name,
                        stream = stream,
                        muted = muted,
                        onState = { liveState = it },
                        modifier = Modifier.fillMaxSize(),
                        route = (vm.remoteAccess?.routeChanges ?: 0) + liveRetries,
                    )
                } else {
                    // The picture is this camera's only view, so it stays quick, but only as large as it shows.
                    FittedLiveFrame(
                        session.api,
                        camera.name,
                        intervalMs = LocalSnapshotIntervals.current.detail,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            // The floating window is too small for controls; it has its own.
            if (inPip && canFloat && liveState == LiveState.PLAYING) return@Box
            val status = if (hasLive) liveState.label else R.string.status_stream_missing
            val overlapStart = overlap.calculateStartPadding(layoutDirection)
            val overlapEnd = overlap.calculateEndPadding(layoutDirection)
            // Fullscreen puts Back or Close top-left, so the status moves out of its way and clears overlapping bars.
            val place = Modifier
                .align(if (fullControls) Alignment.TopEnd else Alignment.TopStart)
                .padding(start = overlapStart, top = overlap.calculateTopPadding(), end = overlapEnd)
            // TalkBack reads out each change of status, which otherwise only shows.
            if (hasLive && liveState.fallback && !inPip) {
                RetryLivePill(stringResource(status), place.padding(4.dp)) { liveRetries++ }
            } else {
                LivePill(stringResource(status), live = status == R.string.cam_status_live, place.padding(10.dp), announce = announceStatus)
            }
            if (inPip) return@Box
            Row(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(start = overlapStart, end = overlapEnd, bottom = overlap.calculateBottomPadding())
                    .padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasLive) {
                    OverlayIconButton(
                        if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                        stringResource(if (muted) R.string.cam_unmute else R.string.cam_mute),
                        state = stringResource(if (muted) R.string.cam_muted else R.string.cam_sound_on),
                    ) { muted = !muted }
                }
                // Fullscreen has no header, so its settings and the motor are here.
                if (landscape && hasSettings) {
                    OverlayIconButton(Icons.Outlined.Tune, stringResource(R.string.cam_settings)) { showSettings = true }
                }
                pip?.takeIf { canFloat && it.supported }?.let { window ->
                    OverlayIconButton(Icons.Filled.PictureInPictureAlt, stringResource(R.string.cam_picture_in_picture)) { window.enter() }
                }
                OverlayIconButton(
                    if (landscape) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                    stringResource(if (landscape) R.string.cam_exit_fullscreen else R.string.cam_fullscreen),
                ) { setFullscreen(!landscape) }
            }
        }
    }

    // Over either layout, so an open sheet stays open when the phone turns.
    if (showSettings && !inPip) {
        CameraSettingsSheet(
            vm,
            camera,
            streamNames = if (hasLive) streamNames else emptyList(),
            streamIndex = streamIndex,
            onStream = { vm.chooseCameraStream(camera.name, streams[it]) },
            onDismiss = { showSettings = false },
        )
    }

    // Keep the player and its effects in the same composition when Home opens PiP during a refill.
    val videoOnly = inPip || landscape
    val full = videoOnly || expanded
    Column(Modifier.fillMaxSize().background(if (full) Color.Black else Palette.Chrome)) {
        if (!full) {
            DetailHeader(camera.label, onBack = { vm.nav.back() }) {
                CameraSteps(vm, camera)
                if (hasSettings) {
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Outlined.Tune, contentDescription = stringResource(R.string.cam_settings))
                    }
                }
            }
        }
        BoxWithConstraints(
            Modifier.fillMaxWidth().then(if (full) Modifier.weight(1f) else Modifier.padding(horizontal = 12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            // Portrait cameras would push everything else off screen, so cap the height.
            // Expanded, the video is as large as fits the screen, whichever side limits it.
            val heightFirst = camera.aspectRatio < 1f || (expanded && maxHeight < maxWidth / camera.aspectRatio)
            val fit = if (videoOnly) {
                Modifier.aspectRatio(camera.aspectRatio)
            } else {
                Modifier.fillMaxWidth()
                    .then(if (expanded) Modifier else Modifier.heightIn(max = maxWidth * 1.1f))
                    .aspectRatio(camera.aspectRatio, matchHeightConstraintsFirst = heightFirst)
                    .then(if (expanded) Modifier else Modifier.clip(RoundedCornerShape(20.dp)))
            }
            // Pad only the portion of safeDrawing that overlaps the centered video box, never double-padding pillarboxes/letterboxes.
            val overlap = if (fullControls) {
                val safe = WindowInsets.safeDrawing.asPaddingValues()
                val videoWidth = minOf(maxWidth, maxHeight * camera.aspectRatio)
                val videoHeight = minOf(maxHeight, maxWidth / camera.aspectRatio)
                val gapX = ((maxWidth - videoWidth) / 2).coerceAtLeast(0.dp)
                val gapY = ((maxHeight - videoHeight) / 2).coerceAtLeast(0.dp)
                PaddingValues(
                    start = (safe.calculateStartPadding(layoutDirection) - gapX).coerceAtLeast(0.dp),
                    top = (safe.calculateTopPadding() - gapY).coerceAtLeast(0.dp),
                    end = (safe.calculateEndPadding(layoutDirection) - gapX).coerceAtLeast(0.dp),
                    bottom = (safe.calculateBottomPadding() - gapY).coerceAtLeast(0.dp),
                )
            } else {
                PaddingValues(0.dp)
            }
            videoContent(fit, overlap)
            if (landscape && !inPip) {
                val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                Box(Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(4.dp)) {
                    OverlayIconButton(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.cam_back)) {
                        dispatcher?.onBackPressed()
                    }
                }
            } else if (expanded && !inPip) {
                Box(Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(4.dp)) {
                    OverlayIconButton(Icons.Filled.Close, stringResource(R.string.cam_close)) { expanded = false }
                }
            }
        }
        if (!full) {
            TabSheet(Modifier.padding(top = 12.dp)) {
                PullToRefreshBox(isRefreshing = vm.refreshingReviews, onRefresh = vm::refreshReviews) {
                    CameraActivity(vm, session, camera, imageLoader)
                }
            }
        }
    }
}

@Composable
private fun CameraSteps(vm: AppViewModel, camera: Camera) {
    val cameras = (vm.cameras as? Remote.Ready)?.value.orEmpty()
    val index = cameras.indexOfFirst { it.name == camera.name }
    if (index < 0 || cameras.size < 2) return
    val previous = cameras.getOrNull(index - 1)
    val next = cameras.getOrNull(index + 1)
    IconButton(enabled = previous != null, onClick = { previous?.let { vm.nav.replace(Overlay.CameraDetail(it.name)) } }) {
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, stringResource(R.string.camera_previous))
    }
    IconButton(enabled = next != null, onClick = { next?.let { vm.nav.replace(Overlay.CameraDetail(it.name)) } }) {
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, stringResource(R.string.camera_next))
    }
}

/** The camera's figures, recordings and last day of activity, under its video. */
@Composable
private fun CameraActivity(vm: AppViewModel, session: Session, camera: Camera, imageLoader: ImageLoader) {
    val clock = LocalClock.current
    val events = vm.reviewsFor(camera.name)
    val pageLimit = vm.reviewStore.pageLimitNotice
    val now = LocalNow.current
    val latest = events.maxOfOrNull { it.startTime }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, vm.session, session.api, camera.name) {
        if (vm.session !== session) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val waitMs = healthRefreshWaitMs(vm.health.status, clock())
                if (waitMs > 0L) delay(waitMs)
                vm.health.fetchOnce(session.api).join()
                delay(HEALTH_FRESH_MAX_AGE_MS)
            }
        }
    }
    val healthNotice = cameraHealthNotice(
        health = vm.health.value,
        cameraName = camera.name,
        cachedAt = vm.health.status.cachedAt,
        updatedAt = vm.health.status.updatedAt,
        nowMillis = maxOf(clock(), now),
    )
    LazyColumn(Modifier.fillMaxSize(), contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
        if (healthNotice != null) {
            item {
                CameraHealthNoticeLine(
                    notice = healthNotice,
                    onClick = {
                        if (vm.nav.overlays.dropLast(1).lastOrNull() == Overlay.Health) {
                            vm.nav.back()
                        } else {
                            vm.nav.push(Overlay.Health)
                        }
                    },
                )
            }
        }
        if (vm.reviewStore.activityNotice == null) {
            item {
                StatRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp)) {
                    Stat(
                        stringResource(R.string.cam_stat_alerts),
                        vm.reviewStore.countLabel(events.count { it.isAlert }),
                        Palette.Alert,
                    ) {
                        vm.visitCameraReviews(camera.name, Severity.ALERT)
                    }
                    Stat(
                        stringResource(R.string.cam_stat_detections),
                        vm.reviewStore.countLabel(events.count { !it.isAlert }),
                        Palette.Detection,
                    ) {
                        vm.visitCameraReviews(camera.name, Severity.DETECTION)
                    }
                    Stat(
                        stringResource(R.string.cam_stat_last_activity),
                        // "12m", "3h" or "now": a full "12m ago" does not fit a third of the width.
                        latest?.let { timeSince(it, now).resolve() }
                            ?: stringResource(if (pageLimit == null) R.string.cam_stat_none else R.string.status_unknown),
                        Palette.TextPrimary,
                        spokenValue = latest?.let { spokenAge(it, now).resolve() },
                    )
                }
            }
        }
        item {
            SectionLabel(stringResource(R.string.cam_recordings), Modifier.padding(start = 20.dp, end = 16.dp, top = 14.dp))
            // Four chips do not fit a phone's width, so the row scrolls.
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AssistChip(
                    onClick = { vm.nav.push(Overlay.Timeline(camera.name, clock() / 1000 - TIMELINE_START_SECONDS, rolling = true)) },
                    label = { Text(stringResource(R.string.cam_timeline)) },
                    leadingIcon = { Icon(Icons.Outlined.Timeline, null, Modifier.size(AssistChipDefaults.IconSize)) },
                )
                listOf(
                    15 to R.string.cam_last_15_min,
                    60 to R.string.cam_last_hour,
                    360 to R.string.cam_last_6_hours,
                ).forEach { (minutes, label) ->
                    AssistChip(
                        onClick = { vm.nav.openRecording(camera.name, minutes) },
                        label = { Text(stringResource(label)) },
                        leadingIcon = { Icon(Icons.Outlined.History, null, Modifier.size(AssistChipDefaults.IconSize)) },
                    )
                }
            }
        }
        item {
            SectionLabel(
                stringResource(R.string.cam_activity_24h),
                Modifier.padding(start = 20.dp, end = 16.dp, top = 14.dp, bottom = 6.dp),
            )
        }
        val serverUnreachable = vm.remoteAccess?.unreachable == true || vm.hasUnreachableCameraLoad
        if (vm.reviewStore.activityNotice(serverUnreachable) != null) {
            item { ActivityNotice(vm, serverUnreachable = serverUnreachable) }
        } else if (pageLimit != null) {
            item { InfoNotice(pageLimit.resolve()) }
        } else if (events.isEmpty()) {
            item {
                EmptyState(
                    Icons.Outlined.NightsStay,
                    stringResource(R.string.cam_all_quiet),
                    detail = stringResource(R.string.cam_all_quiet_detail),
                )
            }
        }
        items(events, key = { it.id }) { item ->
            ReviewRow(
                item,
                vm.cameraLabel(item.camera),
                session,
                imageLoader,
                showCamera = false,
                trackReviews = vm.trackReviews,
                onSwipe = { vm.swipeReviewed(item) },
            ) {
                vm.openEvent(item)
            }
        }
    }
}

/** Quiet one-line health notice shown on camera detail when the cached summary flags a problem or warning. */
@Composable
private fun CameraHealthNoticeLine(notice: CameraHealthNotice, onClick: () -> Unit) {
    val isProblem = notice.status == CameraHealthStatus.PROBLEM
    val tint = if (isProblem) healthProblemColor() else healthWarnColor()
    val icon = if (isProblem) Icons.Outlined.ErrorOutline else Icons.Outlined.WarningAmber
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = stringResource(R.string.health_open_server_health), onClick = onClick)
            .semantics(mergeDescendants = true) {}
            .heightIn(min = 48.dp)
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Text(
            notice.text.resolve(),
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.TextSecondary,
            modifier = Modifier.weight(1f),
        )
        Icon(
            Icons.Outlined.ChevronRight,
            contentDescription = null,
            tint = Palette.TextSecondary.copy(alpha = HEALTH_NOTICE_CHEVRON_ALPHA),
            modifier = Modifier.size(18.dp),
        )
    }
}

private const val HEALTH_NOTICE_CHEVRON_ALPHA = 0.42f

/** A figure for the last 24 hours; tapping one with [onClick] lists its items. */
@Composable
internal fun Stat(
    label: String,
    value: String,
    color: Color,
    modifier: Modifier = Modifier,
    spokenValue: String? = null,
    footer: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val showLabel = stringResource(R.string.cam_stat_show, label)
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Surface)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = showLabel, onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        // The figure stays on one line, and [StatRow] makes room for it; the label wraps.
        Text(
            value,
            style = MaterialTheme.typography.titleLarge.merge(Tabular),
            color = color,
            fontWeight = FontWeight.Bold,
            softWrap = false,
            modifier = if (spokenValue == null) Modifier else Modifier.clearAndSetSemantics { contentDescription = spokenValue },
        )
        Text(label, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        footer?.invoke()
    }
}

/**
 * [Stat]s side by side in equal shares of the width and as tall as the tallest, or with
 * large text, when one of them would have to break a word or its figure to fit its share,
 * one above another across the whole width.
 */
@Composable
internal fun StatRow(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { stats, constraints ->
        val gap = STAT_GAP.roundToPx()
        val width = constraints.maxWidth
        val share = (width - gap * (stats.size - 1)) / stats.size.coerceAtLeast(1)
        if (stats.all { it.minIntrinsicWidth(constraints.maxHeight) <= share }) {
            val height = stats.maxOfOrNull { it.minIntrinsicHeight(share) } ?: 0
            val tiles = stats.map { it.measure(Constraints.fixed(share, height)) }
            layout(width, height) { tiles.forEachIndexed { i, tile -> tile.placeRelative(i * (share + gap), 0) } }
        } else {
            val tiles = stats.map { it.measure(Constraints(minWidth = width, maxWidth = width)) }
            layout(width, tiles.sumOf { it.height } + gap * (tiles.size - 1).coerceAtLeast(0)) {
                var y = 0
                tiles.forEach { tile ->
                    tile.placeRelative(0, y)
                    y += tile.height + gap
                }
            }
        }
    }
}

private val STAT_GAP = 10.dp

/** The status of live video that gave up, as a button that tries it again. */
@Composable
internal fun RetryLivePill(label: String, modifier: Modifier, singleLine: Boolean = false, onRetry: () -> Unit) {
    Row(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClickLabel = stringResource(R.string.cam_retry_live), role = Role.Button, onClick = onRetry)
            .heightIn(min = 48.dp)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LivePill(label, live = false, Modifier.weight(1f, fill = false), announce = true, singleLine = singleLine)
        Icon(
            Icons.Filled.Refresh,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.padding(
                start = 4.dp,
            ).clip(RoundedCornerShape(6.dp)).background(Color(0xB3000000)).padding(2.dp).size(16.dp),
        )
    }
}

/** An icon button over video; [state] is read out by TalkBack for toggles, such as "Muted". */
@Composable
fun OverlayIconButton(icon: ImageVector, description: String, state: String? = null, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = if (state != null) Modifier.semantics { stateDescription = state } else Modifier) {
        Icon(
            icon,
            contentDescription = description,
            tint = Color.White,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0x99000000)).padding(5.dp),
        )
    }
}

/** The timeline opens a few minutes back, where there is something recorded to play. */
private const val TIMELINE_START_SECONDS = 300L

/** Total time without playback before a refill becomes a TalkBack live region. */
internal const val BUFFERING_ANNOUNCEMENT_MS = 3_000L
