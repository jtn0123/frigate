package com.jtn.frigateviewer.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.DetectorHealth
import com.jtn.frigateviewer.data.DetectorStatus
import com.jtn.frigateviewer.data.GpuHealth
import com.jtn.frigateviewer.data.HealthHistory
import com.jtn.frigateviewer.data.HealthHistoryRange
import com.jtn.frigateviewer.data.HealthIssue
import com.jtn.frigateviewer.data.IssueSeverity
import com.jtn.frigateviewer.data.ProcessHealth
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerHealth
import com.jtn.frigateviewer.data.SystemHealth
import com.jtn.frigateviewer.data.VerdictStatus
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Plain-language Server health screen backed by `GET /api/fork/app/health` with
 * a 404 fallback to `/api/stats`. [follow] polls while the screen is STARTED.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HealthScreen(
    health: Remote<ServerHealth>,
    cameraLabel: (String) -> String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    onOpenCamera: (String) -> Unit = {},
    onRefresh: () -> Unit = onRetry,
    refreshing: Boolean = false,
    updatedAt: Long? = null,
    cachedAt: Long? = null,
    followKey: Any = Unit,
    follow: suspend () -> Unit = {},
    history: HealthHistory? = null,
    historyRange: HealthHistoryRange = HealthHistoryRange.TWENTY_FOUR_HOURS,
    historyLoading: Boolean = false,
    onSelectHistoryRange: (HealthHistoryRange) -> Unit = {},
    followHistory: suspend () -> Unit = {},
    isAdmin: Boolean = false,
    usingAppTunnel: Boolean = false,
    serverBaseUrl: String = "",
    restartState: RestartState = RestartState.Idle,
    onRestart: () -> Unit = {},
    onClearRestartTransient: () -> Unit = {},
    onShareReport: ((String) -> Unit)? = null,
    onOpenSystemPage: ((String) -> Unit)? = null,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val resources = LocalResources.current
    val currentFollow by rememberUpdatedState(follow)
    val currentFollowHistory by rememberUpdatedState(followHistory)
    val currentClearTransient by rememberUpdatedState(onClearRestartTransient)
    LaunchedEffect(lifecycle, followKey) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { currentFollow() }
            launch { currentFollowHistory() }
        }
    }
    DisposableEffect(followKey) {
        onDispose { currentClearTransient() }
    }

    val clock = LocalClock.current
    var nowMillis by remember(clock) { mutableLongStateOf(clock()) }
    LaunchedEffect(lifecycle, clock) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMillis = clock()
                delay(FRESHNESS_TICK_MS)
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Palette.Chrome)) {
        DetailHeader(stringResource(R.string.set_server_health), onBack = onBack)
        TabSheet {
            cachedAt?.let { CachedUpdateLine(R.string.status_health_cached, it, onRetry) }
            RemoteContent(health, onRetry = onRetry, placeholder = { HealthSkeleton() }) { summary ->
                val canAdmin = isAdmin && (summary.role == null || summary.role.equals("admin", ignoreCase = true))
                val systemUrl = remember(serverBaseUrl) { systemPageUrl(serverBaseUrl) }
                val serverHost = remember(serverBaseUrl) { serverDisplayHost(serverBaseUrl) }
                PullToRefreshBox(
                    isRefreshing = refreshing,
                    onRefresh = onRefresh,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    HealthContent(
                        health = summary,
                        cameraLabel = cameraLabel,
                        updatedAtMillis = updatedAt,
                        nowMillis = nowMillis,
                        history = history,
                        historyRange = historyRange,
                        historyLoading = historyLoading,
                        onSelectHistoryRange = onSelectHistoryRange,
                        canAdmin = canAdmin,
                        serverHost = serverHost,
                        hasSystemPage = systemUrl != null && !usingAppTunnel,
                        restartState = restartState,
                        sessionKey = followKey,
                        onOpenCamera = onOpenCamera,
                        onShareReport = {
                            val report = buildHealthReport(
                                health = summary,
                                cameraLabel = cameraLabel,
                                resolve = { it.resolve(resources) },
                                nowMillis = nowMillis,
                                cachedAtMillis = cachedAt,
                            )
                            if (onShareReport != null) {
                                onShareReport(report)
                            } else {
                                val send = Intent(Intent.ACTION_SEND)
                                    .setType("text/plain")
                                    .putExtra(Intent.EXTRA_SUBJECT, resources.getString(R.string.health_report_title))
                                    .putExtra(Intent.EXTRA_TEXT, report)
                                try {
                                    context.startActivity(Intent.createChooser(send, null))
                                } catch (_: ActivityNotFoundException) {
                                    // No share target available on this device.
                                }
                            }
                        },
                        onOpenSystemPage = {
                            val target = systemUrl ?: return@HealthContent
                            if (onOpenSystemPage != null) {
                                onOpenSystemPage(target)
                            } else {
                                try {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, target.toUri()))
                                } catch (_: ActivityNotFoundException) {
                                    // No browser available on this device.
                                }
                            }
                        },
                        onRestart = onRestart,
                    )
                }
            }
        }
    }
}

