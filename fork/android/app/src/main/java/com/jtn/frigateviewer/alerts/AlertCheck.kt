package com.jtn.frigateviewer.alerts

import android.os.SystemClock
import com.jtn.frigateviewer.AppContainer
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.data.reviewPage
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import okhttp3.Request

internal class AlertCheck(
    private val container: AppContainer,
    private val permitted: () -> Boolean,
    private val post: (Long, String, AlertBatch) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val store get() = container.settingsStore

    suspend fun run() = coroutineScope {
        val saved = store.settings.first()
        if (saved.appLock || saved.cameraAlerts.isEmpty() || !permitted()) return@coroutineScope
        // resumeSession uses the stored client configuration. It never obtains RemoteAccess or a tunnel hold.
        val session = container.resumeSession(saved, this) ?: return@coroutineScope
        val access = (remote { session.api.alertAccess(saved) } as? Remote.Ready)?.value ?: return@coroutineScope
        val allowed = access.cameras
        store.alerts.update(saved) { current ->
            current.copy(cameraAlerts = current.cameraAlerts.filterKeys { it in allowed || it !in saved.cameraAlerts })
        }
        saved.cameraAlerts.filterKeys { it in allowed }.forEach { (camera, cursor) ->
            if (cursor.due(clock() + access.offsetMs)) checkCamera(session.api, saved, camera, cursor, access.offsetMs)
        }
    }

    private suspend fun checkCamera(api: FrigateApi, saved: ServerSettings, camera: String, cursor: AlertCursor, offsetMs: Long) {
        val now = clock()
        val since = cursor.after ?: TimeUnit.MILLISECONDS.toSeconds(cursor.enabledServerMs ?: (cursor.enabledAtMs + offsetMs))
        val page = remote { api.reviewPage(Severity.ALERT, camera, PAGE_SIZE, after = since, labels = cursor.objects) }
        if (page !is Remote.Ready) return
        val batch = cursor.advance(camera, page.value.items, now, page.value.serverOffsetMs ?: offsetMs)
        var reserved = false
        store.alerts.update(saved) { current ->
            if (!current.appLock && permitted() && current.cameraAlerts[camera] == cursor) {
                reserved = true
                current.copy(cameraAlerts = current.cameraAlerts + (camera to batch.next))
            } else {
                current
            }
        }
        if (reserved && batch.count > 0) {
            // Persist before delivery. A competing poll or process restart cannot replay this batch.
            store.alerts.update(saved) { current ->
                if (!current.appLock && permitted() && current.cameraAlerts[camera] == batch.next) post(current.generation, camera, batch)
                current
            }
        }
    }
}

internal class AlertAccess(val cameras: List<String>, private val serverMs: Long?, receivedMs: Long) {
    val offsetMs = serverMs?.minus(receivedMs) ?: 0L
    private val receivedElapsed = SystemClock.elapsedRealtime()

    // Settings can stay open through a device clock adjustment before the user opts in.
    fun serverNowMs() = serverMs?.plus(SystemClock.elapsedRealtime() - receivedElapsed)
}

internal suspend fun FrigateApi.alertAccess(settings: ServerSettings) = call(
    Request.Builder().url(url("api/profile")).build(),
) { response ->
    val profile = json.decodeFromString<Profile>(response.body.string())
    // A named login must still resolve to the same account on the recorder.
    require(settings.username.isEmpty() || profile.username == settings.username)
    AlertAccess(requireNotNull(profile.allowedCameras).sorted(), response.headers.getDate("Date")?.time, response.receivedResponseAtMillis)
}
