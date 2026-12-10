package com.jtn.frigateviewer.ui

import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.remote

/** Consecutive timeouts or unreachable Timeline lookups needed to confirm an outage on their own. */
internal const val OUTAGE_CONFIRM_TIMEOUTS = 2

/**
 * Invokes [onRecovered] after the session outage collector finishes reconnect recovery, so a screen
 * can resume its own player or lookup without repeating session outage detection.
 */
@Composable
internal fun OnOutageRecovered(vm: AppViewModel, onRecovered: () -> Unit) {
    val latest by rememberUpdatedState(onRecovered)
    var seen by remember(vm) { mutableIntStateOf(vm.outageRecoveryGeneration) }
    LaunchedEffect(vm, vm.outageRecoveryGeneration) {
        val current = vm.outageRecoveryGeneration
        if (current != seen) {
            seen = current
            latest()
        }
    }
}

/** Shared retry-after-outage state for Timeline and non-Timeline VOD players. */
internal class OutageRetry(
    val missing: Boolean,
    val playerUnreachable: Boolean,
    val retry: () -> Unit,
)

/**
 * Coordinates outage pausing, automatic recovery on [OnOutageRecovered] or shared-outage clear,
 * and manual Retry for both Timeline and plain VOD players without duplicating recovery effects.
 *
 * When [recoverOncePerOutage] is true (Timeline), all automatic recovery paths funnel through a
 * once-per-outage guard that also reloads Timeline data. When false (plain VOD players), each
 * recovery path keeps the unconditional VOD resume and precedence behavior.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun rememberOutageRetry(
    playback: VodPlayback,
    outage: SharedOutageControl,
    confirmedOutage: Boolean = outage.active,
    serverUnreachable: Boolean = outage.active,
    canPlayback: Boolean = true,
    apiUnreachable: Boolean = false,
    recoverOncePerOutage: Boolean = false,
    onRecover: () -> Unit = {},
): OutageRetry {
    val latestOnRecover by rememberUpdatedState(onRecover)
    var recoveredThisOutage by remember(playback) { mutableStateOf(false) }
    val playerError = playback.playerError ?: playback.player.playerError
    val missing = playback.error != null && missingPlaylist(playerError)
    val playerUnreachable = playback.error != null &&
        (playback.errorDuringOutage || isUnreachablePlaybackError(playerError, serverUnreachable = serverUnreachable))
    val recoverFromOutageOnce: () -> Unit = {
        if (!recoveredThisOutage) {
            recoveredThisOutage = true
            latestOnRecover()
            when {
                playback.error != null && (playback.errorDuringOutage || playerUnreachable || (missing && apiUnreachable)) ->
                    playback.recoverFromError()
                playback.outagePaused && canPlayback && playback.error == null -> playback.resumeFromOutage()
                playback.outagePaused -> playback.outagePaused = false
            }
        }
    }
    if (recoverOncePerOutage) {
        val outageActive = confirmedOutage || playback.outagePaused || playback.playerError != null
        val fullyRecovered = !confirmedOutage && !apiUnreachable && !playback.outagePaused && playback.error == null
        LaunchedEffect(playback, outageActive, fullyRecovered) {
            if (outageActive || fullyRecovered) {
                recoveredThisOutage = false
            }
        }
    }
    LaunchedEffect(playback, confirmedOutage, canPlayback, playback.playbackState, playback.error) {
        val canPauseBuffering = confirmedOutage && canPlayback && playback.error == null
        if (canPauseBuffering && playback.playbackState == Player.STATE_BUFFERING) {
            playback.pauseForOutage()
        } else if (!confirmedOutage && playback.outagePaused) {
            if (recoverOncePerOutage) {
                recoverFromOutageOnce()
            } else if (playback.error == null) {
                playback.resumeFromOutage()
            } else {
                playback.outagePaused = false
            }
        }
    }
    val sharedOutage = outage.active
    var hadSharedOutage by remember(playback) { mutableStateOf(false) }
    LaunchedEffect(playback, sharedOutage, outage.dismissed) {
        if (sharedOutage) {
            hadSharedOutage = true
        } else if (hadSharedOutage && !outage.dismissed) {
            hadSharedOutage = false
            if (recoverOncePerOutage) {
                recoverFromOutageOnce()
            } else if (playback.errorDuringOutage || playerUnreachable) {
                playback.recoverFromError()
            }
        }
    }
    val vm = outage.vm
    if (vm != null) {
        OnOutageRecovered(vm) {
            val sharedCleared = vm.remoteAccess?.unreachable != true && !vm.hasUnreachableCameraLoad
            if (sharedCleared) {
                if (recoverOncePerOutage) {
                    val needsRecovery = apiUnreachable || playback.outagePaused || playback.errorDuringOutage || playerUnreachable
                    if (needsRecovery) recoverFromOutageOnce()
                } else {
                    when {
                        playback.outagePaused -> playback.resumeFromOutage()
                        playback.errorDuringOutage || playerUnreachable -> playback.recoverFromError()
                    }
                }
            }
        }
    }
    val retryUnreachable: () -> Unit = {
        outage.retry()
        when {
            playback.error != null || playback.outagePaused -> playback.retry()
            // Cancel a stuck buffering load immediately instead of waiting for ExoPlayer's retries.
            canPlayback && playback.player.playbackState != Player.STATE_READY &&
                playback.player.playbackState != Player.STATE_ENDED -> {
                playback.captureRecoveryPosition()
                playback.player.stop()
                playback.resumeFromOutage()
            }
        }
    }
    return OutageRetry(missing = missing, playerUnreachable = playerUnreachable, retry = retryUnreachable)
}

/** Lookup state paired with shared-outage retry for Moment and Saved Clip screens. */
internal class OutageLookupState<T>(
    val state: Remote<T>,
    val outage: SharedOutageControl,
    val retryDirect: () -> Unit,
)