@Composable
private fun HealthContent(
    health: ServerHealth,
    cameraLabel: (String) -> String,
    updatedAtMillis: Long?,
    nowMillis: Long,
    history: HealthHistory?,
    historyRange: HealthHistoryRange,
    historyLoading: Boolean,
    onSelectHistoryRange: (HealthHistoryRange) -> Unit,
    canAdmin: Boolean,
    serverHost: String,
    hasSystemPage: Boolean,
    restartState: RestartState,
    sessionKey: Any,
    onOpenCamera: (String) -> Unit,
    onShareReport: () -> Unit,
    onOpenSystemPage: () -> Unit,
    onRestart: () -> Unit,
) {
    val scroll = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()
    val sectionOffsets = remember { mutableStateMapOf<String, Int>() }
    val hasSystem = health.service.uptimeSeconds != null ||
        health.service.version != null ||
        (health.service.restarts24h ?: 0) >= 1 ||
        health.system != null
    val availableSections = buildSet {
        add("storage")
        if (health.detectors.isNotEmpty()) add("detector")
        if (hasSystem) add("system")
    }

    val historyActive = history?.isAvailable == true
    val cpuSparkline = remember(history) {
        if (historyActive) buildSparklineSeries(history.cpu, SparklineScale.PERCENT) else null
    }
    val memSparkline = remember(history) {
        if (historyActive) buildSparklineSeries(history.mem, SparklineScale.PERCENT) else null
    }
    val detectorSparklines = remember(history, health.detectors) {
        if (!historyActive) {
            emptyMap()
        } else {
            health.detectors.associate { det ->
                det.name to buildSparklineSeries(history.detectorInferenceMs[det.name].orEmpty(), SparklineScale.ZERO_TO_MAX)
            }
        }
    }
    // Show range switch whenever history is enabled on the server, even if the current range has <3 points.
    val showRangeSwitch = historyActive || (historyLoading && history != null)
    val displayedRange = history?.range ?: historyRange

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .navigationBarsPadding()
            .padding(bottom = 20.dp),
    ) {
        RestartStatusBanner(restartState)

        VerdictCard(
            health = health,
            cameraLabel = cameraLabel,
            updatedAtMillis = updatedAtMillis,
            nowMillis = nowMillis,
            availableSections = availableSections,
            onOpenCamera = onOpenCamera,
            onFocusSection = { section ->
                sectionOffsets[section]?.let { offset ->
                    coroutineScope.launch { scroll.animateScrollTo(offset) }
                }
            },
        )

        HealthCamerasSection(
            cameras = health.cameras,
            cameraLabel = cameraLabel,
            nowMillis = nowMillis,
            onOpenCamera = onOpenCamera,
        )

        HealthStorageSection(
            storage = health.storage,
            issues = health.verdict.issues,
            cameras = health.cameras,
            cameraLabel = cameraLabel,
            modifier = Modifier.onGloballyPositioned { sectionOffsets["storage"] = it.positionInParent().y.roundToInt() },
        )

        if (showRangeSwitch && (health.detectors.isNotEmpty() || hasSystem)) {
            HistoryRangeSwitch(
                selected = historyRange,
                onSelect = onSelectHistoryRange,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp),
            )
        }

        if (health.detectors.isNotEmpty()) {
            DetectorsSection(
                detectors = health.detectors,
                issues = health.verdict.issues,
                sparklines = detectorSparklines,
                historyRange = displayedRange,
                cellSeconds = history?.cellSeconds,
                dimmed = historyLoading,
                modifier = Modifier.onGloballyPositioned { sectionOffsets["detector"] = it.positionInParent().y.roundToInt() },
            )
        }

        if (hasSystem) {
            SystemSection(
                health = health,
                cpuSparkline = cpuSparkline,
                memSparkline = memSparkline,
                historyRange = displayedRange,
                cellSeconds = history?.cellSeconds,
                dimmed = historyLoading,
                modifier = Modifier.onGloballyPositioned { sectionOffsets["system"] = it.positionInParent().y.roundToInt() },
            )
        }

        HealthActionsSection(
            canAdmin = canAdmin,
            serverHost = serverHost,
            hasSystemPage = hasSystemPage,
            restartState = restartState,
            sessionKey = sessionKey,
            onShareReport = onShareReport,
            onOpenSystemPage = onOpenSystemPage,
            onRestart = onRestart,
        )
    }
}

