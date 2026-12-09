package com.jtn.frigateviewer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.Failure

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
