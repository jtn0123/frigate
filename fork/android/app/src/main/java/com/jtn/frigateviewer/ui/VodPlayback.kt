package com.jtn.frigateviewer.ui

import android.view.LayoutInflater
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.RequestCancelled
import com.jtn.frigateviewer.data.ResourceRefused
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.SessionReconnecting
import com.jtn.frigateviewer.data.UNREACHABLE_HTTP_CODES
import com.jtn.frigateviewer.data.causeChain
import com.jtn.frigateviewer.data.isCertificateProblem
import com.jtn.frigateviewer.data.isTransportFailure
import java.net.HttpURLConnection.HTTP_BAD_GATEWAY
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A recording's player, and why it could not play when it could not. */
internal class VodPlayback(
    val player: ExoPlayer,
    val keepFrame: Boolean = false,
    val api: FrigateApi? = null,
    val viewPlayer: Player = player,
    val hidePlaylistTime: Boolean = false,
    private val serverUnreachable: State<Boolean> = mutableStateOf(false),
    private val onRetryAction: (() -> Unit)? = null,
    private val appendSource: ((String, Long) -> Unit)? = null,
) {
    val zoom = ZoomState()
    var error by mutableStateOf<UiText?>(null)
    var playerError by mutableStateOf<PlaybackException?>(null)
    var noRecording by mutableStateOf(false)
    var playbackState by mutableIntStateOf(player.playbackState)
    var outagePaused by mutableStateOf(false)

    /**
     * Latched when an unreachable error (including HTTP 502 during an outage) is seen so recovery
     * still retries after [isServerUnreachable] clears.
     */
    var errorDuringOutage by mutableStateOf(false)
    val isServerUnreachable: Boolean get() = serverUnreachable.value
    internal var lastPlayedPositionMs: Long? = null
        private set
    internal var resumePositionMs: Long? = null
        private set
    internal var endedNotified = false
    internal var resumingEndedFromBackground = false

    internal fun rearmEnded() {
        endedNotified = false
        resumingEndedFromBackground = false
    }

    internal fun recordPosition(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        lastPlayedPositionMs = clamped
        resumePositionMs = if (outagePaused || error != null) clamped else null
    }

    internal fun resetPositions() {
        lastPlayedPositionMs = null
        resumePositionMs = null
    }

    internal fun captureRecoveryPosition() {
        if (resumePositionMs == null) {
            resumePositionMs = lastPlayedPositionMs ?: player.currentPosition.coerceAtLeast(0L)
        }
    }

    internal fun pauseForOutage() {
        captureRecoveryPosition()
        outagePaused = true
        player.stop()
    }

    internal fun resumeFromOutage() {
        outagePaused = false
        resumePositionMs?.let(player::seekTo)
        player.prepare()
    }

    /** Automatic recovery from an outage error without forcing play if the user had paused. */
    internal fun recoverFromError() {
        error = null
        playerError = null
        outagePaused = false
        errorDuringOutage = false
        resumePositionMs?.let(player::seekTo)
        player.prepare()
    }

    /** Tries again from where it stopped. */
    fun retry() {
        error = null
        playerError = null
        outagePaused = false
        errorDuringOutage = false
        resumePositionMs?.let(player::seekTo)
        player.prepare()
        player.play()
    }

    /** Appends [url] to the player's current playlist so playback crosses window ends without stopping. */
    internal fun appendUrl(url: String, clipStartMs: Long = 0L) {
        appendSource?.invoke(url, clipStartMs)
    }

    internal fun isApproachingEnd(prefetchLeadMs: Long, position: Long): Boolean {
        if (prefetchLeadMs <= 0L || !player.playWhenReady || player.hasNextMediaItem()) return false
        if (error != null || outagePaused) return false
        val duration = player.duration
        val speed = player.playbackParameters.speed.coerceAtLeast(1f)
        return duration > 0L && duration - position <= (prefetchLeadMs * speed).toLong()
    }

    /** Runs any caller retry hook (such as reloading timeline coverage) before retrying playback. */
    internal fun performRetry() {
        onRetryAction?.invoke()
        retry()
    }
}

