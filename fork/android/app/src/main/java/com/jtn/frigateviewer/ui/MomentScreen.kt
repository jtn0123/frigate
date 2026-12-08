package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.RecordingSpan
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.recordingFrameUrl
import com.jtn.frigateviewer.data.recordingSpans
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.data.thumbnailUrl
import com.jtn.frigateviewer.data.vodUrl
import kotlinx.coroutines.sync.Semaphore

@Composable
internal fun MomentButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(Icons.Outlined.GridView, contentDescription = stringResource(R.string.moment_cameras)) }
}

/** Fresh footage may still be arriving on the server. */
internal fun ReviewItem.canShowExpiredStill(nowMs: Long): Boolean = !isOngoing && nowMs / 1000.0 - startTime >= 120

@Composable
internal fun EventStill(api: FrigateApi, item: ReviewItem, loader: ImageLoader) {
    val sources = remember(api, item) {
        listOfNotNull(
            item.data.detections.firstOrNull()?.let { api.url("api/events/$it/snapshot.jpg").toString() },
            api.thumbnailUrl(item).takeIf { item.thumbPath.isNotBlank() },
        )
    }
    LabeledStill(stringResource(R.string.moment_no_video)) { HistoricalPicture(sources, loader) }
}

@Composable
internal fun LabeledStill(note: String, picture: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        picture()
        OverlayTag(note, Modifier.align(Alignment.BottomCenter).padding(8.dp))
    }
}

/** Requests follow visible tiles: Coil cancels when a tile scrolls away or the grid leaves composition. */
@Composable
internal fun MomentScreen(vm: AppViewModel, session: Session, moment: Overlay.Moment, loader: ImageLoader) {
    val camera = moment.camera
    Column(Modifier.fillMaxSize().background(Palette.Chrome).navigationBarsPadding()) {
        DetailHeader(camera?.let(vm::cameraLabel) ?: stringResource(R.string.moment_cameras), vm.nav::back)
        Text(
            stringResource(R.string.moment_time, dayLabel(moment.at.toDouble()).resolve(), formatClock(moment.at.toDouble())),
            style = MaterialTheme.typography.bodyMedium.merge(Tabular),
            color = Palette.TextSecondary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        TabSheet {
            RemoteContent(vm.cameras, onRetry = vm::refreshCameras) { configured ->
                val allowed = vm.controls.allowedCameras
                val cameras = remember(configured, allowed) { configured.filter { allowed == null || it.name in allowed } }
                when {
                    camera == null -> MomentGrid(cameras, moment.at, session.api, loader) { vm.nav.push(moment.copy(camera = it)) }
                    cameras.any { it.name == camera } -> {
                        OutlinedButton(
                            onClick = { vm.nav.push(Overlay.Timeline(camera, moment.at)) },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Palette.TextPrimary),
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                        ) {
                            Icon(Icons.Outlined.Timeline, contentDescription = null, modifier = Modifier.padding(end = 6.dp))
                            Text(stringResource(R.string.camera_open_timeline))
                        }
                        MomentVideo(session, camera, moment.at, loader, vm.media, vm.cameraLabel(camera), vm = vm)
                    }
                    else -> EmptyState(Icons.Outlined.VideocamOff, stringResource(R.string.cam_unavailable))
                }
            }
        }
    }
}

@Composable
internal fun MomentGrid(cameras: List<Camera>, at: Long, api: FrigateApi, loader: ImageLoader, open: (String) -> Unit) {
    val permits = remember { Semaphore(3) }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(154.dp),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(cameras, key = { it.name }) { camera ->
            Box(
                Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp))
                    .background(
                        Palette.Surface,
                    ).clickable(role = Role.Button, onClickLabel = stringResource(R.string.cam_open, camera.label)) {
                        open(camera.name)
                    },
            ) {
                HistoricalPicture(listOf(api.recordingFrameUrl(camera.name, at.toDouble(), TILE_HEIGHT)), loader, permits)
                OverlayTag(camera.label, Modifier.align(Alignment.BottomStart).padding(4.dp))
            }
        }
    }
}

/** A gap must stay a still; a playlist could otherwise silently start at a later recording. */
internal fun momentOffset(at: Long, end: Long, spans: List<RecordingSpan>): Long? {
    val clock = TimelineClock(at, end, spans)
    return clock.positionAt(at.toDouble()).takeIf { !clock.isLinear && clock.snap(at.toDouble()) == at.toDouble() }
}

