package com.jtn.frigateviewer.alerts

import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StorageState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Every alert edit, including publication, belongs to the same login that started the operation. */
internal class AlertPreferences(
    private val sessionChanges: Mutex,
    private val write: suspend ((ServerSettings) -> ServerSettings) -> StorageState,
) {
    suspend fun update(expected: ServerSettings, change: (ServerSettings) -> ServerSettings) = sessionChanges.withLock {
        write { if (it.canResume && expected.sameSession(it)) change(it) else it }
    }

    suspend fun setEnabled(expected: ServerSettings, camera: String, enabled: Boolean, serverNowMs: Long?) = update(expected) { current ->
        val choices = current.cameraAlerts
        when {
            !enabled -> current.copy(cameraAlerts = choices - camera)
            current.appLock || camera in choices -> current
            else -> current.copy(
                cameraAlerts = choices + (camera to AlertCursor(System.currentTimeMillis(), enabledServerMs = serverNowMs)),
            )
        }
    }

    suspend fun setObjects(expected: ServerSettings, camera: String, objects: Set<String>, serverNowMs: Long?) = update(
        expected,
    ) { current ->
        val prior = current.cameraAlerts[camera]
        if (prior == null || prior.objects == objects || current.appLock) {
            current
        } else {
            val next = AlertCursor(
                System.currentTimeMillis(),
                objects,
                enabledServerMs = serverNowMs,
                postedAtMs = prior.postedAtMs,
                latestId = prior.latestId,
            )
            current.copy(cameraAlerts = current.cameraAlerts + (camera to next))
        }
    }
}
