package com.jtn.frigateviewer.alerts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.data.review
import com.jtn.frigateviewer.ui.AppViewModel
import com.jtn.frigateviewer.ui.AuthState
import com.jtn.frigateviewer.ui.Tab
import kotlinx.coroutines.flow.first

@Composable
internal fun AlertForeground(vm: AppViewModel) {
    if (vm.authState != AuthState.READY || vm.session == null) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    LaunchedEffect(lifecycle, vm.session?.client) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val saved = context.container.settingsStore.settings.first()
            if (saved.cameraAlerts.isNotEmpty() && !saved.appLock) {
                vm.remoteAccess?.routeDecision?.first { it.isSettled }
                AlertWork.foreground(context, saved)
            }
        }
    }
}

@Composable
internal fun OpenCameraAlert(target: AlertTarget?, vm: AppViewModel, consumed: () -> Unit) {
    if (target == null || !vm.loaded) return
    val context = LocalContext.current
    val session = vm.session
    LaunchedEffect(target, session?.client, vm.authState, vm.appLock) {
        if (session == null || session.settings.generation != target.generation || vm.appLock) {
            consumed()
        } else if (vm.authState == AuthState.READY) {
            val saved = context.container.settingsStore.settings.first()
            if (target.current(saved) && vm.session?.client === session.client && !vm.appLock) {
                vm.showReviews(target.camera, Severity.ALERT)
                // The single-review endpoint checks current camera access, even for a cached event.
                val item = (remote { session.api.review(target.review) } as? Remote.Ready)?.value?.takeIf {
                    it.id == target.review && it.camera == target.camera && it.isAlert
                }
                val current = context.container.settingsStore.settings.first()
                val stillOnHistory = vm.nav.tab == Tab.REVIEW && vm.nav.overlays.isEmpty() &&
                    vm.cameraFilter == target.camera && vm.severity == Severity.ALERT
                val sameSession = vm.session?.client === session.client && !vm.appLock && target.current(current)
                if (sameSession && stillOnHistory && item != null) {
                    vm.openEvent(item)
                }
            }
            consumed()
        }
    }
}
