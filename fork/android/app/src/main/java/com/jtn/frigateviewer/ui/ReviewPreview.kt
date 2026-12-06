package com.jtn.frigateviewer.ui

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Session

@OptIn(UnstableApi::class)
@Composable
internal fun ReviewPreview(session: Session, id: String, modifier: Modifier = Modifier) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (!lifecycle.isAtLeast(Lifecycle.State.STARTED)) return
    val context = LocalContext.current
    val factory = LocalPlayerFactory.current
    val sessionLost by rememberUpdatedState(LocalSessionLost.current)
    val calls = remember(session, id) { PreviewCalls(session.client) }
    val player = remember(calls) {
        factory(ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(calls))))
    }
    var ready by remember(player) { mutableStateOf(false) }
    var failed by remember(player) { mutableStateOf(false) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) ready = true
            }

            override fun onPlayerError(error: PlaybackException) {
                if (refusesSession(error)) sessionLost()
                failed = true
            }
        }
        player.addListener(listener)
        val url = session.api.base.newBuilder().addPathSegments("api/review").addPathSegment(id)
            .addPathSegment("preview").addQueryParameter("format", "mp4").build()
        // The server already compresses time in the preview.
        player.volume = 0f
        player.setMediaItem(
            MediaItem.Builder().setUri(url.toString())
                .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setEndPositionMs(10_000L).build()).build(),
        )
        player.prepare()
        player.play()
        onDispose {
            player.removeListener(listener)
            calls.close()
            player.release()
        }
    }
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        if (failed) {
            Text(stringResource(R.string.review_preview_failed), color = Color.White)
        } else {
            AndroidView(
                factory = { PlayerView(it).apply { useController = false } },
                update = { it.player = player },
                onRelease = { it.player = null },
                modifier = Modifier.fillMaxSize(),
            )
            if (!ready) PreviewLoading()
        }
    }
}

@Composable
internal fun PreviewLoading() {
    CircularProgressIndicator(Modifier.size(28.dp), color = Color.White, strokeWidth = 2.dp)
}
