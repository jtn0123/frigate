package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.HealthHistory
import com.jtn.frigateviewer.data.HealthHistoryRange
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerHealth
import com.jtn.frigateviewer.data.VerdictStatus
import com.jtn.frigateviewer.data.healthHistory
import com.jtn.frigateviewer.data.restart
import java.io.IOException
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** State of an admin-initiated Frigate restart on Server health. */
sealed interface RestartState {
    data object Idle : RestartState
    data object Sending : RestartState
    data class Restarting(val uncertainReply: Boolean = false) : RestartState
    data object TimedOut : RestartState
    data object DidNotRestart : RestartState
    data class Failed(val message: UiText) : RestartState
}

/**
 * Fetches `/api/fork/app/health/history` on a slow cadence (once on open, on range change,
 * on pull to refresh, and at most every 5 minutes otherwise) while Server health is visible.
 * Failures degrade silently without affecting the main verdict or health poll.
 */
class HealthHistoryHolder(
    private val scope: CoroutineScope,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private data class CachedEntry(val history: HealthHistory, val fetchedAtMs: Long)

    var range by mutableStateOf(HealthHistoryRange.TWENTY_FOUR_HOURS)
        private set

    var history by mutableStateOf<HealthHistory?>(null)
        private set

    /** True while fetching a newly selected uncached range, so existing sparklines stay dimmed in place. */
    var loadingRange by mutableStateOf(false)
        private set

    private val cache = mutableMapOf<HealthHistoryRange, CachedEntry>()
    private val lastAttemptMs = mutableMapOf<HealthHistoryRange, Long>()
    private var activeFetch: Job? = null
    private var activeRange: HealthHistoryRange? = null

    /** Switches to [newRange], keeping previous sparklines visible while an uncached range loads. */
    fun selectRange(newRange: HealthHistoryRange, api: FrigateApi): Job? {
        range = newRange
        val cached = cache[newRange]
        if (cached != null) {
            history = cached.history
            loadingRange = false
            val fresh = (nowMillis() - cached.fetchedAtMs) < HISTORY_REFRESH_MS
            return if (fresh) null else fetch(api, newRange, force = false, markLoading = false)
        }
        return fetch(api, newRange, force = false, markLoading = history != null)
    }

    /** Polls history at most every [HISTORY_REFRESH_MS] while Server health is visible. */
    suspend fun follow(api: FrigateApi) {
        val job = scope.launch {
            while (true) {
                val target = range
                val elapsed = lastAttemptMs[target]?.let { nowMillis() - it }
                if (elapsed == null || elapsed >= HISTORY_REFRESH_MS) {
                    fetch(api, target, force = false, markLoading = false).join()
                }
                val nextWait = lastAttemptMs[range]
                    ?.let { HISTORY_REFRESH_MS - (nowMillis() - it) }
                    ?: HISTORY_REFRESH_MS
                delay(nextWait.coerceIn(MIN_LOOP_WAIT_MS, HISTORY_REFRESH_MS))
            }
        }
        try {
            job.join()
        } finally {
            job.cancel()
        }
    }

    /** Forces a refresh of the currently selected range, for pull to refresh. */
    fun refreshNow(api: FrigateApi): Job {
        lastAttemptMs.remove(range)
        return fetch(api, range, force = true, markLoading = false)
    }

    /** Clears cached series and selected range, for a new session. */
    fun reset() {
        activeFetch?.cancel()
        activeFetch = null
        activeRange = null
        cache.clear()
        lastAttemptMs.clear()
        range = HealthHistoryRange.TWENTY_FOUR_HOURS
        history = null
        loadingRange = false
    }

    private fun fetch(api: FrigateApi, target: HealthHistoryRange, force: Boolean, markLoading: Boolean): Job {
        if (!force && activeRange == target) {
            activeFetch?.takeIf { it.isActive }?.let { return it }
        }
        activeFetch?.cancel()
        loadingRange = markLoading
        val job = scope.launch(start = CoroutineStart.LAZY) {
            lastAttemptMs[target] = nowMillis()
            val loaded = try {
                api.healthHistory(target)
            } catch (_: IOException) {
                null
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (activeFetch !== coroutineContext[Job]) return@launch
            activeFetch = null
            activeRange = null
            loadingRange = false
            if (loaded != null) {
                cache[target] = CachedEntry(loaded, nowMillis())
                if (range == target) {
                    history = loaded
                }
            } else if (range == target) {
                // Never leave another range's sparklines displayed under a failed selection.
                history?.range?.let { range = it }
            }
        }
        activeFetch = job
        activeRange = target
        job.start()
        return job
    }

    companion object {
        const val HISTORY_REFRESH_MS = 5 * 60 * 1_000L
        private const val MIN_LOOP_WAIT_MS = 1_000L
    }
}

/**
 * Coordinates admin-initiated `POST /api/restart` on Server health with no auto-retry.
 * Transitions to [RestartState.Restarting] on acceptance or a lost transport reply during
 * shutdown, bounds the wait to 3 minutes, detects when Frigate never restarted, and requires
 * evidence of a new process before clearing.
 */
class HealthRestartHolder(
    private val scope: CoroutineScope,
    private val onSessionLost: (UiText?) -> Unit,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    var state by mutableStateOf<RestartState>(RestartState.Idle)
        private set

    private var activeJob: Job? = null
    private var timeoutJob: Job? = null
    private var uptimeBeforeRestart: Long? = null
    private var postStartedAtMs: Long? = null
    private var acceptedAtMs: Long? = null
    private var sawFailedPoll = false
    private var sawSameProcess = false

    /** Sends one `POST /api/restart` request. Ignored while a restart is already active. */
    fun restart(api: FrigateApi, currentUptimeSeconds: Long?): Job? {
        if (state is RestartState.Sending || state is RestartState.Restarting) return null
        timeoutJob?.cancel()
        timeoutJob = null
        uptimeBeforeRestart = currentUptimeSeconds
        postStartedAtMs = nowMillis()
        acceptedAtMs = null
        sawFailedPoll = false
        sawSameProcess = false
        state = RestartState.Sending
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = loadRemote(onSessionLost) { api.restart() }
            if (activeJob !== coroutineContext[Job]) return@launch
            activeJob = null
            when (result) {
                is Remote.Ready -> enterRestarting(uncertainReply = false)
                is Remote.Failed -> if (result.failure.isTransportDrop()) {
                    enterRestarting(uncertainReply = true)
                } else {
                    state = RestartState.Failed(result.text)
                }
                Remote.Loading -> state = RestartState.Idle
            }
        }
        activeJob = job
        job.start()
        return job
    }

    /** Records a failed health poll while restarting, evidencing that the old server went down. */
    fun onHealthPollFailed() {
        if (state is RestartState.Restarting) {
            sawFailedPoll = true
        }
    }

    /** Updates restart state when a live health summary arrives. */
    fun onHealthUpdated(summary: ServerHealth) {
        if (state is RestartState.Failed || state is RestartState.TimedOut) {
            state = RestartState.Idle
            return
        }
        val started = postStartedAtMs?.takeIf { state is RestartState.Restarting } ?: return

        val now = nowMillis()
        val elapsedSincePostSec = ((now - started) / MILLIS_PER_SECOND).coerceAtLeast(0L)
        val elapsedSinceAcceptMs = (now - (acceptedAtMs ?: started)).coerceAtLeast(0L)
        if (!sawFailedPoll && elapsedSinceAcceptMs < RETURN_GRACE_MS) return

        val sameGrowing = isSameGrowingProcess(summary.service.uptimeSeconds, elapsedSincePostSec)
        if (isConfirmedNewProcess(summary, elapsedSincePostSec, sameGrowing)) {
            clearTracking(RestartState.Idle)
        } else if (sameGrowing) {
            sawSameProcess = true
            if (elapsedSinceAcceptMs >= DID_NOT_RESTART_GRACE_MS) {
                clearTracking(RestartState.DidNotRestart)
            }
        }
    }

    private fun isSameGrowingProcess(uptime: Long?, elapsedSincePostSec: Long): Boolean {
        val prior = uptimeBeforeRestart
        return prior != null && uptime != null && uptime >= prior && uptime >= elapsedSincePostSec
    }

    private fun isConfirmedNewProcess(summary: ServerHealth, elapsedSincePostSec: Long, sameGrowing: Boolean): Boolean {
        val uptime = summary.service.uptimeSeconds
        val prior = uptimeBeforeRestart
        return (uptime != null && uptime < elapsedSincePostSec) ||
            (prior != null && uptime != null && uptime < prior) ||
            (summary.verdict.status == VerdictStatus.STARTING && !sameGrowing)
    }

    /** Clears transient error/status banners when leaving the screen. */
    fun clearTransient() {
        if (state is RestartState.Failed || state is RestartState.TimedOut || state is RestartState.DidNotRestart) {
            state = RestartState.Idle
        }
    }

    fun reset() {
        activeJob?.cancel()
        activeJob = null
        clearTracking(RestartState.Idle)
    }

    private fun enterRestarting(uncertainReply: Boolean) {
        acceptedAtMs = nowMillis()
        state = RestartState.Restarting(uncertainReply = uncertainReply)
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(RESTART_TIMEOUT_MS)
            if (state is RestartState.Restarting) {
                val next = if (sawSameProcess) RestartState.DidNotRestart else RestartState.TimedOut
                clearTracking(next)
            }
        }
    }

    private fun clearTracking(next: RestartState) {
        timeoutJob?.cancel()
        timeoutJob = null
        uptimeBeforeRestart = null
        postStartedAtMs = null
        acceptedAtMs = null
        sawFailedPoll = false
        sawSameProcess = false
        state = next
    }

    private fun Failure.isTransportDrop(): Boolean =
        this == Failure.Offline ||
            this == Failure.Timeout ||
            this == Failure.Other ||
            (this is Failure.Http && code in GATEWAY_RESTART_CODES)

    companion object {
        const val RETURN_GRACE_MS = 6_000L
        const val DID_NOT_RESTART_GRACE_MS = 45_000L
        const val RESTART_TIMEOUT_MS = 3 * 60 * 1_000L
        private const val MILLIS_PER_SECOND = 1_000L
        private val GATEWAY_RESTART_CODES = setOf(502, 503, 504)
    }
}

