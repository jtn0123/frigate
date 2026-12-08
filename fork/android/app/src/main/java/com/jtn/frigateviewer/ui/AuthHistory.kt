package com.jtn.frigateviewer.ui

import android.content.res.Resources
import androidx.annotation.StringRes
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.tunnel.TunnelLog
import com.jtn.frigateviewer.tunnel.redact
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Plain wording shown on screen for a raw sign-in history [code]; the raw code stays in the copied report. */
internal fun authEventText(code: String): UiText = uiText(authEventRes(code))

/** Plain-text sign-in history report for Copy, preserving the raw diagnostic codes and redacting any sensitive patterns. */
internal fun authHistoryReport(
    entries: List<TunnelLog.Entry>,
    about: List<String>,
    resources: Resources,
    now: Long = System.currentTimeMillis(),
): String = redact(
    buildString {
        val headerTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        appendLine("Frigate sign-in history, ${headerTime.format(Date(now))}")
        about.forEach(::appendLine)
        appendLine()
        val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
        entries.forEach {
            val label = authEventText(it.text).resolve(resources)
            appendLine("${clock.format(Date(it.at))}  $label (${it.reportText})")
        }
    },
)

@StringRes
private fun authEventRes(code: String): Int {
    EXACT_AUTH_EVENTS[code]?.let { return it }
    val parts = code.split(' ')
    return when {
        parts.size == 2 -> PROFILE_RESULT_EVENTS[parts[0]] ?: R.string.auth_hist_other
        parts.size == 3 && parts[0] == "PROFILE" -> profileHttpRes(parts[1])
        parts.size == 3 && parts[0] in AUTH_RESOURCES -> CHECK_TRIGGER_EVENTS[parts[1]] ?: R.string.auth_hist_transition_checking
        else -> R.string.auth_hist_other
    }
}

@StringRes
private fun profileHttpRes(status: String): Int = when {
    status == "200" -> R.string.auth_hist_profile_ok
    status == "401" -> R.string.auth_hist_profile_http_refused
    status == "403" -> R.string.auth_hist_profile_denied
    status == "429" -> R.string.auth_hist_profile_rate_limited
    status == "NO_VALID_RESPONSE" -> R.string.auth_hist_profile_no_valid_response
    status == "PENDING" -> R.string.auth_hist_profile_pending
    status.toIntOrNull() in 500..599 -> R.string.auth_hist_profile_server_error
    else -> R.string.auth_hist_profile_unexpected
}

private val AUTH_RESOURCES = setOf("API", "REVIEW", "FEED", "SNAPSHOT", "PLAYBACK", "COMMAND")

private val EXACT_AUTH_EVENTS = mapOf(
    "COLD_START" to R.string.auth_hist_cold_start,
    "FIRST_FOREGROUND" to R.string.auth_hist_first_foreground,
    "WARM_START" to R.string.auth_hist_warm_start,
    "READ_READY" to R.string.auth_hist_read_ready,
    "READ_TEMPORARY" to R.string.auth_hist_read_temporary,
    "READ_UNREADABLE" to R.string.auth_hist_read_unreadable,
    "SIGNED_IN" to R.string.auth_hist_signed_in,
    "SIGNED_OUT_NONE" to R.string.auth_hist_signed_out,
    "SIGNED_OUT_EXPIRED" to R.string.auth_hist_signed_out_expired,
    "SIGNED_OUT_SERVER_ENDED" to R.string.auth_hist_signed_out_server_ended,
    "SIGNED_OUT_UNREADABLE" to R.string.auth_hist_signed_out_unreadable,
    "SIGNED_OUT_CERTIFICATE_CHANGED" to R.string.auth_hist_signed_out_cert_changed,
    "SIGNED_OUT_CERTIFICATE_UNTRUSTED" to R.string.auth_hist_signed_out_cert_untrusted,
    "SIGNED_OUT_TUNNEL_REIMPORT" to R.string.auth_hist_signed_out_tunnel_reimport,
    "RENEWAL_READY" to R.string.auth_hist_renewal_ready,
    "RENEWAL_TEMPORARY" to R.string.auth_hist_renewal_temporary,
    "RENEWAL_UNREADABLE" to R.string.auth_hist_renewal_unreadable,
    "KEY_RESET_FAILED" to R.string.auth_hist_key_reset_failed,
    "SAVE_FAILED" to R.string.auth_hist_save_failed,
    "CLEAR_RETRY" to R.string.auth_hist_clear_retry,
    "TRANSITION_READY" to R.string.auth_hist_transition_ready,
    "TRANSITION_CHECKING" to R.string.auth_hist_transition_checking,
    "TRANSITION_VERIFYING" to R.string.auth_hist_transition_verifying,
    "TRANSITION_RECONNECT" to R.string.auth_hist_transition_reconnect,
    "TRANSITION_REFUSED" to R.string.auth_hist_transition_refused,
    "TRANSITION_STORAGE_RETRY" to R.string.auth_hist_transition_storage_retry,
    "KEEP_ALIVE_WRONG_ACCOUNT" to R.string.auth_hist_keep_alive_wrong_account,
    "KEEP_ALIVE_ANONYMOUS" to R.string.auth_hist_keep_alive_anonymous,
)

private val PROFILE_RESULT_EVENTS = mapOf(
    "PROFILE_VALID" to R.string.auth_hist_profile_valid,
    "PROFILE_REFUSED" to R.string.auth_hist_profile_refused,
    "PROFILE_UNTRUSTED_REFUSAL" to R.string.auth_hist_profile_untrusted_refusal,
    "PROFILE_ANONYMOUS" to R.string.auth_hist_profile_anonymous,
    "PROFILE_UNREACHED" to R.string.auth_hist_profile_unreached,
    "PROFILE_STALE" to R.string.auth_hist_profile_stale,
    "PROFILE_WRONG_ACCOUNT" to R.string.auth_hist_profile_wrong_account,
    "PROFILE_CERT_CHANGED" to R.string.auth_hist_profile_cert_changed,
    "PROFILE_CERT_UNTRUSTED" to R.string.auth_hist_profile_cert_untrusted,
)

private val CHECK_TRIGGER_EVENTS = mapOf(
    "401" to R.string.auth_hist_check_refusal,
    "4401" to R.string.auth_hist_check_refusal,
    "FOREGROUND" to R.string.auth_hist_check_foreground,
    "BACKOFF" to R.string.auth_hist_check_retry,
    "ROUTE" to R.string.auth_hist_check_route,
    "ALERT" to R.string.auth_hist_check_alert,
    "RETRY" to R.string.auth_hist_check_retry,
)