/**
 * Loads a single screen lookup (moment recording offset or saved clip info) and retries it
 * automatically when a shared outage clears, including late unreachable failures from an
 * in-flight request that finishes after recovery.
 */
@Composable
internal fun <T> rememberOutageLookup(
    vm: AppViewModel?,
    session: Session,
    key: Any,
    load: suspend () -> T,
): OutageLookupState<T> {
    var attempt by remember(key) { mutableIntStateOf(0) }
    var state by remember(key) { mutableStateOf<Remote<T>>(Remote.Loading) }
    var retryLateUnreachable by remember(key) { mutableStateOf(false) }
    val sessionLost = LocalSessionLost.current
    val latestLoad by rememberUpdatedState(load)
    LaunchedEffect(key, attempt) {
        state = Remote.Loading
        val loaded = remote { latestLoad() }
        when {
            (loaded as? Remote.Failed)?.failure?.endsSession == true -> {
                retryLateUnreachable = false
                state = loaded
                sessionLost()
            }
            loaded is Remote.Failed && loaded.failure.isUnreachable && retryLateUnreachable -> {
                retryLateUnreachable = false
                attempt++
            }
            else -> {
                retryLateUnreachable = false
                state = loaded
            }
        }
    }
    val outage = rememberSharedOutageControl(vm, session) { attempt++ }
    val sharedOutage = outage.active
    var loadingDuringOutage by remember(key) { mutableStateOf(false) }
    LaunchedEffect(sharedOutage, state, outage.dismissed) {
        if (sharedOutage && state == Remote.Loading) {
            loadingDuringOutage = true
        } else if (!sharedOutage && !outage.dismissed && loadingDuringOutage) {
            loadingDuringOutage = false
            if (state == Remote.Loading || (state as? Remote.Failed)?.failure?.isUnreachable == true) {
                retryLateUnreachable = true
                attempt++
            }
        }
    }
    if (vm != null && state !is Remote.Ready) {
        OnOutageRecovered(vm) {
            val sharedCleared = vm.remoteAccess?.unreachable != true && !vm.hasUnreachableCameraLoad
            if (sharedCleared) {
                when {
                    (state as? Remote.Failed)?.failure?.isUnreachable == true -> attempt++
                    state == Remote.Loading && loadingDuringOutage -> {
                        loadingDuringOutage = false
                        retryLateUnreachable = true
                        attempt++
                    }
                    state == Remote.Loading -> retryLateUnreachable = true
                }
            }
        }
    }
    return OutageLookupState(state = state, outage = outage, retryDirect = { attempt++ })
}

internal fun RefreshStatus.isUnconfirmedTimeout(feed: LiveFeed): Boolean =
    lastFailure == Failure.Timeout &&
        consecutiveTimeouts < OUTAGE_CONFIRM_TIMEOUTS &&
        !feed.matchesConfirmedOutage(timeoutOutageSignal)

/** A single slow request on Timeline does not trigger an outage notice; two timeouts or shared outage confirmation do. */
internal fun isConfirmedTimelineUnreachable(failure: Failure?, confirmedTimeout: Boolean, timeoutCount: Int): Boolean = when {
    failure == null || !failure.isUnreachable -> false
    failure != Failure.Timeout -> true
    else -> confirmedTimeout || timeoutCount >= OUTAGE_CONFIRM_TIMEOUTS
}
