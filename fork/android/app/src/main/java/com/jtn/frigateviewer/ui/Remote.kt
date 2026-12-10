package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AppIssue
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.ExportIssue
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.failureOf
import com.jtn.frigateviewer.data.remote

/**
 * Runs [block] as a [Remote]. When the server stops accepting this session
 * (an expired or revoked token, or a certificate the user has to check)
 * [onSessionLost] is called with the reason to show at sign-in, or null when
 * none is needed.
 */
suspend fun <T> loadRemote(onSessionLost: (UiText?) -> Unit, block: suspend () -> T): Remote<T> = remote(block).also { result ->
    if (result is Remote.Failed && result.failure.endsSession) onSessionLost(result.failure.signInReason)
}

/** What to tell the user at sign-in about a session that ended with this failure. */
internal val Failure.signInReason: UiText?
    get() = when (this) {
        Failure.CertificateChanged, Failure.CertificateUntrusted -> text
        else -> null
    }

/** A short, user-facing reason for the failure. */
val Remote.Failed.text: UiText get() = failure.text

/** Whether the failure means the app could not reach Frigate, rather than an error from it. */
internal val Failure.isUnreachable: Boolean
    get() = this == Failure.Offline || this == Failure.Timeout || this == Failure.ServerNotFound ||
        (this is Failure.Http && code in UNREACHABLE_HTTP_CODES)

private val UNREACHABLE_HTTP_CODES = setOf(502, 503, 504)

/** A short, user-facing reason for the failure. */
val Failure.text: UiText
    get() = when (this) {
        Failure.SessionExpired -> uiText(R.string.failure_session_expired)
        Failure.ServerNotFound -> uiText(R.string.failure_server_not_found)
        Failure.Offline -> uiText(R.string.failure_offline)
        Failure.Timeout -> uiText(R.string.failure_timeout)
        Failure.Forbidden -> uiText(R.string.failure_forbidden)
        is Failure.Http -> reason?.let(UiText::Plain) ?: uiText(R.string.failure_http, code)
        Failure.BadResponse -> uiText(R.string.failure_bad_response)
        Failure.InvalidAddress -> uiText(R.string.failure_invalid_address)
        Failure.CertificateChanged -> uiText(R.string.failure_certificate_changed)
        Failure.CertificateUntrusted -> uiText(R.string.failure_certificate_untrusted)
        Failure.CertificateRejected -> uiText(R.string.failure_certificate_rejected)
        Failure.Cancelled -> uiText(R.string.auth_request_cancelled)
        Failure.Reconnecting -> uiText(R.string.auth_reconnecting)
        is Failure.Refused -> uiText(resource.message)
        is Failure.Export -> when (issue) {
            ExportIssue.NOT_STARTED -> uiText(R.string.clip_export_not_started)
            ExportIssue.UNAVAILABLE -> uiText(R.string.clips_unavailable)
            ExportIssue.STOPPED -> uiText(R.string.clip_export_stopped)
            ExportIssue.TIMED_OUT -> uiText(R.string.clip_export_timed_out)
            ExportIssue.UNCONFIRMED -> uiText(R.string.clip_export_unconfirmed)
            ExportIssue.FAILED -> reason?.let(UiText::Plain) ?: uiText(R.string.clips_export_error)
        }
        AppIssue.MISSING_LOGIN_TOKEN -> uiText(R.string.login_missing_token)
        AppIssue.MISSING_CERTIFICATE -> uiText(R.string.login_missing_certificate)
        AppIssue.MEDIA_CREATE -> uiText(R.string.media_create_failed)
        AppIssue.MEDIA_WRITE -> uiText(R.string.media_write_failed)
        AppIssue.MEDIA_PUBLISH -> uiText(R.string.media_publish_failed)
        Failure.Other -> uiText(R.string.failure_unknown)
    }

/** At sign-in the user can choose to check a self-signed certificate. */
fun describeLoginError(e: Exception): UiText = when (val failure = failureOf(e)) {
    Failure.CertificateRejected -> uiText(R.string.login_certificate_rejected)
    is Failure.Http -> if (failure.code == HTTP_TOO_MANY_REQUESTS && failure.reason == null) {
        uiText(R.string.login_rate_limited)
    } else {
        failure.text
    }
    else -> failure.text
}

private const val HTTP_TOO_MANY_REQUESTS = 429

internal val AuthResource.message: Int
    get() = when (this) {
        AuthResource.API -> R.string.auth_refused_api
        AuthResource.REVIEW -> R.string.auth_refused_review
        AuthResource.FEED -> R.string.auth_refused_feed
        AuthResource.SNAPSHOT -> R.string.auth_refused_snapshot
        AuthResource.PLAYBACK -> R.string.auth_refused_playback
        AuthResource.COMMAND -> R.string.auth_refused_command
    }
