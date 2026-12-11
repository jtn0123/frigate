package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.DetectorHealth
import com.jtn.frigateviewer.data.DetectorStatus
import com.jtn.frigateviewer.data.GpuHealth
import com.jtn.frigateviewer.data.HealthIssue
import com.jtn.frigateviewer.data.IssueSeverity
import com.jtn.frigateviewer.data.ProcessHealth
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerHealth
import com.jtn.frigateviewer.data.SystemHealth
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
    follow: suspend () -> Unit = {},
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentFollow by rememberUpdatedState(follow)
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { currentFollow() }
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
                        onOpenCamera = onOpenCamera,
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
    onOpenCamera: (String) -> Unit,
) {
    val scroll = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()
    val sectionOffsets = remember { mutableStateMapOf<String, Int>() }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .navigationBarsPadding()
            .padding(bottom = 20.dp),
    ) {
        VerdictCard(
            health = health,
            cameraLabel = cameraLabel,
            updatedAtMillis = updatedAtMillis,
            nowMillis = nowMillis,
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

        if (health.detectors.isNotEmpty()) {
            DetectorsSection(
                detectors = health.detectors,
                modifier = Modifier.onGloballyPositioned { sectionOffsets["detector"] = it.positionInParent().y.roundToInt() },
            )
        }

        SystemSection(
            health = health,
            modifier = Modifier.onGloballyPositioned { sectionOffsets["system"] = it.positionInParent().y.roundToInt() },
        )
    }
}

@Composable
private fun DetectorsSection(detectors: List<DetectorHealth>, modifier: Modifier = Modifier) {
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
                    DetectorStatus.UNKNOWN -> Icons.AutoMirrored.Outlined.HelpOutline
                }
                val tint = when (detector.status) {
                    DetectorStatus.OK -> healthOkColor()
                    DetectorStatus.WARNING -> healthWarnColor()
                    DetectorStatus.PROBLEM -> healthProblemColor()
                    DetectorStatus.UNKNOWN -> Palette.TextSecondary
                }
                val detailColor = when (detector.status) {
                    DetectorStatus.PROBLEM -> healthProblemColor()
                    DetectorStatus.WARNING -> healthWarnColor()
                    else -> Palette.TextSecondary
                }
                HealthRow(
                    icon = icon,
                    title = friendlyHealthName(detector.name),
                    detail = detectorDetailLine(detector).resolve(),
                    tint = tint,
                    detailColor = detailColor,
                )
            }
        }
    }
}

