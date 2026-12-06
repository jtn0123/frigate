package com.jtn.frigateviewer

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.ui.AppViewModel
import com.jtn.frigateviewer.ui.Navigator
import com.jtn.frigateviewer.ui.Overlay
import com.jtn.frigateviewer.ui.Tab
import com.jtn.frigateviewer.widget.widgetKey
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val WIDGET_REVIEW_ALERTS = "com.jtn.frigateviewer.WIDGET_REVIEW_ALERTS"
private const val REVIEW = "com.jtn.frigateviewer.REVIEW"
private const val SEARCH = "com.jtn.frigateviewer.SEARCH"
private const val TIMELINE = "com.jtn.frigateviewer.RECENT_TIMELINE"
private const val RECENT_ID = "recent_timeline"
private const val REFRESH_TIMEOUT_MS = 10_000L
private const val LOOKBACK_SECONDS = 300L

internal data class ShortcutTarget(val action: String, val key: String? = null) {
    companion object {
        fun from(intent: Intent?): ShortcutTarget? {
            if (intent == null || intent.fromHistory) return null
            return when (val action = intent.action) {
                REVIEW, SEARCH, WIDGET_REVIEW_ALERTS -> ShortcutTarget(action)
                TIMELINE -> intent.identifier?.let { ShortcutTarget(action, it) }
                else -> null
            }
        }
    }

    /** Only camera keys from the current account's freshly confirmed roster can open a timeline. */
    fun open(nav: Navigator, cameras: Map<String, String>, now: Long): Boolean {
        nav.clear()
        nav.tab = if (action == TIMELINE) Tab.CAMERAS else Tab.REVIEW
        when (action) {
            SEARCH -> nav.push(Overlay.Search)
            TIMELINE -> {
                val name = cameras[key] ?: return false
                nav.push(Overlay.Timeline(name, now - LOOKBACK_SECONDS, rolling = true))
            }
        }
        return true
    }

    val needsCameras get() = action == TIMELINE
}

internal val Intent.fromHistory get() = flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

/** Keep the launcher's camera reference opaque, including in shortcuts pinned before sign-out. */
internal class RecentTimeline(private val context: Context) {
    private val launcher get() = context.getSystemService(ShortcutManager::class.java)
    private val published get() = launcher.dynamicShortcuts.firstOrNull { it.id == RECENT_ID }

    suspend fun publish(viewed: String?, cameras: Set<String>?) = withContext(Dispatchers.IO) {
        publications.withLock { update(viewed, cameras) }
    }

    private fun update(viewed: String?, cameras: Set<String>?) {
        val previous = published
        val priorCamera = previous?.intent?.identifier
        val camera = (viewed ?: priorCamera)?.takeIf { it in cameras.orEmpty() }
        if (camera != null) {
            if (camera == priorCamera && previous.extras?.getBoolean(CLOCK_ICON) == true) return
            val shortcut = ShortcutInfo.Builder(context, RECENT_ID)
                .setExtras(PersistableBundle().apply { putBoolean(CLOCK_ICON, true) })
                .setShortLabel(context.getString(R.string.shortcut_recent_timeline))
                .setIcon(Icon.createWithResource(context, R.drawable.shortcut_recent_timeline))
                .setIntent(
                    Intent(context, MainActivity::class.java).setAction(TIMELINE).setIdentifier(camera)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                ).build()
            launcher.addDynamicShortcuts(listOf(shortcut))
        } else if (previous != null && cameras != null && previous.intent?.identifier !in cameras) {
            launcher.removeDynamicShortcuts(listOf(RECENT_ID))
        }
    }

    private companion object {
        const val CLOCK_ICON = "clock_icon"
        val publications = Mutex()
    }
}

@Composable
internal fun ViewerShortcuts(vm: AppViewModel, target: ShortcutTarget?, consumed: () -> Unit) {
    val context = LocalContext.current
    val settings = vm.session?.settings
    val unlocked = vm.loaded && (!vm.appLock || !vm.lock.locked)
    val allowed = unlocked && settings != null && vm.authState.allowsViewer
    val owner = remember(settings?.generation, settings?.baseUrl, settings?.username) { settings?.pictureOwner }
    val names = remember(vm.startup.confirmed, owner) {
        vm.startup.confirmed?.associate { widgetKey(owner.orEmpty(), it.name) to it.name }
    }
    val viewed = when (val screen = vm.nav.overlays.lastOrNull()) {
        is Overlay.CameraDetail -> screen.camera
        is Overlay.Timeline -> screen.camera
        else -> null
    }
    LaunchedEffect(allowed, vm.loaded, settings == null, vm.unsavedSession, viewed, names) {
        val recent = RecentTimeline(context)
        if (vm.loaded && (settings == null || vm.unsavedSession)) {
            recent.publish(null, emptySet())
        } else if (allowed && names != null) {
            recent.publish(viewed?.let { widgetKey(owner.orEmpty(), it) }, names.keys)
        }
    }
    val revision = remember(target) { vm.nav.revision }
    LaunchedEffect(target, allowed, owner) {
        if (target == null || !allowed) return@LaunchedEffect
        val notice = if (target.needsCameras) {
            openTimelineShortcut(vm, target, owner.orEmpty(), revision)
        } else if (target.action == WIDGET_REVIEW_ALERTS) {
            vm.showReviews(null, Severity.ALERT)
            null
        } else {
            target.open(vm.nav, emptyMap(), Instant.now().epochSecond)
            null
        }
        notice?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
        consumed()
    }
}

private suspend fun openTimelineShortcut(vm: AppViewModel, target: ShortcutTarget, owner: String, revision: Long): Int? {
    if (vm.nav.revision != revision) return null
    if (!vm.cameraStatus.refreshing) vm.refreshCameras()
    val ready = awaitShortcutRefresh(vm.nav, revision) { vm.cameras !is Remote.Loading && !vm.cameraStatus.refreshing }
    if (vm.nav.revision != revision) return null
    val cameras = vm.startup.confirmed?.takeIf { ready && vm.cameraStatus.cachedAt == null }
    val names = cameras.orEmpty().associate { widgetKey(owner, it.name) to it.name }
    val opened = target.open(vm.nav, names, Instant.now().epochSecond)
    return when {
        opened -> null
        cameras == null -> R.string.shortcut_camera_offline
        else -> R.string.cam_unavailable
    }
}

internal suspend fun awaitShortcutRefresh(nav: Navigator, revision: Long, ready: () -> Boolean): Boolean =
    withTimeoutOrNull(REFRESH_TIMEOUT_MS) {
        snapshotFlow { nav.revision != revision || ready() }.first { it }
    } == true
