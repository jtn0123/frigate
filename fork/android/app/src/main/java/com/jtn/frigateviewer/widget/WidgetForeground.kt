package com.jtn.frigateviewer.widget

import android.content.Context
import android.util.Log
import androidx.compose.runtime.snapshotFlow
import androidx.work.WorkManager
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.work.WidgetWorker
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val HOLD_MS = 30_000L
private val handoffs = CoroutineScope(
    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
        Log.w("FrigateWidget", "Foreground refresh failed: ${error.javaClass.simpleName}")
    },
)

/** Called once per foreground visit. Only the activity establishes a route. */
internal suspend fun refreshOnForeground(context: Context, access: RemoteAccess?) {
    val ids = CameraWidget.ids(context)
    if (ids.isEmpty()) return
    if (access != null && context.container.settingsStore.tunnel.first()?.enabled == true) {
        snapshotFlow { access.status }.first { it in usableRoutes }
    }
    val hold = access?.holds?.hold()
    handoffs.launch {
        try {
            withTimeoutOrNull(HOLD_MS) {
                val targets = WidgetUpdates(context).local(ids)
                if (targets.isNotEmpty()) {
                    val name = WidgetWorker.enqueue(context, targets)
                    WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(name).first { jobs ->
                        jobs.any { it.state.isFinished }
                    }
                }
            }
        } finally {
            hold?.close()
        }
    }
}

private val usableRoutes = setOf(TunnelStatus.Home, TunnelStatus.OtherVpn, TunnelStatus.Connected)