@Composable
private fun SystemSection(health: ServerHealth, modifier: Modifier = Modifier) {
    val system = health.system
    val issues = health.verdict.issues
    val versionLine = serviceVersionLine(health.service)?.resolve()
    val hasTiles = health.service.uptimeSeconds != null || system?.cpuPercent != null || system?.memPercent != null
    if (!hasTiles && system == null && versionLine == null) return

    Column(modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (hasTiles) {
            SystemTilesRow(
                uptimeSeconds = health.service.uptimeSeconds,
                system = system,
                cpuSeverity = worstSeverity(issues, CPU_ISSUE_CODES),
                memSeverity = worstSeverity(issues, MEMORY_ISSUE_CODES),
            )
        }
        val hasCardContent = (system?.gpus?.isNotEmpty() == true) ||
            (system?.processes?.isNotEmpty() == true) ||
            (system?.go2rtc != null) ||
            versionLine != null
        if (hasCardContent) {
            Group(stringResource(R.string.health_system_section)) {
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
                    system.processes.forEach { proc ->
                        val procSeverity = worstSeverity(issues, PROCESS_ISSUE_CODES, scope = proc.name)
                        ProcessRow(proc, procSeverity)
                    }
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
    cpuSeverity: IssueSeverity?,
    memSeverity: IssueSeverity?,
) {
    val uptimeName = stringResource(R.string.set_health_uptime)
    val cpuName = stringResource(R.string.set_health_cpu)
    val memName = stringResource(R.string.set_health_memory)
    val notAvailable = stringResource(R.string.health_system_not_available)

    val uptimeValue = uptimeSeconds?.let { formatUptime(it).resolve() } ?: notAvailable
    val uptimeSpoken = uptimeSeconds?.let {
        stringResource(R.string.health_spoken_uptime, formatSpokenUptime(it).resolve())
    } ?: stringResource(R.string.health_system_metric_unavailable, uptimeName)

    val cpuLevel = system?.cpuPercent?.let { severityLevelLabel(cpuSeverity) }
    val cpuValue = system?.cpuPercent?.let { stringResource(R.string.health_system_tile_value, it.roundToInt()) } ?: notAvailable
    val cpuLabel = cpuLevel?.let { stringResource(R.string.health_system_tile_label_level, cpuName, it) } ?: cpuName
    val cpuSpoken = system?.cpuPercent?.let { pct ->
        val rounded = pct.roundToInt()
        pluralStringResource(R.plurals.health_system_metric_spoken, rounded, cpuName, rounded, cpuLevel.orEmpty())
    } ?: stringResource(R.string.health_system_metric_unavailable, cpuName)

    val memLevel = system?.memPercent?.let { severityLevelLabel(memSeverity) }
    val memValue = system?.memPercent?.let { stringResource(R.string.health_system_tile_value, it.roundToInt()) } ?: notAvailable
    val memLabel = memLevel?.let { stringResource(R.string.health_system_tile_label_level, memName, it) } ?: memName
    val memSpoken = system?.memPercent?.let { pct ->
        val rounded = pct.roundToInt()
        pluralStringResource(R.plurals.health_system_metric_spoken, rounded, memName, rounded, memLevel.orEmpty())
    } ?: stringResource(R.string.health_system_metric_unavailable, memName)

    StatRow(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        Stat(uptimeName, uptimeValue, Palette.TextPrimary, spokenValue = uptimeSpoken)
        Stat(cpuLabel, cpuValue, severityColor(system?.cpuPercent != null, cpuSeverity), spokenValue = cpuSpoken)
        Stat(memLabel, memValue, severityColor(system?.memPercent != null, memSeverity), spokenValue = memSpoken)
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
    HealthRow(Icons.Outlined.Memory, friendlyHealthName(gpu.name), detail)
}

@Composable
private fun ProcessRow(process: ProcessHealth, severity: IssueSeverity?) {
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
    val icon = when {
        severity == IssueSeverity.PROBLEM -> Icons.Outlined.ErrorOutline
        severity == IssueSeverity.WARNING -> Icons.Outlined.WarningAmber
        running -> Icons.Outlined.CheckCircle
        else -> Icons.AutoMirrored.Outlined.HelpOutline
    }
    val tint = when {
        severity == IssueSeverity.PROBLEM -> healthProblemColor()
        severity == IssueSeverity.WARNING -> healthWarnColor()
        running -> healthOkColor()
        else -> Palette.TextSecondary
    }
    HealthRow(
        icon = icon,
        title = friendlyHealthName(process.name),
        detail = detail,
        tint = tint,
        detailColor = if (severity == IssueSeverity.PROBLEM) healthProblemColor() else Palette.TextSecondary,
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

private fun worstSeverity(issues: List<HealthIssue>, codes: Set<String>, scope: String? = null): IssueSeverity? = issues
    .asSequence()
    .filter { it.code.lowercase(Locale.ROOT) in codes && (scope == null || it.scope == scope) }
    .minByOrNull { it.severity.ordinal }
    ?.severity

@Composable
private fun severityLevelLabel(severity: IssueSeverity?): String = when (severity) {
    IssueSeverity.PROBLEM -> stringResource(R.string.health_system_level_critical)
    IssueSeverity.WARNING -> stringResource(R.string.health_system_level_high)
    null -> stringResource(R.string.health_system_level_normal)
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
private val CPU_ISSUE_CODES = setOf("cpu_high", "system_cpu_high", "high_cpu")
private val MEMORY_ISSUE_CODES = setOf("memory_high", "system_memory_high", "mem_high", "high_memory")
private val GO2RTC_ISSUE_CODES = setOf("go2rtc_unavailable", "go2rtc_down")
private val PROCESS_ISSUE_CODES = setOf("process_down", "process_not_running")
