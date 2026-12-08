package com.jtn.frigateviewer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote

/** Consecutive timeouts or unreachable Timeline lookups needed to confirm an outage on their own. */
internal const val OUTAGE_CONFIRM_TIMEOUTS = 2

/**
 * Mirrors CamerasScreen's silent outage confirmation and automatic recovery so Timeline and
 * Review detect an unreachable server within the same ~15-20 s window and recover when the
 * live feed reconnects, without consuming CamerasScreen's single-shot feed signal.
 */
@Composable
internal fun ObserveSharedOutage(vm: AppViewModel, onConnectedRecovery: () -> Unit = {}) {
    val latestRecovery by rememberUpdatedState(onConnectedRecovery)
    var handledSignal by remember(vm) { mutableIntStateOf(0) }
    val loadUnreachable = vm.hasUnreachableCameraLoad
    LaunchedEffect(vm, loadUnreachable) {
        if (loadUnreachable) vm.remoteAccess?.outage?.reportUnreachable()
    }
    LaunchedEffect(vm, vm.feed.confirmedOutageSignal) {
        val signal = vm.feed.confirmedOutageSignal
        if (signal != 0 && signal != handledSignal) {
            handledSignal = signal
            val serverUnreachable = vm.remoteAccess?.unreachable == true || vm.hasUnreachableCameraLoad
            if (!serverUnreachable && !vm.cameraStatus.refreshing && !vm.startup.reading) {
                val unconfirmedTimeout = vm.isUnconfirmedCameraTimeout
                val routeCheck = if (unconfirmedTimeout) null else vm.remoteAccess?.outage?.reportUnreachable()
                if (routeCheck == null) {
                    vm.refreshCamerasSilently()
                } else {
                    routeCheck.join()
                    val stillUnconfirmed = vm.remoteAccess?.unreachable != true && !vm.hasUnreachableCameraLoad
                    if (stillUnconfirmed && !vm.cameraStatus.refreshing && !vm.startup.reading) {
                        vm.refreshCamerasSilently()
                    }
                }
            }
        }
    }
    val lastConnected = remember(vm) { ConnectedState(vm.feed.connected) }
    LaunchedEffect(vm, vm.feed.connected) {
        val reconnected = vm.feed.connected && !lastConnected.value
        lastConnected.value = vm.feed.connected
        if (vm.feed.connected) {
            val recovering = vm.cameraStatus.cachedAt != null || vm.remoteAccess?.unreachable == true || vm.cameras is Remote.Failed
            if (reconnected && !vm.hasUnreachableCameraLoad) vm.remoteAccess?.outage?.clear()
            val shouldRecover = recovering && (reconnected || vm.feed.reconnectedSinceOutage)
            if (shouldRecover || reconnected) {
                val recoveryJob = if (shouldRecover) {
                    vm.remoteAccess?.outage?.reportReachable() ?: vm.refreshCamerasSilently()
                } else {
                    null
                }
                recoveryJob?.join()
                latestRecovery()
                if (vm.hasUnreachableReviewLoad) {
                    (vm.reviewStore.fetches.pendingCatchUp ?: vm.session?.api?.let(vm.reviewStore::refreshRecent))?.join()
                }
            }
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