@Composable
internal fun MomentVideo(
    session: Session,
    camera: String,
    at: Long,
    loader: ImageLoader,
    media: MediaFiles? = null,
    cameraLabel: String = camera,
    vm: AppViewModel? = null,
) {
    val end = at + MOMENT_SECONDS
    var attempt by remember(session, camera, at) { mutableIntStateOf(0) }
    var offset by remember(session, camera, at) { mutableStateOf<Remote<Long?>>(Remote.Loading) }
    var retryLateUnreachable by remember(session, camera, at) { mutableStateOf(false) }
    val sessionLost = LocalSessionLost.current
    LaunchedEffect(session, camera, at, attempt) {
        offset = Remote.Loading
        val loaded = remote { momentOffset(at, end, session.api.recordingSpans(camera, at, end)) }
        when {
            (loaded as? Remote.Failed)?.failure?.endsSession == true -> {
                retryLateUnreachable = false
                offset = loaded
                sessionLost()
            }
            loaded is Remote.Failed && loaded.failure.isUnreachable && retryLateUnreachable -> {
                retryLateUnreachable = false
                attempt++
            }
            else -> {
                retryLateUnreachable = false
                offset = loaded
            }
        }
    }
    val urls = remember(session, camera, at) {
        listOf(session.api.recordingFrameUrl(camera, at.toDouble()), session.api.recordingFrameUrl(camera, at.toDouble(), TILE_HEIGHT))
    }
    val lookupOutage = rememberSharedOutageControl(vm, session) { attempt++ }
    val sharedOutage = lookupOutage.active
    var loadingDuringOutage by remember(session, camera, at) { mutableStateOf(false) }
    LaunchedEffect(sharedOutage, offset, lookupOutage.dismissed) {
        if (sharedOutage && offset == Remote.Loading) {
            loadingDuringOutage = true
        } else if (!sharedOutage && !lookupOutage.dismissed && loadingDuringOutage) {
            loadingDuringOutage = false
            if (offset == Remote.Loading || (offset as? Remote.Failed)?.failure?.isUnreachable == true) {
                retryLateUnreachable = true
                attempt++
            }
        }
    }
    val readyPosition = (offset as? Remote.Ready)?.value
    if (vm != null && readyPosition == null) {
        ObserveSharedOutage(vm) {
            val sharedCleared = vm.remoteAccess?.unreachable != true && !vm.hasUnreachableGridLoad
            if (sharedCleared) {
                when {
                    (offset as? Remote.Failed)?.failure?.isUnreachable == true -> attempt++
                    offset == Remote.Loading && loadingDuringOutage -> {
                        loadingDuringOutage = false
                        retryLateUnreachable = true
                        attempt++
                    }
                    offset == Remote.Loading -> retryLateUnreachable = true
                }
            }
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        when (val state = offset) {
            Remote.Loading -> if (sharedOutage) {
                HistoricalPicture(urls, loader)
                VodError(
                    uiText(R.string.status_cant_reach),
                    onRetry = lookupOutage.retry,
                    modifier = Modifier.fillMaxSize(),
                    icon = Icons.Outlined.CloudOff,
                )
            } else {
                CircularProgressIndicator()
            }
            is Remote.Failed -> {
                HistoricalPicture(urls, loader)
                if (state.failure.isUnreachable) {
                    VodError(
                        uiText(R.string.status_cant_reach),
                        onRetry = lookupOutage.retry,
                        modifier = Modifier.fillMaxSize(),
                        icon = Icons.Outlined.CloudOff,
                    )
                } else {
                    RetryLine(
                        state.text.resolve(),
                        Modifier.align(Alignment.BottomCenter).background(Palette.Chrome).padding(horizontal = 16.dp),
                    ) { attempt++ }
                }
            }
            is Remote.Ready -> {
                val still = @Composable {
                    LabeledStill(stringResource(R.string.moment_no_footage)) { HistoricalPicture(urls, loader) }
                }
                val position = state.value
                if (position == null) {
                    still()
                } else {
                    val outage = rememberOutageAwareVodPlayback(
                        vm = vm,
                        session = session,
                        url = session.api.vodUrl(camera, at, end),
                        initialPositionMs = position,
                    )
                    val playback = outage.playback
                    val cause = playback.playerError ?: playback.player.playerError
                    val unreachable = playback.outagePaused ||
                        playback.errorDuringOutage || (
                            playback.error != null &&
                                isUnreachablePlaybackError(cause, serverUnreachable = playback.isServerUnreachable)
                            )
                    if (playback.error != null && !unreachable && !missingPlaylist(cause)) {
                        HistoricalPicture(urls, loader)
                        RetryLine(
                            checkNotNull(playback.error).resolve(),
                            Modifier.align(Alignment.BottomCenter).background(Palette.Chrome).padding(horizontal = 16.dp),
                        ) {
                            playback.performRetry()
                        }
                    } else {
                        VodVideo(playback, Modifier.fillMaxSize(), missingVideo = still, media = media, frameCamera = cameraLabel)
                        if (outage.showInlineUnreachable) {
                            RetryLine(
                                stringResource(R.string.status_cant_reach),
                                Modifier.align(Alignment.BottomCenter).background(Palette.Chrome).padding(horizontal = 16.dp),
                                onRetry = outage.retryUnreachable,
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val TILE_HEIGHT = 240
private const val MOMENT_SECONDS = 60L