/** Outage-aware player error wording: uses the app's unified unreachable notice during outages. */
@OptIn(UnstableApi::class)
internal fun timelinePlaybackError(e: PlaybackException, serverUnreachable: Boolean = false): UiText =
    if (isUnreachablePlaybackError(e, serverUnreachable)) uiText(R.string.status_cant_reach) else playbackError(e)

/**
 * Whether [error] means the player could not reach Frigate, rather than an error
 * about the recording itself. HTTP 502 on VOD usually means nginx-vod could not
 * assemble a clip, so 502 counts as unreachable only when [serverUnreachable] is
 * true (for example, an outage behind nginx returning 502 across API routes too).
 */
@OptIn(UnstableApi::class)
internal fun isUnreachablePlaybackError(error: PlaybackException?, serverUnreachable: Boolean = false): Boolean {
    if (error == null || error.isCertificateProblem()) return false
    val chain = error.causeChain().toList()
    val response = chain.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
    return when {
        response != null ->
            response.responseCode in UNREACHABLE_HTTP_CODES &&
                (serverUnreachable || response.responseCode != HTTP_BAD_GATEWAY)
        chain.any { it is ResourceRefused || it is SessionReconnecting || it is RequestCancelled } -> false
        error.errorCode in UNREACHABLE_PLAYBACK_ERROR_CODES -> true
        else -> error.isTransportFailure()
    }
}

