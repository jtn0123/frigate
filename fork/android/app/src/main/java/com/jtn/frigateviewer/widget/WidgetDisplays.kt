package com.jtn.frigateviewer.widget

import android.content.SharedPreferences
import androidx.core.content.edit
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.Failure

/** Only the host asks for a replay. Its process may outlive the provider's. */
internal class WidgetDisplays(private val prefs: SharedPreferences) {
    operator fun get(id: Int) = prefs.getString("display_$id", null)?.let(::readWidgetDisplay)

    operator fun set(id: Int, content: WidgetContent) = prefs.edit { putString("display_$id", content.displayRecord()) }
}

// These keys are stored across app upgrades. Never store the frame, request URL or credentials.
private val displays = mapOf(
    "storage" to WidgetContent.AwaitingStorage,
    "interrupted" to WidgetContent.Interrupted,
    "requested" to WidgetContent.Requested,
    "refreshing" to WidgetContent.Refreshing,
    "offline-camera" to WidgetContent.CameraOffline(),
    "locked" to WidgetContent.Locked,
    "signed-out" to WidgetContent.SignedOut,
    "login-redirect" to WidgetContent.LoginRedirect,
    "away" to WidgetContent.Failed(Failure.Offline),
    "timeout" to WidgetContent.Failed(Failure.Timeout),
    "unknown-host" to WidgetContent.Failed(Failure.ServerNotFound),
    "bad-response" to WidgetContent.Failed(Failure.BadResponse),
    "invalid-address" to WidgetContent.Failed(Failure.InvalidAddress),
    "changed-cert" to WidgetContent.Failed(Failure.CertificateChanged),
    "untrusted-cert" to WidgetContent.Failed(Failure.CertificateUntrusted),
    "rejected-cert" to WidgetContent.Failed(Failure.CertificateRejected),
    "forbidden" to WidgetContent.Failed(Failure.Forbidden),
    "refused" to WidgetContent.Failed(Failure.Refused(AuthResource.SNAPSHOT)),
    "expired" to WidgetContent.Failed(Failure.SessionExpired),
    "cancelled" to WidgetContent.Failed(Failure.Cancelled),
    "reconnecting" to WidgetContent.Failed(Failure.Reconnecting),
    "other" to WidgetContent.Failed(Failure.Other),
)
private val keys = displays.entries.associate { (key, state) -> state to key }

private fun WidgetContent.displayRecord(): String = when (this) {
    is WidgetContent.Ready, is WidgetContent.Cached -> "ready:${toReview ?: ""}"
    is WidgetContent.CameraOffline -> "offline-camera"
    is WidgetContent.Failed if reason is Failure.Http -> "http:${reason.code}:${reason.reason.orEmpty()}"
    else -> keys[this] ?: "other"
}

private fun readWidgetDisplay(record: String): WidgetContent? = when {
    record.startsWith("ready:") -> WidgetContent.Cached(record.substringAfter(':').toIntOrNull())
    record.startsWith("http:") -> {
        val fields = record.split(':', limit = 3)
        fields[1].toIntOrNull()?.let { WidgetContent.Failed(Failure.Http(it, null, fields.getOrNull(2)?.ifEmpty { null })) }
    }
    else -> displays[record]
}