/** Milliseconds until [status] crosses [HEALTH_FRESH_MAX_AGE_MS], or 0 when stale, cached, or missing. */
internal fun healthRefreshWaitMs(status: RefreshStatus, nowMillis: Long = System.currentTimeMillis()): Long {
    val updated = status.updatedAt ?: return 0L
    if (status.cachedAt != null) return 0L
    return (HEALTH_FRESH_MAX_AGE_MS - (nowMillis - updated)).coerceAtLeast(0L)
}

/**
 * Short verdict line for the Settings Server health row, falling back to the neutral fixed
 * description when nothing is cached, the latest check failed, or the summary is stale.
 */
internal fun settingsHealthSummaryText(
    health: Remote<ServerHealth>,
    cachedAt: Long? = null,
    updatedAt: Long? = null,
    nowMillis: Long = System.currentTimeMillis(),
): UiText {
    val stale = updatedAt != null && (nowMillis - updatedAt) > HEALTH_FRESH_MAX_AGE_MS
    val summary = (health as? Remote.Ready)?.value?.takeIf { cachedAt == null && !stale }
        ?: return uiText(R.string.set_server_health_detail)
    val verdict = summary.verdict
    return when (verdict.status) {
        VerdictStatus.OK -> uiText(
            if (summary.partialOk) R.string.health_verdict_partial_ok else R.string.health_verdict_ok,
        )
        VerdictStatus.STARTING -> uiText(R.string.health_verdict_starting)
        VerdictStatus.UNKNOWN -> uiText(R.string.health_verdict_unknown)
        VerdictStatus.PROBLEM -> if (verdict.problemCount > 0 && verdict.warningCount > 0) {
            uiText(
                R.string.health_verdict_problems_and_warnings,
                uiPlural(R.plurals.health_verdict_problems, verdict.problemCount),
                uiPlural(R.plurals.health_settings_warnings, verdict.warningCount),
            )
        } else {
            uiPlural(R.plurals.health_verdict_problems, verdict.problemCount.coerceAtLeast(1))
        }
        VerdictStatus.WARNING -> uiPlural(R.plurals.health_settings_warnings, verdict.warningCount.coerceAtLeast(1))
    }
}

