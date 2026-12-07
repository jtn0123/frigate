package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Failure

/** Plain message over black for a timeline gap or a past recording the server no longer has. */
@Composable
internal fun TimelineVideoMessage(
    icon: ImageVector,
    iconTint: Color,
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(32.dp))
            Text(
                message,
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            if (actionLabel != null && onAction != null) {
                Button(onClick = onAction, colors = accentButtonColors(), modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(actionLabel)
                }
            }
        }
    }
}

/** Quiet loading placeholder shown if the playlist fails before coverage finishes checking for a gap. */
@Composable
internal fun TimelineCheckingVideo() {
    val description = stringResource(R.string.timeline_checking_recordings)
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(
            color = Color.White,
            modifier = Modifier.semantics { contentDescription = description },
        )
    }
}

/**
 * Mirrors CamerasScreen's silent outage confirmation and automatic recovery so Timeline and
 * Review detect an unreachable server within the same ~15-20 s window and recover when the
 * live feed reconnects, without consuming CamerasScreen's single-shot feed signal.
 */
@Composable
internal fun ObserveSharedOutage(vm: AppViewModel, onConnectedRecovery: () -> Unit = {}) {
    val latestRecovery by rememberUpdatedState(onConnectedRecovery)
    var handledSignal by remember(vm) { mutableIntStateOf(0) }
    LaunchedEffect(vm, vm.feed.confirmedOutageSignal) {
        val signal = vm.feed.confirmedOutageSignal
        if (signal != 0 && signal != handledSignal) {
            handledSignal = signal
            val serverUnreachable = vm.remoteAccess?.unreachable == true || vm.hasUnreachableGridLoad
            if (!serverUnreachable && !vm.cameraStatus.refreshing && !vm.startup.reading) {
                val unconfirmedTimeout = vm.isUnconfirmedCameraTimeout || vm.isUnconfirmedReviewTimeout
                val routeCheck = if (unconfirmedTimeout) null else vm.remoteAccess?.outage?.reportUnreachable()
                if (routeCheck == null) {
                    vm.refreshCamerasSilently()
                } else {
                    routeCheck.join()
                    val stillUnconfirmed = vm.remoteAccess?.unreachable != true && !vm.hasUnreachableGridLoad
                    if (stillUnconfirmed && !vm.cameraStatus.refreshing && !vm.startup.reading) {
                        vm.refreshCamerasSilently()
                    }
                }
            }
        }
    }
    LaunchedEffect(vm, vm.feed.connected) {
        if (vm.feed.connected) {
            val recovering = vm.cameraStatus.cachedAt != null || vm.remoteAccess?.unreachable == true
            if (!vm.hasUnreachableGridLoad || recovering) vm.remoteAccess?.outage?.clear()
            if (recovering && vm.remoteAccess?.outage?.reportReachable() == null) {
                vm.refreshCamerasSilently()
            }
            latestRecovery()
        }
    }
}

internal fun RefreshStatus.isUnconfirmedTimeout(feed: LiveFeed): Boolean =
    lastFailure == Failure.Timeout &&
        consecutiveTimeouts < SHARED_OUTAGE_TIMEOUTS &&
        !feed.matchesConfirmedOutage(timeoutOutageSignal)

/** A single slow request on Timeline does not trigger an outage notice; two timeouts or shared outage confirmation do. */
internal fun isConfirmedTimelineUnreachable(failure: Failure?, confirmedTimeout: Boolean, timeoutCount: Int): Boolean = when {
    failure == null || !failure.isUnreachable -> false
    failure != Failure.Timeout -> true
    else -> confirmedTimeout || timeoutCount >= SHARED_OUTAGE_TIMEOUTS
}

private const val SHARED_OUTAGE_TIMEOUTS = 2
