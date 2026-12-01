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
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.AsyncImage
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.RecordingSpan
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.recordingFrameUrl
import com.jtn.frigateviewer.data.recordingSpans
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.data.thumbnailUrl
import com.jtn.frigateviewer.data.vodUrl

@Composable
internal fun MomentButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(Icons.Outlined.GridView, contentDescription = stringResource(R.string.moment_cameras)) }
}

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
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        RemoteContent(vm.cameras, onRetry = vm::refreshCameras) { cameras ->
            when {
                camera == null -> MomentGrid(cameras, moment.at, session.api, loader) { vm.nav.push(moment.copy(camera = it)) }
                cameras.any { it.name == camera } -> MomentVideo(session, camera, moment.at, loader)
                else -> Text(stringResource(R.string.cam_unavailable), Modifier.padding(16.dp))
            }
        }
    }
}

@Composable
internal fun MomentGrid(cameras: List<Camera>, at: Long, api: FrigateApi, loader: ImageLoader, open: (String) -> Unit) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(154.dp),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(cameras, key = { it.name }) { camera ->
            Box(
                Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp))
                    .background(Palette.Surface).clickable { open(camera.name) },
            ) {
                HistoricalPicture(listOf(api.recordingFrameUrl(camera.name, at.toDouble(), TILE_HEIGHT)), loader)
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
private fun MomentVideo(session: Session, camera: String, at: Long, loader: ImageLoader) {
    val end = at + MOMENT_SECONDS
    var attempt by remember { mutableIntStateOf(0) }
    var offset by remember(session, camera, at) { mutableStateOf<Remote<Long?>>(Remote.Loading) }
    val sessionLost = LocalSessionLost.current
    LaunchedEffect(session, camera, at, attempt) {
        offset = Remote.Loading
        offset = remote { momentOffset(at, end, session.api.recordingSpans(camera, at, end)) }
        if ((offset as? Remote.Failed)?.failure?.endsSession == true) sessionLost()
    }
    val urls = remember(session, camera, at) {
        listOf(session.api.recordingFrameUrl(camera, at.toDouble()), session.api.recordingFrameUrl(camera, at.toDouble(), TILE_HEIGHT))
    }
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        when (val state = offset) {
            Remote.Loading -> CircularProgressIndicator()
            is Remote.Failed -> {
                HistoricalPicture(urls, loader)
                RetryLine(state.text.resolve(), Modifier.align(Alignment.BottomCenter).background(Palette.Chrome)) { attempt++ }
            }
            is Remote.Ready -> {
                val still = @Composable {
                    LabeledStill(stringResource(R.string.moment_no_footage)) { HistoricalPicture(urls, loader) }
                }
                val position = state.value
                if (position == null) {
                    still()
                } else {
                    val playback = rememberVodPlayback(session, session.api.vodUrl(camera, at, end), initialPositionMs = position)
                    if (playback.error != null && !missingPlaylist(playback.player.playerError)) {
                        HistoricalPicture(urls, loader)
                        RetryLine(
                            checkNotNull(playback.error).resolve(),
                            Modifier.align(Alignment.BottomCenter).background(Palette.Chrome),
                        ) {
                            playback.retry()
                        }
                    } else {
                        VodVideo(playback, Modifier.fillMaxSize(), missingVideo = still)
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoricalPicture(urls: List<String>, loader: ImageLoader) {
    var index by remember(urls, loader) { mutableIntStateOf(0) }
    val url = urls.getOrNull(index)
    if (url != null) {
        var loaded by remember(url) { mutableStateOf(false) }
        AsyncImage(
            model = url,
            imageLoader = loader,
            contentDescription = if (loaded) stringResource(R.string.moment_picture) else null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
            onSuccess = { loaded = true },
            onError = { index++ },
        )
    } else {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.moment_no_frame), color = Color.White)
        }
    }
}

private const val TILE_HEIGHT = 240
private const val MOMENT_SECONDS = 60L