/** Quiet camera-detail notice shown only when a fresh summary flags a problem or warning for this camera. */
internal data class CameraHealthNotice(
    val status: CameraHealthStatus,
    val text: UiText,
)

internal fun cameraHealthNotice(
    health: Remote<ServerHealth>,
    cameraName: String,
    cachedAt: Long? = null,
    updatedAt: Long? = null,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): CameraHealthNotice? {
    val fresh = cachedAt == null && updatedAt != null && (nowMillis - updatedAt) <= HEALTH_FRESH_MAX_AGE_MS
    return (health as? Remote.Ready)?.value
        ?.takeIf { fresh }
        ?.cameras
        ?.firstOrNull { it.name == cameraName }
        ?.takeIf { it.status == CameraHealthStatus.PROBLEM || it.status == CameraHealthStatus.WARNING }
        ?.let { CameraHealthNotice(it.status, cameraSummaryLine(it, nowMillis, zone)) }
}

/**
 * Extracts a safe display host name from [baseUrl], never returning embedded credentials,
 * query strings, or paths.
 */
internal fun serverDisplayHost(baseUrl: String): String {
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) return ""
    val withScheme = if ("://" in trimmed) {
        trimmed.substringBefore("://").lowercase(Locale.ROOT) + "://" + trimmed.substringAfter("://")
    } else {
        "http://$trimmed"
    }
    return withScheme.toHttpUrlOrNull()?.host.orEmpty()
}

