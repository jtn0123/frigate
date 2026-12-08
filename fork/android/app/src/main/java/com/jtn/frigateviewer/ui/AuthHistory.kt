package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.tunnel.TunnelLog
import com.jtn.frigateviewer.tunnel.redact
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Plain wording shown on screen for a raw sign-in history [code]; the raw code stays in the copied report. */
internal fun authEventText(code: String): String {
    EXACT_AUTH_EVENTS[code]?.let { return it }
    val parts = code.split(' ')
    return when {
        parts.size == 2 -> PROFILE_RESULT_EVENTS[parts[0]] ?: FALLBACK_EVENT
        parts.size == 3 && parts[0] == "PROFILE" -> profileHttpText(parts[1])
        parts.size == 3 && parts[0] in AUTH_RESOURCES -> CHECK_TRIGGER_EVENTS[parts[1]] ?: "Checking sign-in"
        else -> FALLBACK_EVENT
    }
}

/** Plain-text sign-in history report for Copy, preserving the raw diagnostic codes and redacting any sensitive patterns. */
internal fun authHistoryReport(
    entries: List<TunnelLog.Entry>,
    about: List<String>,
    now: Long = System.currentTimeMillis(),
): String = redact(
    buildString {
        val headerTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        appendLine("Frigate sign-in history, ${headerTime.format(Date(now))}")
        about.forEach(::appendLine)
        appendLine()
        val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
        entries.forEach { appendLine("${clock.format(Date(it.at))}  ${it.reportText}") }
    },
)

private fun profileHttpText(status: String): String = when (status) {
    "200" -> "Session check answered"
    "401" -> "Session check refused"
    "403" -> "Session check denied"
    "NO_VALID_RESPONSE" -> "Session check did not reach server"
    "PENDING" -> "Checking session"
    else -> "Session check returned a server error"
}

private const val FALLBACK_EVENT = "Session event"

private val AUTH_RESOURCES = setOf("API", "REVIEW", "FEED", "SNAPSHOT", "PLAYBACK", "COMMAND")

private val EXACT_AUTH_EVENTS = mapOf(
    "COLD_START" to "App started",
    "FIRST_FOREGROUND" to "App opened",
    "WARM_START" to "Returned to app",
    "READ_READY" to "Saved sign-in loaded",
    "READ_TEMPORARY" to "Saved sign-in temporarily unavailable",
    "READ_UNREADABLE" to "Saved sign-in could not be read",
    "SIGNED_IN" to "Signed in",
    "SIGNED_OUT_NONE" to "Signed out",
    "SIGNED_OUT_EXPIRED" to "Signed out: session expired",
    "SIGNED_OUT_SERVER_ENDED" to "Signed out: server ended session",
    "SIGNED_OUT_UNREADABLE" to "Signed out: saved sign-in could not be read",
    "SIGNED_OUT_CERTIFICATE_CHANGED" to "Signed out: server certificate changed",
    "SIGNED_OUT_CERTIFICATE_UNTRUSTED" to "Signed out: server certificate not trusted",
    "SIGNED_OUT_TUNNEL_REIMPORT" to "Signed out: saved sign-in could not be read",
    "RENEWAL_READY" to "Session renewed",
    "RENEWAL_TEMPORARY" to "Session renewal will retry",
    "RENEWAL_UNREADABLE" to "Could not save renewed session",
    "KEY_RESET_FAILED" to "Could not reset saved sign-in key",
    "SAVE_FAILED" to "Could not save sign-in",
    "CLEAR_RETRY" to "Retrying sign-out cleanup",
    "TRANSITION_READY" to "Session ready",
    "TRANSITION_CHECKING" to "Checking sign-in",
    "TRANSITION_VERIFYING" to "Verifying sign-in",
    "TRANSITION_RECONNECT" to "Waiting to reconnect",
    "TRANSITION_REFUSED" to "Server refused sign-in",
    "TRANSITION_STORAGE_RETRY" to "Waiting for saved sign-in",
    "KEEP_ALIVE_WRONG_ACCOUNT" to "Session check matched a different account",
    "KEEP_ALIVE_ANONYMOUS" to "Session check returned guest access",
)

private val PROFILE_RESULT_EVENTS = mapOf(
    "PROFILE_VALID" to "Sign-in confirmed",
    "PROFILE_REFUSED" to "Server ended sign-in",
    "PROFILE_UNTRUSTED_REFUSAL" to "Refusal needs confirmation",
    "PROFILE_ANONYMOUS" to "Server returned guest access",
    "PROFILE_UNREACHED" to "Could not reach server to check sign-in",
    "PROFILE_STALE" to "Sign-in check superseded",
    "PROFILE_WRONG_ACCOUNT" to "Server returned a different account",
    "PROFILE_CERT_CHANGED" to "Server certificate changed",
    "PROFILE_CERT_UNTRUSTED" to "Server certificate not trusted",
)

private val CHECK_TRIGGER_EVENTS = mapOf(
    "401" to "Checking sign-in after server refusal",
    "4401" to "Checking sign-in after server refusal",
    "FOREGROUND" to "Rechecking sign-in after returning to app",
    "BACKOFF" to "Retrying sign-in check",
    "ROUTE" to "Rechecking sign-in after network change",
    "ALERT" to "Checking sign-in from alert",
    "RETRY" to "Retrying sign-in check",
)
