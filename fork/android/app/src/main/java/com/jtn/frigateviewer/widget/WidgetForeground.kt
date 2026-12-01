package com.jtn.frigateviewer.widget

import android.content.Context
import android.util.Log
import androidx.compose.runtime.snapshotFlow
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.jtn.frigateviewer.container
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.work.WidgetWorker
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// A queued handoff can straddle the tunnel's one-minute background grace.
private const val SCHEDULING_GRACE_MS = 75_000L
private const val PUBLICATION_GRACE_MS = 2_000L
private val handoffs = CoroutineScope(
    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
        Log.w("FrigateWidget", "Foreground refresh failed: ${error.javaClass.simpleName}")
    },
)

/** Called once per foreground visit. Only the activity establishes a route. */
internal suspend fun refreshOnForeground(context: Context, access: RemoteAccess?, scope: CoroutineScope = handoffs) {
    val ids = CameraWidget.ids(context)
    if (ids.isEmpty()) return
    val store = context.container.settingsStore
    if (access != null && (store.tunnel.first()?.enabled == true || store.externalVpn.first())) {
        snapshotFlow { access.routeReady }.first { it }
    }
    val hold = access?.holds?.hold()
    scope.launch {
        try {
            val running = withTimeoutOrNull(SCHEDULING_GRACE_MS) {
                val targets = WidgetUpdates(context).local(ids)
                if (targets.isEmpty()) return@withTimeoutOrNull null
                val name = WidgetWorker.enqueue(context, targets)
                val work = WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(name)
                val started = work.first { jobs ->
                    jobs.any {
                        it.state == WorkInfo.State.RUNNING || it.state.isFinished ||
                            it.runAttemptCount > 0
                    }
                }
                work.takeIf { started.any { it.state == WorkInfo.State.RUNNING } }
            }
            if (running != null) {
                withTimeoutOrNull(UPDATE_TIMEOUT_MS + PUBLICATION_GRACE_MS) {
                    running.first { jobs -> jobs.none { it.state == WorkInfo.State.RUNNING } }
                }
            }
        } finally {
            hold?.close()
        }
    }
}