/**
 * Builds `<server base URL>/system#health` for opening Frigate's web System Health tab in
 * the browser, stripping any embedded username, password, query parameters, or old fragment.
 */
internal fun systemPageUrl(baseUrl: String): String? {
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) return null
    val withScheme = if ("://" in trimmed) {
        trimmed.substringBefore("://").lowercase(Locale.ROOT) + "://" + trimmed.substringAfter("://")
    } else {
        "http://$trimmed"
    }
    val parsed = withScheme.toHttpUrlOrNull() ?: return null
    val baseSegments = parsed.pathSegments.filter { it.isNotEmpty() }
    val builder = parsed.newBuilder()
        .username("")
        .password("")
        .encodedPath("/")
        .query(null)
        .fragment(null)
    baseSegments.forEach { builder.addPathSegment(it) }
    builder.addPathSegment("system").fragment("health")
    return builder.build().toString()
}

@Composable
internal fun RestartStatusBanner(state: RestartState, modifier: Modifier = Modifier) {
    val title: String
    val detail: String
    val showProgress: Boolean
    when (state) {
        is RestartState.Restarting -> {
            title = stringResource(R.string.health_restarting_title)
            detail = stringResource(
                if (state.uncertainReply) R.string.health_restarting_uncertain_detail else R.string.health_restarting_detail,
            )
            showProgress = true
        }
        RestartState.TimedOut -> {
            title = stringResource(R.string.health_restart_timed_out_title)
            detail = stringResource(R.string.health_restart_timed_out_detail)
            showProgress = false
        }
        RestartState.DidNotRestart -> {
            title = stringResource(R.string.health_restart_did_not_restart_title)
            detail = stringResource(R.string.health_restart_did_not_restart_detail)
            showProgress = false
        }
        else -> return
    }

    Row(
        modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 16.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Palette.Surface)
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (showProgress) {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                strokeWidth = 2.5.dp,
                color = Palette.AccentText,
            )
        } else {
            Icon(
                Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = healthWarnColor(),
                modifier = Modifier.size(22.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = Palette.TextPrimary)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        }
    }
}