/** Why a recording could not play, in plain words rather than ExoPlayer's error code. */
@OptIn(UnstableApi::class)
internal fun playbackError(e: PlaybackException): UiText {
    val status = (e.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
    return when {
        status == HTTP_NOT_FOUND -> uiText(R.string.cam_vod_not_found)
        // The login expired; the session ends with it, as [LocalSessionLost] says.
        status == HTTP_UNAUTHORIZED -> uiText(R.string.failure_session_expired)
        // A permission, not the login: this account may not see the camera.
        status == HTTP_FORBIDDEN -> uiText(R.string.cam_vod_refused)
        // nginx-vod's answer when it cannot put the clip together from the saved segments.
        status == HTTP_BAD_GATEWAY -> uiText(R.string.cam_vod_unassembled)
        status != null || e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
            uiText(R.string.cam_vod_server_error)
        e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            e.errorCode == PlaybackException.ERROR_CODE_TIMEOUT -> uiText(R.string.cam_vod_offline)
        else -> uiText(R.string.cam_vod_failed)
    }
}

/**
 * Where a recording had got to, kept through the activity being made again (a
 * dark mode or font size change), another screen pushed over this one, and the
 * app's process being stopped in the background.
 */
internal class VodResume(var positionMs: Long = 0, var playOnResume: Boolean = true) {
    /** The player while it is open, read at the moment the position is saved. */
    var player: Player? = null

    var stoppedForBackground = false

    /** True while [resumeFromBackground] is re-seeking and preparing on foreground return. */
    var resumingFromBackground = false
        private set

    /**
     * A new recording was set while stopped for the background. It is prepared
     * on return even if the last one failed, since that failure was not its own.
     */
    var sourceChanged = false

    fun rememberIntent() {
        if (stoppedForBackground) return
        player?.let {
            positionMs = it.currentPosition
            playOnResume = it.playWhenReady
        }
    }

    fun stopForBackground(target: Player, preferredPositionMs: Long? = null) {
        if (stoppedForBackground) return
        if (target.currentMediaItem != null) positionMs = preferredPositionMs ?: target.currentPosition
        playOnResume = target.playWhenReady
        stoppedForBackground = true
        target.playWhenReady = false
        if (target.playerError == null) target.stop()
    }

    fun resumeFromBackground(target: Player) {
        if (!stoppedForBackground) return
        stoppedForBackground = false
        val changed = sourceChanged
        sourceChanged = false
        resumingFromBackground = true
        try {
            if (target.playerError != null && !changed) {
                // A failed recording keeps its error and its message until Retry. Only whether it
                // was playing comes back, for a recording chosen on a later return.
                target.playWhenReady = playOnResume
                return
            }
            target.seekTo(positionMs)
            target.prepare()
            if (playOnResume) target.play()
        } finally {
            resumingFromBackground = false
        }
    }

    companion object {
        // Nonnegative offsets from earlier versions still mean playing.
        val Saver = Saver<VodResume, Long>(save = {
            it.rememberIntent()
            if (it.playOnResume) it.positionMs else it.positionMs.inv()
        }, restore = { if (it >= 0) VodResume(it) else VodResume(it.inv(), false) })
    }
}

/**
 * The player for [url], made once for as long as the caller stays composed, so
 * the layouts that show it can change (rotating, going fullscreen) without the
 * recording starting again from the beginning. A player made again for the
 * same [url] carries on from where the last one was. A recording the server
 * refuses as unauthorized ends the session, as [LocalSessionLost] says.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun rememberVodPlayback(
    session: Session,
    url: String,
    timelineCamera: String? = null,
    initialPositionMs: Long = 0,
    clipStartMs: Long = 0L,
    exportMp4: Boolean = false,
    keepFrame: Boolean = true,
    continueAtEnd: () -> Boolean = { false },
    serverUnreachable: Boolean = false,
    prefetchLeadMs: Long = 0L,
    onApproachingEnd: (() -> Unit)? = null,
    onEnded: (() -> Unit)? = null,
    onMediaItemChanged: ((String) -> Unit)? = null,
    onDeferredRewind: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    onPosition: ((Long) -> Unit)? = null,
): VodPlayback {
    val context = LocalContext.current
    val newPlayer = LocalPlayerFactory.current
    val sessionLost by rememberUpdatedState(LocalSessionLost.current)
    val playerKey = timelineCamera ?: url
    val resume = rememberSaveable(session.client, playerKey, saver = VodResume.Saver) { VodResume(initialPositionMs) }
    val continueWindow by rememberUpdatedState(continueAtEnd)
    val deferredRewind by rememberUpdatedState(onDeferredRewind)
    val latestUnreachable = rememberUpdatedState(serverUnreachable)
    val latestRetry by rememberUpdatedState(onRetry)
    val latestApproachingEnd by rememberUpdatedState(onApproachingEnd)
    val latestMediaItemChanged by rememberUpdatedState(onMediaItemChanged)
    val mediaSourceFactory = remember(session.client, exportMp4) {
        val data = OkHttpDataSource.Factory(session.client)
        if (exportMp4) ProgressiveMediaSource.Factory(data) else HlsMediaSource.Factory(data)
    }
    val createSource: (String, Long) -> MediaSource = remember(mediaSourceFactory) {
        { targetUrl, startMs ->
            val builder = MediaItem.Builder().setUri(targetUrl)
            if (startMs > 0L) {
                builder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs).build(),
                )
            }
            val item = builder.build()
            val source = mediaSourceFactory.createMediaSource(item)
            if (startMs > 0L) {
                ClippingMediaSource.Builder(source).setClippingConfiguration(item.clippingConfiguration).build()
            } else {
                source
            }
        }
    }
    val playback = remember(session.client, playerKey) {
        val builder = ExoPlayer.Builder(context)
            .setAudioAttributes(VideoAudio, true)
            .setHandleAudioBecomingNoisy(true)
        val player = newPlayer(builder).apply { playWhenReady = resume.playOnResume }
        // Media3's Play button rewinds an ended item before calling play(). At a window boundary,
        // keep the end position so the pending play request continues into the next recording.
        // Hide track-skip commands for Timeline's internal slices so prefetched windows never
        // expose playlist-skip controls.
        var rearmEnded: (() -> Unit)? = null
        val viewPlayer = if (timelineCamera == null) {
            player
        } else {
            object : ForwardingPlayer(player) {
                override fun seekToDefaultPosition() {
                    if (playbackState == Player.STATE_ENDED && continueWindow()) {
                        rearmEnded?.invoke()
                        deferredRewind?.invoke()
                    } else {
                        super.seekToDefaultPosition()
                    }
                }

                override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands()
                    .buildUpon()
                    .removeAll(
                        Player.COMMAND_SEEK_TO_NEXT,
                        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_PREVIOUS,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    )
                    .build()

                override fun isCommandAvailable(command: Int): Boolean =
                    command !in TIMELINE_HIDDEN_COMMANDS && super.isCommandAvailable(command)
            }
        }
        VodPlayback(
            player,
            keepFrame = keepFrame || timelineCamera != null,
            api = session.api,
            viewPlayer = viewPlayer,
            hidePlaylistTime = timelineCamera != null,
            serverUnreachable = latestUnreachable,
            onRetryAction = { latestRetry?.invoke() },
            appendSource = { nextUrl, nextClipStartMs ->
                player.addMediaSource(createSource(nextUrl, nextClipStartMs))
            },
        ).also { created -> rearmEnded = created::rearmEnded }
    }
    val player = playback.player
    LaunchedEffect(player, url, clipStartMs) {
        // A prefetched Timeline window already became the active media item seamlessly: keep playing.
        val currentItem = player.currentMediaItem
        val alreadyPlaying = currentItem?.localConfiguration?.uri?.toString() == url &&
            currentItem.clippingConfiguration.startPositionMs == clipStartMs
        if (alreadyPlaying && player.playerError == null) {
            return@LaunchedEffect
        }
        val source = createSource(url, clipStartMs)
        val offset = if (currentItem == null) resume.positionMs else 0L
        playback.resetPositions()
        playback.error = null
        playback.playerError = null
        playback.outagePaused = false
        playback.errorDuringOutage = false
        if (offset > 0L) playback.recordPosition(offset)
        player.setMediaSource(source, offset)
        if (resume.stoppedForBackground) {
            resume.positionMs = offset
            resume.sourceChanged = true
        } else {
            player.prepare()
        }
    }
    LaunchedEffect(playback, serverUnreachable) {
        snapshotFlow { playback.error to playback.playerError }.collect { (error, cause) ->
            val outageCause = !missingPlaylist(cause) && isUnreachablePlaybackError(cause, serverUnreachable = true)
            if (serverUnreachable && error != null && outageCause) {
                playback.errorDuringOutage = true
            } else if (error == null) {
                playback.errorDuringOutage = false
            }
        }
    }
    DisposableEffect(player) {
        playback.playbackState = player.playbackState
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                playback.playbackState = playbackState
                if (playbackState == Player.STATE_READY) {
                    playback.outagePaused = false
                    playback.recordPosition(player.currentPosition)
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    playback.recordPosition(newPosition.positionMs)
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val uri = mediaItem?.localConfiguration?.uri?.toString() ?: return
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                    if (timelineCamera != null) {
                        val index = player.currentMediaItemIndex
                        if (index > 0) player.removeMediaItems(0, index)
                    }
                    playback.resetPositions()
                    playback.recordPosition(player.currentPosition)
                    latestMediaItemChanged?.invoke(uri)
                }
            }

            override fun onPlayerError(e: PlaybackException) {
                if (refusesSession(e)) sessionLost()
                playback.captureRecoveryPosition()
                playback.outagePaused = false
                playback.playerError = e
                playback.errorDuringOutage = !missingPlaylist(e) && isUnreachablePlaybackError(e, latestUnreachable.value)
                playback.error = timelinePlaybackError(e, latestUnreachable.value)
            }
        }
        player.addListener(listener)
        resume.player = player
        onDispose {
            // Before it is released, while it still knows where it was.
            resume.rememberIntent()
            resume.player = null
            player.removeListener(listener)
            player.release()
        }
    }
    StopWhileBackgrounded(
        player,
        resume,
        onBackground = { if (playback.endedNotified) playback.resumingEndedFromBackground = true },
    ) { playback.resumePositionMs }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestPosition by rememberUpdatedState(onPosition)
    val latestEnded by rememberUpdatedState(onEnded)
    // Track playback position for every player so Retry resumes from where it stopped,
    // and report ticks to callers (such as Timeline) that follow playback progress.
    LaunchedEffect(player, url, prefetchLeadMs, lifecycle) {
        playback.rearmEnded()
        val endResetListener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && !resume.stoppedForBackground) playback.rearmEnded()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (resume.stoppedForBackground) return
                if (playback.resumingEndedFromBackground) {
                    when (playbackState) {
                        Player.STATE_READY -> playback.rearmEnded()
                        Player.STATE_ENDED -> playback.resumingEndedFromBackground = false
                        Player.STATE_BUFFERING, Player.STATE_IDLE -> Unit
                    }
                } else if (playbackState != Player.STATE_ENDED) {
                    playback.endedNotified = false
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK &&
                    !resume.stoppedForBackground &&
                    !resume.resumingFromBackground
                ) {
                    playback.rearmEnded()
                }
            }
        }
        player.addListener(endResetListener)
        try {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    if (player.currentMediaItem?.localConfiguration?.uri.toString() == url) {
                        if (!player.finishedPlaying && !playback.resumingEndedFromBackground) {
                            playback.endedNotified = false
                        }
                        when {
                            player.playbackState == Player.STATE_READY -> {
                                val position = player.currentPosition
                                playback.recordPosition(position)
                                latestPosition?.invoke(position)
                                if (latestApproachingEnd != null && playback.isApproachingEnd(prefetchLeadMs, position)) {
                                    latestApproachingEnd?.invoke()
                                }
                            }
                            player.finishedPlaying -> {
                                if (player.hasNextMediaItem()) {
                                    player.seekToNextMediaItem()
                                    player.prepare()
                                } else if (!playback.endedNotified) {
                                    playback.endedNotified = true
                                    latestEnded?.invoke()
                                }
                            }
                        }
                    } else if (!playback.resumingEndedFromBackground) {
                        playback.endedNotified = false
                    }
                    delay(POSITION_INTERVAL_MS)
                }
            }
        } finally {
            player.removeListener(endResetListener)
        }
    }
    return playback
}

/** Shared-outage state and user-initiated Retry helper reused across player screens. */
internal class SharedOutageControl(
    val raw: Boolean,
    val dismissed: Boolean,
    val retry: () -> Unit,
) {
    val active: Boolean get() = raw && !dismissed
}

/** Plain holder for tracking an active retry coroutine without snapshot recompositions. */
private class ActiveJobHolder(var job: Job? = null)

@Composable
internal fun rememberSharedOutageControl(
    vm: AppViewModel?,
    session: Session,
    onRetryStart: (() -> Unit)? = null,
): SharedOutageControl {
    val raw = vm != null && (vm.remoteAccess?.unreachable == true || vm.hasUnreachableGridLoad)
    var dismissed by remember(vm) { mutableStateOf(false) }
    val retryJob = remember(vm) { ActiveJobHolder() }
    val retryScope = rememberCoroutineScope()
    val retry: () -> Unit = {
        onRetryStart?.invoke()
        if (vm != null && raw && retryJob.job?.isActive != true) {
            dismissed = true
            retryJob.job = retryScope.launch {
                try {
                    val jobs = listOfNotNull(
                        vm.remoteAccess?.takeIf { it.unreachable }?.check(reusePending = true),
                        if (vm.hasUnreachableCameraLoad) vm.refreshCamerasSilently() else null,
                        if (vm.hasUnreachableReviewLoad) vm.reviewStore.refresh(session.api) else null,
                    )
                    jobs.forEach { it.join() }
                } finally {
                    dismissed = false
                }
            }
        }
    }
    return SharedOutageControl(raw = raw, dismissed = dismissed, retry = retry)
}

/** Shared-outage state for non-Timeline recording players (event, recording, moment, saved clip). */
internal class PlayerOutageState(
    val playback: VodPlayback,
    val showInlineUnreachable: Boolean,
    val retryUnreachable: () -> Unit,
)

/**
 * Wires a non-Timeline VOD player to the session's shared outage recovery ([OnOutageRecovered]),
 * stopping the buffering spinner and dimming the frame on a confirmed outage and resuming from the
 * saved position on automatic recovery or Retry.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun rememberOutageAwareVodPlayback(
    vm: AppViewModel?,
    session: Session,
    url: String,
    initialPositionMs: Long = 0,
    exportMp4: Boolean = false,
): PlayerOutageState {
    val outage = rememberSharedOutageControl(vm, session)
    val sharedOutage = outage.active
    val playback = rememberVodPlayback(
        session = session,
        url = url,
        initialPositionMs = initialPositionMs,
        exportMp4 = exportMp4,
        keepFrame = true,
        serverUnreachable = sharedOutage,
        onRetry = outage.retry,
    )
    val playerError = playback.playerError ?: playback.player.playerError
    val playerUnreachable = playback.error != null &&
        !missingPlaylist(playerError) &&
        (playback.errorDuringOutage || isUnreachablePlaybackError(playerError, serverUnreachable = sharedOutage))
    LaunchedEffect(playback, sharedOutage, playback.playbackState, playback.error) {
        if (sharedOutage && playback.error == null && playback.playbackState == Player.STATE_BUFFERING) {
            playback.pauseForOutage()
        } else if (!sharedOutage && playback.outagePaused) {
            if (playback.error == null) {
                playback.resumeFromOutage()
            } else {
                playback.outagePaused = false
            }
        }
    }
    var hadOutage by remember(playback) { mutableStateOf(false) }
    LaunchedEffect(playback, sharedOutage, outage.dismissed) {
        if (sharedOutage) {
            hadOutage = true
        } else if (hadOutage && !outage.dismissed) {
            hadOutage = false
            if (playback.errorDuringOutage || playerUnreachable) playback.recoverFromError()
        }
    }
    if (vm != null) {
        OnOutageRecovered(vm) {
            val sharedCleared = vm.remoteAccess?.unreachable != true && !vm.hasUnreachableGridLoad
            if (sharedCleared) {
                when {
                    playback.outagePaused -> playback.resumeFromOutage()
                    playback.errorDuringOutage || playerUnreachable -> playback.recoverFromError()
                }
            }
        }
    }
    val retryUnreachable: () -> Unit = {
        outage.retry()
        when {
            playback.error != null || playback.outagePaused -> playback.retry()
            playback.player.playbackState != Player.STATE_READY &&
                playback.player.playbackState != Player.STATE_ENDED -> {
                playback.captureRecoveryPosition()
                playback.player.stop()
                playback.resumeFromOutage()
            }
        }
    }
    val videoShowsUnreachable = playback.outagePaused || playerUnreachable
    return PlayerOutageState(
        playback = playback,
        showInlineUnreachable = sharedOutage && !videoShowsUnreachable,
        retryUnreachable = retryUnreachable,
    )
}

/**
 * Shows [playback]'s picture, its controls, and its error if it has one. An error
 * takes the controls' place: they are hidden, and the reason and a Retry button
 * sit centered on a dark scrim, so neither is drawn over the play button.
 * The screen stays on while it plays, and may time out once it is paused.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun VodVideo(
    playback: VodPlayback,
    modifier: Modifier = Modifier,
    missingVideo: (@Composable () -> Unit)? = null,
    media: MediaFiles? = null,
    frameCamera: String? = null,
    fullscreenBar: Boolean = false,
) {
    val error = playback.error
    val cause = playback.playerError ?: playback.player.playerError
    val showMissing = playback.noRecording || (error != null && missingPlaylist(cause))
    if (missingVideo != null && showMissing) {
        Box(modifier) { missingVideo() }
        return
    }
    val playing = rememberIsPlaying(playback.player)
    key(playback) {
        val zoom = playback.zoom
        var view by remember { mutableStateOf<PlayerView?>(null) }
        var controlsVisible by remember { mutableStateOf(false) }
        var centerControlsTop by remember { mutableStateOf<Int?>(null) }
        var saveSlotTop by remember { mutableIntStateOf(0) }
        val density = LocalDensity.current
        val minBubbleHeight = remember(density) { with(density) { 56.dp.roundToPx() } }
        var measuredBubbleHeight by remember(density) { mutableIntStateOf(0) }
        Box(modifier) {
            AndroidView(
                factory = { ctx ->
                    (LayoutInflater.from(ctx).inflate(R.layout.vod_player, FrameLayout(ctx), false) as PlayerView).apply playerView@{
                        val content = findViewById<FrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
                        // Below Media3's controls, so the seek bar and play button still receive their own gestures.
                        content.addView(
                            ComposeView(ctx).apply {
                                setContent { Box(Modifier.fillMaxSize().zoomGestures(zoom) { this@playerView.performClick() }) }
                            },
                        )
                        fun centerButtonsTop(): Int? {
                            val controls = findViewById<View>(androidx.media3.ui.R.id.exo_center_controls) ?: return null
                            return if (controls.height > 0) controls.topIn(this) + controls.paddingTop else null
                        }
                        setControllerVisibilityListener(
                            PlayerView.ControllerVisibilityListener { visibility ->
                                controlsVisible = visibility == View.VISIBLE
                                centerControlsTop = centerButtonsTop()
                            },
                        )
                        findViewById<View>(androidx.media3.ui.R.id.exo_center_controls)?.addOnLayoutChangeListener {
                                _,
                                _,
                                _,
                                _,
                                _,
                                _,
                                _,
                                _,
                                _,
                            ->
                            centerControlsTop = centerButtonsTop()
                        }
                        controlsVisible = isControllerFullyVisible
                        view = this
                    }
                },
                update = {
                    it.videoSurfaceView?.apply {
                        scaleX = zoom.scale
                        scaleY = zoom.scale
                        translationX = zoom.offset.x
                        translationY = zoom.offset.y
                    }
                    it.setKeepContentOnPlayerReset(playback.keepFrame)
                    it.player = playback.viewPlayer
                    // Timeline windows are internal slices; hide the playlist counter so it never disagrees with the wall clock.
                    it.findViewById<View>(androidx.media3.ui.R.id.exo_time)?.visibility =
                        if (playback.hidePlaylistTime) View.GONE else View.VISIBLE
                    // Play and seek do nothing for a player that failed or stopped for an outage; Retry is the way on.
                    val blocked = error != null || playback.outagePaused
                    it.useController = !blocked
                    it.keepScreenOn = playing && !blocked
                },
                // The view of the layout being left lets go, and the next one takes the picture.
                onRelease = { it.player = null },
                modifier = Modifier.fillMaxSize(),
            )
            if (error != null || playback.outagePaused) {
                val unreachable = playback.outagePaused ||
                    playback.errorDuringOutage ||
                    isUnreachablePlaybackError(cause, serverUnreachable = playback.isServerUnreachable)
                val displayError = if (unreachable) uiText(R.string.status_cant_reach) else checkNotNull(error)
                val icon = if (unreachable) Icons.Outlined.CloudOff else Icons.Outlined.ErrorOutline
                VodError(displayError, onRetry = playback::performRetry, Modifier.fillMaxSize(), icon = icon)
            } else {
                val playerView = view
                if (playerView != null) {
                    val zoomInset = if (fullscreenBar) {
                        Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                            .padding(start = 4.dp, top = 60.dp, end = 4.dp)
                    } else {
                        Modifier.padding(top = 48.dp)
                    }
                    val saveInset = if (fullscreenBar) zoomInset else Modifier
                    Box(Modifier.align(Alignment.TopEnd).then(zoomInset)) {
                        OverlayIconButton(
                            if (zoom.zoomed) Icons.Outlined.ZoomOut else Icons.Outlined.ZoomIn,
                            stringResource(if (zoom.zoomed) R.string.frame_reset_zoom else R.string.cam_zoom_in),
                        ) {
                            val frame = Size(playerView.width.toFloat(), playerView.height.toFloat())
                            zoom.toggle(Offset.Zero, frame)
                        }
                    }
                    if (playback.api != null && media != null) {
                        val bubbleHeight = maxOf(minBubbleHeight, measuredBubbleHeight)
                        val buttonsTop = centerControlsTop
                        val clearsControls = !controlsVisible || (buttonsTop != null && saveSlotTop + bubbleHeight <= buttonsTop)
                        Box(
                            Modifier
                                .align(Alignment.TopStart)
                                .then(saveInset)
                                .onGloballyPositioned { coords -> saveSlotTop = coords.positionInParent().y.roundToInt() },
                        ) {
                            SavePausedFrame(
                                playback.api,
                                playerView.videoSurfaceView as? TextureView,
                                playback.player,
                                media,
                                Modifier.onSizeChanged { if (it.height > 0) measuredBubbleHeight = it.height },
                                cameraLabel = frameCamera,
                                visible = clearsControls,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A missing segment in a playable playlist can be transient. Only a missing playlist retires an event's Retry. */
@OptIn(UnstableApi::class)
internal fun missingPlaylist(error: PlaybackException?): Boolean {
    val response = generateSequence<Throwable>(error) { it.cause }.take(8)
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
    return response?.responseCode == HTTP_NOT_FOUND && response.dataSpec.uri.lastPathSegment?.endsWith(".m3u8") == true
}

/** Why the recording stopped and a way to try again, legible over any picture. */
@Composable
internal fun VodError(
    error: UiText,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Outlined.ErrorOutline,
) {
    Box(modifier.background(Color.Black.copy(alpha = SCRIM_ALPHA)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, contentDescription = null, tint = Palette.Alert, modifier = Modifier.size(32.dp))
            Text(
                error.resolve(),
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Button(onClick = onRetry, colors = accentButtonColors(), modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.retry))
            }
        }
    }
}

