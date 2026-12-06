package com.jtn.frigateviewer.alerts

import android.os.SystemClock
import com.jtn.frigateviewer.AppContainer
import com.jtn.frigateviewer.data.Failure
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
    private val post: (Long, String, String, AlertBatch) -> Unit,
    private val expired: (Long) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val store get() = container.settingsStore

    suspend fun run() = coroutineScope {
        val saved = store.settings.first()
        if (saved.appLock || saved.cameraAlerts.isEmpty() || !permitted()) return@coroutineScope
        // resumeSession uses the stored client configuration. It never obtains RemoteAccess or a tunnel hold.
        val session = container.resumeSession(saved, this) ?: return@coroutineScope
        val profile = remote { session.api.alertAccess(saved) }
        if (profile !is Remote.Ready) {
            if (profile == Remote.Failed(Failure.SessionExpired)) notifyExpired(saved)
            return@coroutineScope
        }
        rearmExpiry(saved)
        poll(session.api, saved, profile.value)
    }

    // The recorder accepted this login. Clearing the marker withdraws a notice left by a
    // transient refusal, and lets a later real expiry notify again.
    private suspend fun rearmExpiry(saved: ServerSettings) {
        store.alerts.update(saved) { current ->
            if (current.token == saved.token && (current.alertLoginRequired || current.alertExpiryNotified)) {
                current.copy(alertLoginRequired = false, alertExpiryNotified = false)
            } else {
                current
            }
        }
    }

    private suspend fun poll(api: FrigateApi, saved: ServerSettings, access: AlertAccess) {
        val allowed = access.cameras
        store.alerts.update(saved) { current ->
            current.copy(cameraAlerts = current.cameraAlerts.filterKeys { it in allowed || it !in saved.cameraAlerts })
        }
        var complete = true
        for ((camera, cursor) in saved.cameraAlerts.filterKeys { it in allowed }) {
            if (cursor.due(clock() + access.offsetMs)) {
                val failure = checkCamera(api, saved, camera, cursor, access.offsetMs)
                if (failure == Failure.SessionExpired) {
                    notifyExpired(saved)
                    return
                }
                if (failure != null) complete = false
            }
        }
        if (complete) {
            store.alerts.update(saved) {
                if (it.appLock || it.cameraAlerts.isEmpty() || it.token != saved.token) {
                    it
                } else {
                    it.copy(lastAlertCheckMs = clock())
                }
            }
        }
    }

    private suspend fun notifyExpired(saved: ServerSettings) {
        // Record the sign-in action before posting. A worker interrupted between the two
        // transactions can finish delivery next time, using the same notification ID.
        store.alerts.update(saved) { current ->
            val active = !current.appLock && current.cameraAlerts.isNotEmpty() && permitted()
            val refused = saved.token.isNotEmpty() && current.token == saved.token
            if (!current.alertExpiryNotified && active && refused) current.copy(alertLoginRequired = true) else current
        }
        store.alerts.update(saved) { current ->
            val active = !current.appLock && current.cameraAlerts.isNotEmpty() && permitted()
            if (active && current.alertLoginRequired && !current.alertExpiryNotified) {
                expired(saved.generation)
                current.copy(alertExpiryNotified = true)
            } else {
                current
            }
        }
    }

    private suspend fun checkCamera(api: FrigateApi, saved: ServerSettings, camera: String, cursor: AlertCursor, offsetMs: Long): Failure? {
        val now = clock()
        val since = cursor.after ?: TimeUnit.MILLISECONDS.toSeconds(cursor.enabledServerMs ?: (cursor.enabledAtMs + offsetMs))
        val page = remote { api.reviewPage(PAGE_SIZE, since, Severity.ALERT, camera, cursor.objects) }
        if (page !is Remote.Ready) return (page as? Remote.Failed)?.failure ?: Failure.BadResponse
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
            postReserved(saved, camera, batch)
        }
        return null
    }

    private suspend fun postReserved(saved: ServerSettings, camera: String, batch: AlertBatch) {
        val label = store.startup.cameraLabel(saved, camera) ?: camera.replace('_', ' ').replaceFirstChar(Char::uppercase)
        // Persist before delivery. A competing poll or process restart cannot replay this batch.
        store.alerts.update(saved) { current ->
            if (!current.appLock && permitted() &&
                current.cameraAlerts[camera] == batch.next
            ) {
                post(current.generation, camera, label, batch)
            }
            current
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