@Composable
private fun DetectorsSection(
    detectors: List<DetectorHealth>,
    issues: List<HealthIssue>,
    sparklines: Map<String, SparklineSeries?>,
    historyRange: HealthHistoryRange,
    cellSeconds: Int?,
    dimmed: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp)) {
        Group(stringResource(R.string.health_detectors_section)) {
            detectors.forEachIndexed { index, detector ->
                if (index > 0) {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Palette.Outline)
                }
                val icon = when (detector.status) {
                    DetectorStatus.OK -> Icons.Outlined.CheckCircle
                    DetectorStatus.WARNING -> Icons.Outlined.WarningAmber
                    DetectorStatus.PROBLEM -> Icons.Outlined.ErrorOutline
                    DetectorStatus.STARTING -> Icons.Outlined.Schedule
                    DetectorStatus.UNKNOWN -> Icons.AutoMirrored.Outlined.HelpOutline
                }
                val tint = when (detector.status) {
                    DetectorStatus.OK -> healthOkColor()
                    DetectorStatus.WARNING -> healthWarnColor()
                    DetectorStatus.PROBLEM -> healthProblemColor()
                    DetectorStatus.STARTING, DetectorStatus.UNKNOWN -> Palette.TextSecondary
                }
                val detailColor = when (detector.status) {
                    DetectorStatus.PROBLEM -> healthProblemColor()
                    DetectorStatus.WARNING -> healthWarnColor()
                    else -> Palette.TextSecondary
                }
                val sparklineColor = when (detector.status) {
                    DetectorStatus.PROBLEM -> healthProblemColor()
                    DetectorStatus.WARNING -> healthWarnColor()
                    else -> Palette.AccentText
                }
                val friendlyName = friendlyHealthName(detector.name)
                val series = sparklines[detector.name]
                Column(Modifier.fillMaxWidth()) {
                    HealthRow(
                        icon = icon,
                        title = friendlyName.resolve(),
                        detail = detectorDetailLine(detector, issues).resolve(),
                        tint = tint,
                        detailColor = detailColor,
                    )
                    if (series != null) {
                        val description = sparklineDescription(
                            metricName = friendlyName,
                            range = historyRange,
                            stats = series.stats,
                            scale = SparklineScale.ZERO_TO_MAX,
                            cellSeconds = cellSeconds,
                        ).resolve()
                        Sparkline(
                            series = series,
                            color = sparklineColor,
                            contentDescription = description,
                            dimmed = dimmed,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 52.dp, end = 16.dp, bottom = 12.dp)
                                .height(24.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SystemSection(
    health: ServerHealth,
    cpuSparkline: SparklineSeries?,
    memSparkline: SparklineSeries?,
    historyRange: HealthHistoryRange,
    cellSeconds: Int?,
    dimmed: Boolean,
    modifier: Modifier = Modifier,
) {
    val system = health.system
    val issues = health.verdict.issues
    val versionLine = serviceVersionLine(health.service)?.resolve()
    val restarts24h = health.service.restarts24h?.takeIf { it >= 1 }
    val hasTiles = health.service.uptimeSeconds != null || system?.cpuPercent != null || system?.memPercent != null

    Column(modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            stringResource(R.string.health_system_section),
            style = MaterialTheme.typography.titleSmall,
            color = Palette.TextSecondary,
            modifier = Modifier.padding(start = 16.dp).semantics { heading() },
        )
        if (hasTiles) {
            SystemTilesRow(
                uptimeSeconds = health.service.uptimeSeconds,
                system = system,
                starting = health.verdict.status == VerdictStatus.STARTING,
                cpuSeverity = worstSeverity(issues, CPU_ISSUE_CODES),
                memSeverity = worstSeverity(issues, MEMORY_ISSUE_CODES),
                cpuSparkline = cpuSparkline,
                memSparkline = memSparkline,
                historyRange = historyRange,
                cellSeconds = cellSeconds,
                dimmed = dimmed,
            )
        }
        val hasCardContent = (system?.gpus?.isNotEmpty() == true) ||
            (system?.processes?.isNotEmpty() == true) ||
            (system?.go2rtc != null) ||
            restarts24h != null ||
            versionLine != null
        if (hasCardContent) {
            Group(title = null) {
                var needsDivider = false
                system?.go2rtc?.let { go2rtc ->
                    val go2rtcIssue = worstSeverity(issues, GO2RTC_ISSUE_CODES)
                    val available = go2rtc.available != false
                    val isProblem = go2rtcIssue == IssueSeverity.PROBLEM
                    val isWarning = go2rtcIssue == IssueSeverity.WARNING
                    val icon = when {
                        isProblem -> Icons.Outlined.ErrorOutline
                        isWarning -> Icons.Outlined.WarningAmber
                        available -> Icons.Outlined.CheckCircle
                        else -> Icons.AutoMirrored.Outlined.HelpOutline
                    }
                    val tint = when {
                        isProblem -> healthProblemColor()
                        isWarning -> healthWarnColor()
                        available -> healthOkColor()
                        else -> Palette.TextSecondary
                    }
                    HealthRow(
                        icon = icon,
                        title = stringResource(R.string.health_go2rtc_title),
                        detail = stringResource(if (available) R.string.health_go2rtc_ok else R.string.health_go2rtc_down),
                        tint = tint,
                        detailColor = if (isProblem) healthProblemColor() else Palette.TextSecondary,
                    )
                    needsDivider = true
                }
                system?.gpus?.forEach { gpu ->
                    if (needsDivider) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Palette.Outline)
                    GpuRow(gpu)
                    needsDivider = true
                }
                if (system != null && system.processes.isNotEmpty()) {
                    if (needsDivider) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Palette.Outline)
                    Text(
                        stringResource(R.string.health_processes_heading),
                        style = MaterialTheme.typography.labelLarge,
                        color = Palette.TextSecondary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
                    )
                    system.processes.forEach { proc -> ProcessRow(proc) }
                    needsDivider = true
                }
                if (restarts24h != null) {
                    if (needsDivider) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Palette.Outline)
                    Text(
                        pluralStringResource(R.plurals.health_system_restarts_last_day, restarts24h, restarts24h),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextSecondary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                    needsDivider = true
                }
                if (versionLine != null) {
                    if (needsDivider) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Palette.Outline)
                    val hasUpdate = health.service.update?.hasUpdate == true
                    Text(
                        versionLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hasUpdate) Palette.AccentText else Palette.TextSecondary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SystemTilesRow(
    uptimeSeconds: Long?,
    system: SystemHealth?,
    starting: Boolean,
    cpuSeverity: IssueSeverity?,
    memSeverity: IssueSeverity?,
    cpuSparkline: SparklineSeries?,
    memSparkline: SparklineSeries?,
    historyRange: HealthHistoryRange,
    cellSeconds: Int?,
    dimmed: Boolean,
) {
    val uptimeName = stringResource(R.string.set_health_uptime)
    val cpuName = stringResource(R.string.set_health_cpu)
    val memName = stringResource(R.string.set_health_memory)
    val notAvailable = stringResource(R.string.health_system_not_available)

    val uptimeValue = uptimeSeconds?.let { formatUptime(it).resolve() } ?: notAvailable
    val uptimeSpoken = uptimeSeconds?.let { seconds ->
        if (seconds < 60L) {
            stringResource(R.string.health_just_started)
        } else {
            stringResource(R.string.health_spoken_uptime, formatSpokenUptime(seconds).resolve())
        }
    } ?: stringResource(R.string.health_system_metric_unavailable, uptimeName)

    val cpuLevel = system?.cpuPercent?.let { severityLevelLabel(cpuSeverity, starting) }
    val cpuValue = system?.cpuPercent?.let { stringResource(R.string.health_system_tile_value, it.roundToInt()) } ?: notAvailable
    val cpuLabel = cpuLevel?.let { stringResource(R.string.health_system_tile_label_level, cpuName, it) } ?: cpuName
    val cpuSpoken = system?.cpuPercent?.let { pct ->
        val rounded = pct.roundToInt()
        pluralStringResource(R.plurals.health_system_metric_spoken, rounded, cpuName, rounded, cpuLevel.orEmpty())
    } ?: stringResource(R.string.health_system_metric_unavailable, cpuName)

    val memLevel = system?.memPercent?.let { severityLevelLabel(memSeverity, starting) }
    val memValue = system?.memPercent?.let { stringResource(R.string.health_system_tile_value, it.roundToInt()) } ?: notAvailable
    val memLabel = memLevel?.let { stringResource(R.string.health_system_tile_label_level, memName, it) } ?: memName
    val memSpoken = system?.memPercent?.let { pct ->
        val rounded = pct.roundToInt()
        pluralStringResource(R.plurals.health_system_metric_spoken, rounded, memName, rounded, memLevel.orEmpty())
    } ?: stringResource(R.string.health_system_metric_unavailable, memName)

    val cpuSparklineColor = sparklineSeverityColor(cpuSeverity)
    val memSparklineColor = sparklineSeverityColor(memSeverity)
    val cpuSparklineDesc = cpuSparkline?.let { series ->
        sparklineDescription(uiText(R.string.set_health_cpu), historyRange, series.stats, SparklineScale.PERCENT, cellSeconds).resolve()
    }
    val memSparklineDesc = memSparkline?.let { series ->
        sparklineDescription(uiText(R.string.set_health_memory), historyRange, series.stats, SparklineScale.PERCENT, cellSeconds).resolve()
    }

    StatRow(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        Stat(uptimeName, uptimeValue, Palette.TextPrimary, spokenValue = uptimeSpoken)
        Stat(
            label = cpuLabel,
            value = cpuValue,
            color = severityColor(system?.cpuPercent != null, cpuSeverity),
            spokenValue = cpuSpoken,
            footer = cpuSparkline?.let { series ->
                {
                    Sparkline(
                        series = series,
                        color = cpuSparklineColor,
                        contentDescription = cpuSparklineDesc.orEmpty(),
                        dimmed = dimmed,
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(20.dp),
                    )
                }
            },
        )
        Stat(
            label = memLabel,
            value = memValue,
            color = severityColor(system?.memPercent != null, memSeverity),
            spokenValue = memSpoken,
            footer = memSparkline?.let { series ->
                {
                    Sparkline(
                        series = series,
                        color = memSparklineColor,
                        contentDescription = memSparklineDesc.orEmpty(),
                        dimmed = dimmed,
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(20.dp),
                    )
                }
            },
        )
    }
}

@Composable
private fun GpuRow(gpu: GpuHealth) {
    val usage = gpu.gpuPercent?.roundToInt()
    val mem = gpu.memPercent?.roundToInt()
    var detail = when {
        usage != null && mem != null -> stringResource(R.string.health_gpu_usage_mem, usage, mem)
        usage != null -> stringResource(R.string.health_gpu_usage, usage)
        else -> stringResource(R.string.health_gpu_no_figure)
    }
    gpu.temperature?.let { temp ->
        detail = stringResource(R.string.health_gpu_temp, detail, temp.roundToInt())
    }
    HealthRow(Icons.Outlined.Memory, friendlyHealthName(gpu.name).resolve(), detail)
}

@Composable
private fun ProcessRow(process: ProcessHealth) {
    val running = process.running != false
    val usage = if (process.cpuPercent != null && process.memPercent != null) {
        stringResource(R.string.health_process_usage, process.cpuPercent.roundToInt(), process.memPercent.roundToInt())
    } else {
        null
    }
    val detail = when {
        !running -> stringResource(R.string.health_process_stopped)
        usage != null -> usage
        else -> stringResource(R.string.health_process_running)
    }
    HealthRow(
        icon = if (running) Icons.Outlined.CheckCircle else Icons.AutoMirrored.Outlined.HelpOutline,
        title = friendlyHealthName(process.name).resolve(),
        detail = detail,
        tint = if (running) healthOkColor() else Palette.TextSecondary,
    )
}

@Composable
private fun HealthRow(
    icon: ImageVector,
    title: String,
    detail: String,
    tint: Color = Palette.TextSecondary,
    detailColor: Color = Palette.TextSecondary,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .heightIn(min = 64.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodyMedium.merge(Tabular), color = detailColor)
        }
    }
}

private fun worstSeverity(issues: List<HealthIssue>, codes: Set<String>): IssueSeverity? = issues
    .asSequence()
    .filter { it.code.lowercase(Locale.ROOT) in codes }
    .minByOrNull { it.severity.ordinal }
    ?.severity

@Composable
private fun severityLevelLabel(severity: IssueSeverity?, starting: Boolean): String = when {
    severity == IssueSeverity.PROBLEM -> stringResource(R.string.health_system_level_critical)
    severity == IssueSeverity.WARNING -> stringResource(R.string.health_system_level_high)
    starting -> stringResource(R.string.health_system_level_starting)
    else -> stringResource(R.string.health_system_level_normal)
}

@Composable
private fun severityColor(present: Boolean, severity: IssueSeverity?): Color = when {
    !present -> Palette.TextSecondary
    severity == IssueSeverity.PROBLEM -> healthProblemColor()
    severity == IssueSeverity.WARNING -> healthWarnColor()
    else -> Palette.TextPrimary
}

internal const val HEALTH_REFRESH_MS = 15_000L
private const val FRESHNESS_TICK_MS = 5_000L
private val CPU_ISSUE_CODES = setOf("system_cpu_high")
private val MEMORY_ISSUE_CODES = setOf("system_mem_high")
private val GO2RTC_ISSUE_CODES = setOf("go2rtc_unavailable")