@Composable
internal fun HealthActionsSection(
    canAdmin: Boolean,
    serverHost: String,
    hasSystemPage: Boolean,
    restartState: RestartState,
    sessionKey: Any,
    onShareReport: () -> Unit,
    onOpenSystemPage: () -> Unit,
    onRestart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmRestart by rememberSaveable(sessionKey) { mutableStateOf(false) }
    LaunchedEffect(canAdmin) {
        if (!canAdmin) confirmRestart = false
    }

    Column(modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp)) {
        Group(stringResource(R.string.health_actions_section)) {
            HealthActionRow(
                icon = Icons.Outlined.Share,
                title = stringResource(R.string.health_share_report),
                detail = stringResource(R.string.health_share_report_detail),
                onClick = onShareReport,
            )
            if (canAdmin) {
                if (hasSystemPage) {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Palette.Outline)
                    HealthActionRow(
                        icon = Icons.AutoMirrored.Outlined.OpenInNew,
                        title = stringResource(R.string.health_open_system_page),
                        detail = stringResource(R.string.health_open_system_page_detail),
                        onClick = onOpenSystemPage,
                    )
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Palette.Outline)
                val busy = restartState is RestartState.Sending || restartState is RestartState.Restarting
                val restartDetail = when (restartState) {
                    RestartState.Sending -> stringResource(R.string.health_restart_sending)
                    is RestartState.Restarting -> stringResource(R.string.health_restarting_title)
                    RestartState.TimedOut -> stringResource(R.string.health_restart_timed_out_title)
                    RestartState.DidNotRestart -> stringResource(R.string.health_restart_did_not_restart_title)
                    is RestartState.Failed -> stringResource(R.string.health_restart_failed, restartState.message.resolve())
                    RestartState.Idle -> stringResource(R.string.health_restart_frigate_detail)
                }
                val detailColor = when (restartState) {
                    is RestartState.Failed -> healthProblemColor()
                    RestartState.TimedOut, RestartState.DidNotRestart -> healthWarnColor()
                    else -> Palette.TextSecondary
                }
                HealthActionRow(
                    icon = Icons.Outlined.RestartAlt,
                    title = stringResource(R.string.health_restart_frigate),
                    detail = restartDetail,
                    tint = if (busy) Palette.TextSecondary else Palette.Alert,
                    titleColor = if (busy) Palette.TextSecondary else Palette.Alert,
                    detailColor = detailColor,
                    enabled = !busy,
                    onClick = { confirmRestart = true },
                )
            }
        }
    }

    if (confirmRestart && canAdmin) {
        val displayServer = serverHost.ifBlank { stringResource(R.string.health_server_fallback_name) }
        LockAwareAlertDialog(
            onDismissRequest = { confirmRestart = false },
            title = { Text(stringResource(R.string.health_restart_confirm_title)) },
            text = { Text(stringResource(R.string.health_restart_confirm_body, displayServer)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRestart = false
                        onRestart()
                    },
                ) {
                    Text(stringResource(R.string.health_restart_confirm_action), color = Palette.Alert)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestart = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun HealthActionRow(
    icon: ImageVector,
    title: String,
    detail: String,
    onClick: () -> Unit,
    tint: Color = Palette.TextSecondary,
    titleColor: Color = Palette.TextPrimary,
    detailColor: Color = Palette.TextSecondary,
    enabled: Boolean = true,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {}
            .heightIn(min = 64.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = titleColor)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = detailColor)
        }
        if (enabled) {
            Icon(
                Icons.Outlined.ChevronRight,
                contentDescription = null,
                tint = Palette.TextSecondary.copy(alpha = ACTION_CHEVRON_ALPHA),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** Max age for showing a cached health verdict on passive entry points (Settings, Camera detail). */
internal const val HEALTH_FRESH_MAX_AGE_MS = 2 * 60 * 1_000L
private const val ACTION_CHEVRON_ALPHA = 0.42f
