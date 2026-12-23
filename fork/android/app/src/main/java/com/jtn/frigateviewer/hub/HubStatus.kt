package com.jtn.frigateviewer.hub

import com.jtn.frigateviewer.AppContainer
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.StorageState
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.data.reviews
import com.jtn.frigateviewer.ui.UiText
import com.jtn.frigateviewer.ui.text
import com.jtn.frigateviewer.ui.timePatterns
import com.jtn.frigateviewer.ui.title
import com.jtn.frigateviewer.ui.uiText
import com.jtn.frigateviewer.widget.MAX_BADGE
import com.jtn.frigateviewer.widget.UPDATE_TIMEOUT_MS
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The one line the Hub shows for Frigate. */
internal data class HubStatus(val level: Level, val text: UiText) {
    /** How the Hub colors the line, by its lowercase name. */
    enum class Level { OK, PROBLEM, UNKNOWN }
}

/**
 * The alerts of the last 24 hours, asked from the server now with the saved sign-in. Like the
 * widget it never starts the tunnel, only uses one that is up, and with Require unlock on it
 * asks nothing and says nothing about what was seen.
 */
internal suspend fun AppContainer.hubStatus(hours24: Boolean, timeoutMs: Long = UPDATE_TIMEOUT_MS): HubStatus {
    val saved = settingsStore.settings.first()
    return when {
        saved.storage == StorageState.TEMPORARY -> unknown(R.string.widget_awaiting_storage)
        !saved.canResume -> unknown(R.string.widget_sign_in)
        saved.appLock -> unknown(R.string.hub_locked)
        else -> when (val alerts = alerts(saved, timeoutMs)) {
            is Remote.Ready -> HubStatus(HubStatus.Level.OK, alertsLine(alerts.value, saved.trackReviews, hours24))
            is Remote.Failed -> failed(alerts.failure, tunnelOn = settingsStore.tunnel.first()?.enabled == true)
            Remote.Loading -> failed(Failure.Timeout, tunnelOn = false)
        }
    }
}

/** The Hub waits for the reply, so the request has an overall limit; a renewed token is saved before this returns. */
private suspend fun AppContainer.alerts(saved: ServerSettings, timeoutMs: Long): Remote<List<ReviewItem>> = coroutineScope {
    val renewals = this
    withTimeoutOrNull(timeoutMs) {
        remote { checkNotNull(resumeSession(saved, renewals)).api.alerts(saved.trackReviews) }
    } ?: Remote.Failed(Failure.Timeout)
}

/** Those left to review, or every one when reviews are not tracked; one more than [MAX_BADGE] tells there are more. */
private suspend fun FrigateApi.alerts(trackReviews: Boolean): List<ReviewItem> {
    val alerts = reviews(Severity.ALERT, limit = MAX_BADGE + 1, reviewed = if (trackReviews) false else null)
    return if (trackReviews) alerts.filterNot { it.reviewed } else alerts
}

/** "2 alerts to review · Person 4:12 PM", with the newest of [alerts]. */
internal fun alertsLine(
    alerts: List<ReviewItem>,
    trackReviews: Boolean,
    hours24: Boolean,
    zone: ZoneId = ZoneId.systemDefault(),
): UiText {
    val newest = alerts.maxByOrNull { it.startTime }
        ?: return uiText(if (trackReviews) R.string.hub_no_alerts_to_review else R.string.hub_no_alerts_in_a_day)
    val number = if (alerts.size > MAX_BADGE) uiText(R.string.widget_badge_more, MAX_BADGE) else alerts.size.toString()
    val counted = UiText.Plural(
        if (trackReviews) R.plurals.hub_alerts_to_review else R.plurals.hub_alerts_in_a_day,
        alerts.size,
        listOf(number),
    )
    val time = Instant.ofEpochSecond(newest.startTime.toLong()).atZone(zone).format(timePatterns(hours24).time)
    return uiText(R.string.hub_alerts_newest, counted, newest.title(), time)
}

/** With a tunnel set up, a server that cannot be reached most likely means the phone is away from home. */
internal fun failed(failure: Failure, tunnelOn: Boolean): HubStatus = when (failure) {
    Failure.SessionExpired -> unknown(R.string.widget_sign_in)
    Failure.Offline, Failure.Timeout, Failure.ServerNotFound ->
        if (tunnelOn) unknown(R.string.hub_open_to_connect) else HubStatus(HubStatus.Level.PROBLEM, failure.text)
    else -> HubStatus(HubStatus.Level.PROBLEM, failure.text)
}

private fun unknown(text: Int) = HubStatus(HubStatus.Level.UNKNOWN, uiText(text))
