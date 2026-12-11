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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
    data object Restarting : RestartState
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

    /** True once any range in this session returned a usable series, keeping the switch visible. */
    var hasUsableHistory by mutableStateOf(false)
        private set

    private val cache = mutableMapOf<HealthHistoryRange, CachedEntry>()
    private val lastAttemptMs = mutableMapOf<HealthHistoryRange, Long>()
    private var activeFetch: Job? = null
    private var activeRange: HealthHistoryRange? = null

    /** Switches to [newRange], showing cached data immediately and fetching if stale or missing. */
    fun selectRange(newRange: HealthHistoryRange, api: FrigateApi): Job? {
        range = newRange
        val cached = cache[newRange]
        history = cached?.history
        val fresh = cached != null && (nowMillis() - cached.fetchedAtMs) < HISTORY_REFRESH_MS
        return if (fresh) null else fetch(api, newRange, force = false)
    }

    /** Polls history at most every [HISTORY_REFRESH_MS] while Server health is visible. */
    suspend fun follow(api: FrigateApi) {
        val job = scope.launch {
            while (true) {
                val target = range
                val elapsed = lastAttemptMs[target]?.let { nowMillis() - it }
                if (elapsed == null || elapsed >= HISTORY_REFRESH_MS) {
                    fetch(api, target, force = false).join()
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
        return fetch(api, range, force = true)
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
        hasUsableHistory = false
    }

    private fun fetch(api: FrigateApi, target: HealthHistoryRange, force: Boolean): Job {
        if (!force && activeRange == target) {
            activeFetch?.takeIf { it.isActive }?.let { return it }
        }
        activeFetch?.cancel()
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
            if (loaded != null) {
                cache[target] = CachedEntry(loaded, nowMillis())
                if (loaded.hasAnySparkline(loaded.detectorInferenceMs.keys)) {
                    hasUsableHistory = true
                }
                if (range == target) {
                    history = loaded
                }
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
 * Moves to [RestartState.Restarting] on acceptance and clears once the server returns.
 */
class HealthRestartHolder(
    private val scope: CoroutineScope,
    private val onSessionLost: (UiText?) -> Unit,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    var state by mutableStateOf<RestartState>(RestartState.Idle)
        private set

    private var activeJob: Job? = null
    private var uptimeBeforeRestart: Long? = null
    private var restartedAtMs: Long? = null

    /** Sends one `POST /api/restart` request. Ignored while a restart is already active. */
    fun restart(api: FrigateApi, currentUptimeSeconds: Long?): Job? {
        if (state is RestartState.Sending || state is RestartState.Restarting) return null
        state = RestartState.Sending
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = loadRemote(onSessionLost) { api.restart() }
            if (activeJob !== coroutineContext[Job]) return@launch
            activeJob = null
            state = when (result) {
                is Remote.Ready -> {
                    uptimeBeforeRestart = currentUptimeSeconds
                    restartedAtMs = nowMillis()
                    RestartState.Restarting
                }
                is Remote.Failed -> RestartState.Failed(result.text)
                Remote.Loading -> RestartState.Idle
            }
        }
        activeJob = job
        job.start()
        return job
    }

    /** Clears [RestartState.Restarting] once a post-restart health poll confirms Frigate is coming back. */
    fun onHealthUpdated(summary: ServerHealth) {
        val startedAt = restartedAtMs ?: return
        if (state != RestartState.Restarting) return
        val now = nowMillis()
        val uptimeReset = uptimeBeforeRestart != null &&
            summary.service.uptimeSeconds != null &&
            summary.service.uptimeSeconds < uptimeBeforeRestart!!
        val returned = summary.verdict.status == VerdictStatus.STARTING ||
            uptimeReset ||
            (now - startedAt) >= RESTART_SETTLE_TIMEOUT_MS
        if (returned) {
            state = RestartState.Idle
            uptimeBeforeRestart = null
            restartedAtMs = null
        }
    }

    fun reset() {
        activeJob?.cancel()
        activeJob = null
        uptimeBeforeRestart = null
        restartedAtMs = null
        state = RestartState.Idle
    }

    companion object {
        private const val RESTART_SETTLE_TIMEOUT_MS = 3 * 60 * 1_000L
    }
}

/** Short verdict line for the Settings Server health row, or the fixed default when nothing is cached. */
internal fun settingsHealthSummaryText(health: Remote<ServerHealth>): UiText {
    val summary = (health as? Remote.Ready)?.value ?: return uiText(R.string.set_server_health_detail)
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

/** Quiet camera-detail notice shown only when the cached summary flags a problem or warning for this camera. */
internal data class CameraHealthNotice(
    val status: CameraHealthStatus,
    val text: UiText,
)

internal fun cameraHealthNotice(
    health: Remote<ServerHealth>,
    cameraName: String,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): CameraHealthNotice? = (health as? Remote.Ready)?.value
    ?.cameras
    ?.firstOrNull { it.name == cameraName }
    ?.takeIf { it.status == CameraHealthStatus.PROBLEM || it.status == CameraHealthStatus.WARNING }
    ?.let { CameraHealthNotice(it.status, cameraSummaryLine(it, nowMillis, zone)) }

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
 * Builds `<server base URL>/system` for opening Frigate's web System page in the browser,
 * stripping any embedded username, password, query parameters, or fragment.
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
    builder.addPathSegment("system")
    return builder.build().toString()
}

/**
 * Builds a plain-text Server health summary suitable for the Android share sheet:
 * server version, verdict sentence, issue sentences, and one line per camera with
 * its status sentence. Never includes URLs, IPs, command lines, or tokens.
 */
internal fun buildHealthReport(
    health: ServerHealth,
    cameraLabel: (String) -> String,
    resolve: (UiText) -> String,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val lines = mutableListOf<String>()
    lines += resolve(uiText(R.string.health_report_title))
    health.service.version?.takeIf { it.isNotBlank() }?.let { version ->
        lines += resolve(uiText(R.string.set_health_version, version))
    }
    val verdictText = resolve(verdictHeadlineText(health, cameraLabel, nowMillis, zone))
    lines += resolve(uiText(R.string.health_report_verdict, verdictText))
    verdictSublineText(health)?.let { subline ->
        lines += resolve(subline)
    }

    if (health.verdict.issues.isNotEmpty()) {
        lines += ""
        lines += resolve(uiText(R.string.health_report_issues_heading))
        health.verdict.issues.forEach { issue ->
            val sentence = resolve(issueSentence(issue, cameraLabel, nowMillis, zone))
            lines += resolve(uiText(R.string.health_report_bullet, sentence))
        }
    }

    val sortedCameras = sortCamerasForHealth(health.cameras, cameraLabel)
    if (sortedCameras.isNotEmpty()) {
        lines += ""
        lines += resolve(uiText(R.string.health_report_cameras_heading))
        sortedCameras.forEach { camera ->
            val summary = resolve(cameraSummaryLine(camera, nowMillis, zone))
            lines += resolve(uiText(R.string.health_report_camera_line, cameraLabel(camera.name), summary))
        }
    }
    return lines.joinToString("\n")
}

@Composable
internal fun RestartingBanner(modifier: Modifier = Modifier) {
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
        CircularProgressIndicator(
            modifier = Modifier.size(22.dp),
            strokeWidth = 2.5.dp,
            color = Palette.AccentText,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                stringResource(R.string.health_restarting_title),
                style = MaterialTheme.typography.titleSmall,
                color = Palette.TextPrimary,
            )
            Text(
                stringResource(R.string.health_restarting_detail),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
            )
        }
    }
}

@Composable
internal fun HealthActionsSection(
    canAdmin: Boolean,
    serverHost: String,
    hasSystemPage: Boolean,
    restartState: RestartState,
    onShareReport: () -> Unit,
    onOpenSystemPage: () -> Unit,
    onRestart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmRestart by rememberSaveable { mutableStateOf(false) }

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
                    RestartState.Restarting -> stringResource(R.string.health_restarting_title)
                    is RestartState.Failed -> stringResource(R.string.health_restart_failed, restartState.message.resolve())
                    RestartState.Idle -> stringResource(R.string.health_restart_frigate_detail)
                }
                HealthActionRow(
                    icon = Icons.Outlined.RestartAlt,
                    title = stringResource(R.string.health_restart_frigate),
                    detail = restartDetail,
                    tint = if (busy) Palette.TextSecondary else Palette.Alert,
                    titleColor = if (busy) Palette.TextSecondary else Palette.Alert,
                    detailColor = if (restartState is RestartState.Failed) healthProblemColor() else Palette.TextSecondary,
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

private const val ACTION_CHEVRON_ALPHA = 0.42f
