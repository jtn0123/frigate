package com.jtn.frigateviewer.ui

import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MseDataSource
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.liveUrl
import kotlinx.coroutines.delay

/**
 * Real-time video from go2rtc over Frigate's MSE WebSocket.
 *
 * The latest snapshot shows immediately and stays underneath until the first
 * video frame renders, so the view is never an empty black box. If the
 * stream cannot start after a couple of retries the snapshot keeps refreshing
 * instead, and [onState] reports the reason. When
 * [route] changes, as when the tunnel or another VPN comes up or goes down,
 * the stream starts again on the new way to the server, with every retry.
 *
 * The screen stays on while the video plays. Sound takes audio focus only
 * while it is not [muted], so a grid of muted tiles leaves music playing; if
 * another app takes the sound, or headphones come out, the picture plays on
 * silently instead of freezing. A stream the server refuses as unauthorized
 * ends the session, as [LocalSessionLost] says.
 *
 * While [covered] by another screen it shows nothing: the picture is let go, so
 * nothing is drawn unseen, and no snapshot or reconnect is fetched, while the
 * stream stays open, so uncovering shows it again without connecting anew.
 */
@OptIn(UnstableApi::class)
@Composable
fun LiveVideo(
    session: Session,
    camera: String,
    stream: String,
    muted: Boolean,
    modifier: Modifier = Modifier,
    route: Int = 0,
    covered: Boolean = false,
    minimumSnapshotMs: Long = LocalSnapshotIntervals.current.detail,
    onState: (LiveState) -> Unit = {},
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateAsState()
    val started = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val retry = remember(stream) { LiveRetry() }
    val state = retry.state
    // Another app took the sound, or headphones came out: silent until the mute is next changed.
    var silenced by remember(stream) { mutableStateOf(false) }
    LaunchedEffect(muted) { silenced = false }

    LaunchedEffect(state) { onState(state) }

    // Close the stream while the app is in the background or locked so it stops
    // using data and battery, and reconnect on return so the picture is live again
    // rather than resuming from where it stopped.
    DisposableEffect(lifecycle, retry) {
        var stopped = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> stopped = true
                Lifecycle.Event.ON_START -> if (stopped) {
                    stopped = false
                    retry.resumed()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    Box(modifier, contentAlignment = Alignment.Center) {
        // The same player keeps its last rendered frame during a refill.
        if (!state.showsVideo) {
            FittedLiveFrame(
                api = session.api,
                camera = camera,
                intervalMs = maxOf(minimumSnapshotMs, if (state.fallback) FAILED_SNAPSHOT_MS else CONNECTING_SNAPSHOT_MS),
                modifier = Modifier.fillMaxSize(),
                active = !covered,
                showSpinner = state != LiveState.CONNECTING,
            )
        }
        if (started) {
            LiveVideoPlayer(
                session = session,
                stream = stream,
                muted = muted,
                silenced = silenced,
                onSilenced = { silenced = true },
                route = route,
                covered = covered,
                retry = retry,
                lifecycle = lifecycle,
            )
        }
        if (state == LiveState.CONNECTING) {
            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp, color = Color.White)
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun LiveVideoPlayer(
    session: Session,
    stream: String,
    muted: Boolean,
    silenced: Boolean,
    onSilenced: () -> Unit,
    route: Int,
    covered: Boolean,
    retry: LiveRetry,
    lifecycle: Lifecycle,
) {
    val context = LocalContext.current
    val state = retry.state
    val newPlayer = LocalPlayerFactory.current
    val sessionLost by rememberUpdatedState(LocalSessionLost.current)
    val latestOnSilenced by rememberUpdatedState(onSilenced)

    // The open stream, or the one that gave up, was on the old way to the server.
    // A route change while covered waits until uncovered; leaving and returning builds a fresh player anyway.
    var streamRoute by remember(stream, retry.playerGeneration) { mutableIntStateOf(route) }
    LaunchedEffect(route, covered) {
        if (route != streamRoute && !covered) {
            streamRoute = route
            retry.resumed()
        }
    }

    val player = remember(stream, retry.playerGeneration) {
        val extractors = ExtractorsFactory { arrayOf(FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED, 0)) }
        val source = ProgressiveMediaSource.Factory(MseDataSource.Factory(session.client), extractors)
            .createMediaSource(MediaItem.fromUri(session.api.liveUrl(stream)))
        // Small buffers: a live view should show now, not five seconds ago.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1_000, 4_000, 250, 500)
            .build()
        // Audio focus follows the mute, below.
        val builder = ExoPlayer.Builder(context).setLoadControl(loadControl).setAudioAttributes(VideoAudio, false)
        newPlayer(builder).apply {
            setMediaSource(source)
            playWhenReady = true
            prepare()
        }
    }

    // Stop immediately on ON_STOP before composition tears the player down.
    DisposableEffect(lifecycle, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                player.stop()
                player.setAudioAttributes(VideoAudio, false)
                player.setHandleAudioBecomingNoisy(false)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // Give the network a moment before reconnecting rather than failing again at once.
    // Not in the background, where the new player would play unseen: returning starts one.
    // Nor while covered, where it would be unseen too: uncovering starts it.
    LaunchedEffect(retry.pendingRetry, covered) {
        if (retry.pendingRetry && !covered) {
            delay(LiveRetry.RETRY_DELAY_MS)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) retry.retry()
        }
    }

    LaunchedEffect(player, retry.pendingRetry, state.fallback) {
        if (retry.pendingRetry || state.fallback) player.stop()
    }

    LaunchedEffect(player, lifecycle, muted, silenced) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val audible = !muted && !silenced
            player.volume = if (audible) 1f else 0f
            player.setAudioAttributes(VideoAudio, audible)
            player.setHandleAudioBecomingNoisy(audible)
            // Given up the sound, so playing on cannot take it back.
            if (silenced) player.play()
        }
    }

    var stalled by remember(player) { mutableStateOf(false) }
    LaunchedEffect(player, stalled, covered) {
        if (stalled && !covered) {
            delay(LiveRetry.REFILL_GRACE_MS)
            retry.buffering()
            delay(LiveRetry.STALL_TIMEOUT_MS - LiveRetry.REFILL_GRACE_MS)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) retry.failed(LiveState.STALLED)
        }
    }

    // A reconnect that delivers just one frame must not buy an unlimited retry budget.
    LaunchedEffect(player, state, stalled, covered) {
        if (state == LiveState.PLAYING && !stalled && !covered) {
            delay(LiveRetry.STEADY_PLAYBACK_MS)
            retry.playedSteadily()
        }
    }

    DisposableEffect(player) {
        var rendered = false
        fun updatePlayback() {
            val waitingForData = player.playbackState == Player.STATE_BUFFERING ||
                (player.playbackState == Player.STATE_READY && !player.isPlaying)
            // A reconnect may never produce its first frame after a stalled stream.
            stalled = (rendered || retry.attempt > 0) && waitingForData
            when {
                player.playbackState == Player.STATE_ENDED -> retry.failed(LiveState.ENDED)
                rendered && player.isPlaying -> retry.played()
                !stalled -> retry.waiting()
            }
        }
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                rendered = true
                updatePlayback()
            }

            override fun onPlaybackStateChanged(playbackState: Int) = updatePlayback()

            override fun onIsPlayingChanged(isPlaying: Boolean) = updatePlayback()

            override fun onPlayerError(error: PlaybackException) {
                if (refusesSession(error)) sessionLost()
                retry.failed(liveFailure(error))
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && reason in SOUND_TAKEN) latestOnSilenced()
            }
        }
        player.addListener(listener)
        updatePlayback()
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    // Data arrives in real time, so any backlog is latency. Play slightly
    // fast until the buffer drains rather than drifting further behind.
    LaunchedEffect(player, lifecycle, state.showsVideo) {
        if (!state.showsVideo) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(1_000)
                val behind = player.bufferedPosition - player.currentPosition
                val speed = when {
                    behind > 3_000 -> 1.5f
                    behind > 1_200 -> 1.15f
                    else -> 1f
                }
                if (player.playbackParameters.speed != speed) player.playbackParameters = PlaybackParameters(speed)
            }
        }
    }

    // One surface for the player's whole life, hidden until the first frame
    // renders so the snapshot shows through instead of a black rectangle.
    val playing = state == LiveState.PLAYING
    val moving = rememberIsPlaying(player)
    key(player) {
        var surface by remember { mutableStateOf<TextureView?>(null) }
        AndroidView(
            factory = { ctx -> TextureView(ctx).also { surface = it } },
            update = { view ->
                view.alpha = if (state.showsVideo) 1f else 0f
                // Not while it reconnects, stalls, has given up or is covered.
                view.keepScreenOn = playing && moving && !covered
            },
            modifier = Modifier.fillMaxSize(),
        )
        DisposableEffect(surface, covered) {
            val shown = surface?.takeUnless { covered }
            shown?.let(player::setVideoTextureView)
            onDispose { shown?.let(player::clearVideoTextureView) }
        }
    }
}

/**
 * [LiveFrame] asking for a picture only as tall as it shows, in one of a few
 * fixed sizes, rather than a fixed 720p whatever the view.
 */
@Composable
internal fun FittedLiveFrame(
    api: FrigateApi,
    camera: String,
    intervalMs: Long,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    showSpinner: Boolean = true,
) {
    BoxWithConstraints(modifier) {
        LiveFrame(api, camera, intervalMs, snapshotHeight(constraints.maxHeight), Modifier.fillMaxSize(), active, showSpinner = showSpinner)
    }
}

/** How often the picture under live video refreshes while it connects. */
internal const val CONNECTING_SNAPSHOT_MS = 3_000L

/** How often it refreshes once live video has given up: the picture is all there is, but it need not be live. */
internal const val FAILED_SNAPSHOT_MS = 4_000L

/** Why a player stops itself when its sound is no longer wanted. */
private val SOUND_TAKEN = setOf(
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY,
)