/**
 * Stops [player] while the app is in the background or the screen is off, so
 * the recording's buffers and hardware decoder are released and its sound does
 * not carry on unseen, then prepares and seeks back on return, playing on only
 * if it was playing when it left.
 */
@Composable
private fun StopWhileBackgrounded(
    player: Player,
    intent: VodResume,
    onBackground: () -> Unit = {},
    preferredPositionMs: () -> Long? = { null },
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, player) {
        // Opened while already in the background, it waits for the app to return.
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            onBackground()
            intent.stopForBackground(player, preferredPositionMs())
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    onBackground()
                    intent.stopForBackground(player, preferredPositionMs())
                }
                Lifecycle.Event.ON_START -> intent.resumeFromBackground(player)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

/** Distance in pixels from [ancestor]'s top edge down to this view's top edge. */
private fun View.topIn(ancestor: View): Int {
    var top = 0
    var current: View? = this
    while (current != null && current !== ancestor) {
        top += current.top
        current = current.parent as? View
    }
    return if (current === ancestor) top else 0
}

/** An automatic handoff is appropriate only when playback reached its end with play still requested. */
internal val Player.finishedPlaying: Boolean get() = playWhenReady && playbackState == Player.STATE_ENDED

private const val POSITION_INTERVAL_MS = 250L

/** Dark enough for white text over a bright picture, light enough to still see it. */
private const val SCRIM_ALPHA = 0.72f

private val TIMELINE_HIDDEN_COMMANDS = setOf(
    Player.COMMAND_SEEK_TO_NEXT,
    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
    Player.COMMAND_SEEK_TO_PREVIOUS,
    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
)

// Only network transport error codes belong here; ERROR_CODE_TIMEOUT is a player operation timeout.
private val UNREACHABLE_PLAYBACK_ERROR_CODES = setOf(
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
)
