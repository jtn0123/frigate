package com.jtn.frigateviewer

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.ui.AppViewModel
import com.jtn.frigateviewer.ui.Navigator
import com.jtn.frigateviewer.ui.Overlay
import com.jtn.frigateviewer.ui.Tab
import com.jtn.frigateviewer.widget.widgetKey
import java.time.Instant
import kotlinx.coroutines.flow.first

private const val REVIEW = "com.jtn.frigateviewer.REVIEW"
private const val SEARCH = "com.jtn.frigateviewer.SEARCH"
private const val TIMELINE = "com.jtn.frigateviewer.RECENT_TIMELINE"
private const val RECENT_ID = "recent_timeline"
private const val LOOKBACK_SECONDS = 300L

internal data class ShortcutTarget(val action: String, val key: String? = null) {
    companion object {
        fun from(intent: Intent?): ShortcutTarget? = when (val action = intent?.action) {
            REVIEW, SEARCH -> ShortcutTarget(action)
            TIMELINE -> intent.identifier?.let { ShortcutTarget(action, it) }
            else -> null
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
                nav.push(Overlay.Timeline(name, now - LOOKBACK_SECONDS))
            }
        }
        return true
    }

    val needsCameras get() = action == TIMELINE
}

/** Keep the launcher's camera reference opaque, including in shortcuts pinned before sign-out. */
internal class RecentTimeline(private val context: Context) {
    private val launcher = context.getSystemService(ShortcutManager::class.java)
    private val published get() = launcher.dynamicShortcuts.firstOrNull { it.id == RECENT_ID }

    fun update(viewed: String?, cameras: Set<String>?) {
        val previous = published
        if (viewed != null && viewed in cameras.orEmpty()) {
            if (previous?.intent?.identifier == viewed) return
            val shortcut = ShortcutInfo.Builder(context, RECENT_ID)
                .setShortLabel(context.getString(R.string.shortcut_recent_timeline))
                .setIcon(Icon.createWithResource(context, R.drawable.ic_notification_camera))
                .setIntent(
                    Intent(context, MainActivity::class.java).setAction(TIMELINE).setIdentifier(viewed)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                ).build()
            launcher.addDynamicShortcuts(listOf(shortcut))
        } else if (previous != null && cameras != null && previous.intent?.identifier !in cameras) {
            launcher.removeDynamicShortcuts(listOf(RECENT_ID))
        }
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
            recent.update(null, emptySet())
        } else if (allowed && names != null) {
            recent.update(viewed?.let { widgetKey(owner.orEmpty(), it) }, names.keys)
        }
    }
    LaunchedEffect(target, allowed, owner) {
        if (target == null || !allowed) return@LaunchedEffect
        val current = if (target.needsCameras) {
            // A warm activity's previous config can still contain a camera that was deleted.
            if (!vm.cameraStatus.refreshing) vm.refreshCameras()
            snapshotFlow { vm.cameras !is Remote.Loading && !vm.cameraStatus.refreshing }.first { it }
            vm.startup.confirmed?.takeIf { vm.cameraStatus.cachedAt == null }
                ?.associate { widgetKey(owner.orEmpty(), it.name) to it.name }.orEmpty()
        } else {
            emptyMap()
        }
        if (!target.open(vm.nav, current, Instant.now().epochSecond)) {
            Toast.makeText(context, R.string.cam_unavailable, Toast.LENGTH_SHORT).show()
        }
        consumed()
    }
}
