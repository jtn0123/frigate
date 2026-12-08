package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.CameraActivity
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.Session

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CamerasScreen(vm: AppViewModel, session: Session) {
    val cameras = (vm.cameras as? Remote.Ready)?.value
    val settings by session.settingsFlow.collectAsState()
    val columns = settings.gridColumns
    val effectiveActivityNotice = if (vm.isUnconfirmedReviewTimeout && vm.remoteAccess?.unreachable != true) {
        null
    } else {
        vm.reviewStore.activityNotice
    }
    Column(Modifier.fillMaxSize()) {
        ScreenHeader(
            title = stringResource(R.string.cameras_title),
            subtitle = cameras?.let { list ->
                val toReview = if (vm.trackReviews) vm.unreviewedAlerts else 0
                vm.reviewStore.qualifyCounts(camerasSubtitle(list.size, toReview).resolve())
            },
        ) {
            if (cameras.orEmpty().size > 1) {
                IconButton(onClick = { vm.nav.push(Overlay.LiveGrid()) }) {
                    Icon(Icons.Outlined.LiveTv, contentDescription = stringResource(R.string.cameras_watch_several))
                }
            }
            IconButton(onClick = vm::toggleGridColumns) {
                Icon(
                    if (columns == 1) Icons.Outlined.GridView else Icons.Outlined.ViewAgenda,
                    contentDescription = stringResource(if (columns == 1) R.string.cameras_two_columns else R.string.cameras_one_column),
                )
            }
        }
        val rejected = Remote.Failed(Failure.CertificateRejected)
        val retryAll: () -> Unit = {
            vm.refreshCameras()
            vm.refreshReviews()
            vm.snapshots.reloadAll()
        }
        val serverUnreachable = vm.remoteAccess?.unreachable == true || vm.hasUnreachableCameraLoad
        val unconfirmedTimeout = vm.isUnconfirmedCameraTimeout
        val confirmOutage: () -> Unit = {
            val needsConfirm = !serverUnreachable && (vm.cameraStatus.cachedAt == null || vm.isUnconfirmedCameraTimeout)
            if (needsConfirm && !vm.cameraStatus.refreshing && !vm.startup.reading) {
                if (unconfirmedTimeout || vm.remoteAccess?.outage?.reportUnreachable() == null) {
                    vm.refreshCamerasSilently()
                }
            }
        }
        LaunchedEffect(vm.feed.outageSignal) {
            if (vm.feed.consumeOutageSignal()) confirmOutage()
        }
        val lastConnected = remember(vm) { ConnectedState(vm.feed.connected) }
        LaunchedEffect(vm, vm.feed.connected) {
            val reconnected = vm.feed.connected && !lastConnected.value
            lastConnected.value = vm.feed.connected
            if (vm.feed.connected) {
                val recovering = vm.cameraStatus.cachedAt != null || vm.remoteAccess?.unreachable == true || vm.cameras is Remote.Failed
                if (reconnected && !vm.hasUnreachableCameraLoad) vm.remoteAccess?.outage?.clear()
                val shouldRecover = recovering && (reconnected || vm.feed.reconnectedSinceOutage)
                if (shouldRecover && vm.remoteAccess?.outage?.reportReachable() == null) {
                    vm.refreshCamerasSilently()
                }
            }
        }
        TabSheet(scrollable = vm.cameras == rejected && vm.remoteAccess?.unreachable == true) {
            if (showCameraRemoteHelp(vm, onRetry = retryAll)) return@TabSheet
            RemoteContent(vm.cameras, onRetry = retryAll, placeholder = { CameraGridSkeleton(columns) }) { list ->
                PullToRefreshBox(
                    isRefreshing = vm.cameraStatus.refreshing || (vm.refreshingReviews && vm.reviews is Remote.Ready),
                    onRefresh = retryAll,
                ) {
                    if (list.isEmpty()) {
                        EmptyState(
                            Icons.Outlined.VideocamOff,
                            stringResource(R.string.no_cameras),
                            detail = stringResource(R.string.cameras_none_detail),
                            action = EmptyAction(stringResource(R.string.refresh)) { vm.refreshCameras() },
                        )
                    } else {
                        BoxWithConstraints {
                            // Phones get the chosen 1 or 2 columns; tablets fit as many as the width allows.
                            val cells = if (maxWidth < 600.dp) {
                                StaggeredGridCells.Fixed(columns)
                            } else {
                                StaggeredGridCells.Adaptive(if (columns == 1) 420.dp else 260.dp)
                            }
                            val grid = rememberLazyStaggeredGridState()
                            LaunchedEffect(grid) { vm.nav.tabReselected.collect { if (it == Tab.CAMERAS) grid.scrollToItem(0) } }
                            val visible by remember(grid) {
                                derivedStateOf { grid.layoutInfo.visibleItemsInfo.mapTo(mutableSetOf()) { it.key } }
                            }
                            val picturesUnreachable by remember(list, vm.snapshots) {
                                derivedStateOf {
                                    val active = list.filter { it.enabled && it.name in visible }
                                    active.isNotEmpty() &&
                                        active.all { vm.snapshots[it.name].consecutiveUnreachable >= PICTURE_OUTAGE_FAILURES }
                                }
                            }
                            var hadUnreachablePictures by remember { mutableStateOf(false) }
                            LaunchedEffect(picturesUnreachable) {
                                if (picturesUnreachable) {
                                    hadUnreachablePictures = true
                                    confirmOutage()
                                } else if (hadUnreachablePictures) {
                                    hadUnreachablePictures = false
                                    if (!vm.hasUnreachableCameraLoad) {
                                        vm.remoteAccess?.outage?.clear()
                                        vm.remoteAccess?.outage?.reportReachable()
                                    }
                                }
                            }
                            LazyVerticalStaggeredGrid(
                                state = grid,
                                columns = cells,
                                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalItemSpacing = 10.dp,
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                items(list, key = { it.name }) { camera ->
                                    CameraTile(
                                        api = session.api,
                                        capped = vm.reviewStore.capped,
                                        camera = camera,
                                        visible = camera.name in visible,
                                        summary = vm.reviewSummary(camera.name),
                                        activityNotice = effectiveActivityNotice,
                                        now = if (vm.feed.connected) {
                                            vm.feed.activity[camera.name]?.let(
                                                ::activityLabel,
                                            )?.resolve()
                                        } else {
                                            null
                                        },
                                        compact = columns > 1,
                                        trackReviews = vm.trackReviews,
                                        hasReviews = vm.reviews is Remote.Ready,
                                        outage = serverUnreachable,
                                        onClick = { vm.nav.openCamera(camera.name) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CameraTile(
    api: FrigateApi,
    camera: Camera,
    summary: CameraSummary,
    activityNotice: UiText?,
    /** What the camera sees right now, such as "Person" or "Motion", from the live feed. */
    now: String?,
    compact: Boolean,
    trackReviews: Boolean,
    capped: Boolean = false,
    visible: Boolean = true,
    hasReviews: Boolean = false,
    outage: Boolean = false,
    onClick: () -> Unit,
) {
    val toReview = if (trackReviews) summary.unreviewedAlerts else 0
    val nowMillis = LocalNow.current
    val res = LocalResources.current
    val latestTitle = summary.latest?.title(LocalObjectAttributes.current).orEmpty()
    val activity = summary.latest?.let { latest ->
        stringResource(
            R.string.camera_tile_activity,
            latestTitle,
            timeAgo(latest.startTime, nowMillis).resolve(),
        )
    } ?: when {
        activityNotice != null && !hasReviews -> null
        else -> stringResource(if (capped) R.string.status_no_matches else R.string.camera_tile_no_activity)
    }
    // Its picture is out of date, so a screen reader says so as well as the tag on it. Derived,
    // so each new picture does not compose the tile again, only a change of what is said.
    // While an outage notice shows above the grid, drop only the tile's stale-picture age so tiles
    // stay quiet and never disagree with the notice; keep offline, cached, and unavailable labels.
    val snapshots = LocalSnapshots.current
    val showPictureAge = !outage
    val pictureStatus by remember(snapshots, camera.name, camera.enabled, showPictureAge) {
        derivedStateOf {
            snapshots?.get(camera.name)
                ?.takeIf { camera.enabled }
                ?.label(showStaleAge = showPictureAge)
                ?.resolve(res)
        }
    }
    val offlinePreview by remember(snapshots, camera.name) {
        derivedStateOf(structuralEqualityPolicy()) { snapshots?.get(camera.name)?.offlinePreview == true }
    }
    val detection = now.takeIf { camera.enabled && !offlinePreview && !outage }
    // Ask Frigate for frames the size the tile shows, not one size for every layout.
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            // Two columns crop every camera to the same shape so the grid lines up;
            // one column shows each camera whole.
            .aspectRatio(if (compact) 16f / 9f else camera.aspectRatio)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black)
            .clickable(onClick = onClick)
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = buildString {
                    append(camera.label)
                    if (!camera.enabled) append(res.getString(R.string.camera_tile_disabled_part))
                    pictureStatus?.let { append(res.getString(R.string.camera_tile_picture_part, it.lowercase())) }
                    if (detection != null) append(res.getString(R.string.camera_tile_now_part, detection))
                    if (toReview > 0) {
                        val alerts = res.getQuantityString(R.plurals.alerts_to_review, toReview, toReview)
                        append(res.getString(R.string.list_part, if (capped) res.getString(R.string.status_at_least, alerts) else alerts))
                    }
                    val spoken = summary.latest?.let { latest ->
                        res.getString(R.string.camera_tile_activity, latestTitle, spokenAge(latest.startTime, nowMillis).resolve(res))
                    } ?: activity
                    if (spoken != null) append(res.getString(R.string.list_part, spoken))
                }
                onClick {
                    onClick()
                    true
                }
            },
    ) {
        if (camera.enabled) {
            LiveFrame(
                api = api,
                camera = camera.name,
                intervalMs = LocalSnapshotIntervals.current.tile,
                active = visible,
                height = snapshotHeight(constraints.maxHeight),
                modifier = Modifier.fillMaxSize(),
                contentScale = if (compact) ContentScale.Crop else ContentScale.Fit,
                showSpinner = !outage,
                showStaleLabel = showPictureAge,
            )
        } else {
            Text(stringResource(R.string.camera_disabled), color = Palette.TextSecondary, modifier = Modifier.align(Alignment.Center))
        }
        val inset = if (compact) 6.dp else 8.dp
        if (detection != null) {
            // Short of the badge, when there is one, rather than running under it.
            LivePill(
                pillLabel(detection),
                live = true,
                Modifier.align(Alignment.TopStart).padding(inset).padding(end = if (toReview > 0) BADGE_ROOM else 0.dp),
            )
        }
        if (toReview > 0) {
            CountBadge(toReview, Palette.Alert, Modifier.align(Alignment.TopEnd).padding(inset), lowerBound = capped)
        }
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(BottomScrim)
                .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = if (compact) 8.dp else 10.dp)
                .padding(top = 16.dp),
        ) {
            Text(
                camera.label,
                style = if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (activity != null) {
                Text(
                    activity,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xCCFFFFFF),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** "Person, Car" while objects are tracked, "Motion" for motion alone, or null when still. */
internal fun activityLabel(activity: CameraActivity): UiText? = when {
    activity.objects.isNotEmpty() -> UiText.Plain(activity.objects.joinToString { it.replace('_', ' ').replaceFirstChar(Char::uppercase) })
    activity.motion -> uiText(R.string.activity_motion)
    else -> null
}

/** "3 cameras · 2 alerts to review", the Cameras header's subtitle; the alerts only while there are some. */
internal fun camerasSubtitle(cameras: Int, toReview: Int): UiText {
    val count = uiPlural(R.plurals.cameras_count, cameras)
    return if (toReview > 0) uiText(R.string.cameras_subtitle, count, uiPlural(R.plurals.alerts_to_review, toReview)) else count
}

/**
 * The live pill's label: the first thing seen and how many more, such as "PERSON +2",
 * so it stays one short line however many objects are tracked. The tile's description
 * still names them all.
 */
internal fun pillLabel(now: String): String {
    val things = now.split(", ")
    val first = things.first().uppercase()
    return if (things.size > 1) "$first +${things.size - 1}" else first
}

/**
 * The snapshot height to request for a tile [pixels] tall: the next of a few
 * fixed sizes, so resizing does not change the request for every pixel and
 * Frigate's cache stays useful.
 */
internal fun snapshotHeight(pixels: Int): Int = SNAPSHOT_HEIGHTS.firstOrNull { it >= pixels } ?: SNAPSHOT_HEIGHTS.last()

private val SNAPSHOT_HEIGHTS = listOf(180, 270, 360, 540, 720)

/** Room the alert count takes at a tile's corner, up to "99+". */
private val BADGE_ROOM = 40.dp

/** Under a minute, omit "Last updated just now" so failure notices stay plain. */
private const val RECENT_UPDATE_MS = 60_000L

/** Consecutive unreachable picture failures on all visible cameras before confirming an outage. */
private const val PICTURE_OUTAGE_FAILURES = 2

@Composable
internal fun cachedStatusText(updatedAt: Long, unreachable: Boolean, failed: Boolean): String {
    val recent = LocalNow.current - updatedAt < RECENT_UPDATE_MS
    return when {
        unreachable -> if (recent) {
            stringResource(R.string.status_cant_reach)
        } else {
            stringResource(R.string.status_cant_reach_cached, timeAgo(updatedAt / 1000.0, LocalNow.current).resolve())
        }
        !failed -> if (recent) {
            stringResource(R.string.status_updating)
        } else {
            stringResource(R.string.status_updating_cached, timeAgo(updatedAt / 1000.0, LocalNow.current).resolve())
        }
        else -> if (recent) {
            stringResource(R.string.status_update_failed)
        } else {
            stringResource(R.string.status_update_failed_cached, timeAgo(updatedAt / 1000.0, LocalNow.current).resolve())
        }
    }
}

@Composable
internal fun CachedStatusLine(
    status: RefreshStatus,
    updatedAt: Long,
    unreachable: Boolean = status.lastFailure?.isUnreachable == true,
    onRetry: () -> Unit,
) {
    RetryLine(
        cachedStatusText(
            updatedAt = updatedAt,
            unreachable = unreachable,
            failed = status.lastFailure != null,
        ),
        Modifier.padding(horizontal = 16.dp),
        onRetry = onRetry,
    )
}

@Composable
internal fun CachedUpdateLine(message: Int, updatedAt: Long, onRetry: () -> Unit) {
    RetryLine(
        stringResource(message, timeAgo(updatedAt / 1000.0, LocalNow.current).resolve()),
        Modifier.padding(horizontal = 16.dp),
        onRetry = onRetry,
    )
}

@Composable
internal fun ActivityNotice(vm: AppViewModel, serverUnreachable: Boolean = false, onRetry: () -> Unit = vm::refreshReviews) {
    val cachedAt = vm.reviewStore.cachedAt
    if (cachedAt != null) {
        CachedStatusLine(vm.reviewStore.fetches.status, cachedAt, unreachable = serverUnreachable, onRetry = onRetry)
    } else {
        vm.reviewStore.activityNotice(serverUnreachable)?.let { ActivityNotice(it, onRetry) }
    }
}

@Composable
internal fun ActivityNotice(message: UiText, onRetry: () -> Unit) {
    if (message == uiText(R.string.status_activity_loading)) {
        Text(message.resolve(), Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
    } else {
        RetryLine(message.resolve(), Modifier.padding(horizontal = 16.dp), onRetry = onRetry)
    }
}
