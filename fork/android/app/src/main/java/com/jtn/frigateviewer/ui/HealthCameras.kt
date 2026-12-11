package com.jtn.frigateviewer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material.icons.outlined.WarningAmber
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.CameraHealth
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.DayCellState
import kotlin.math.roundToInt

@Composable
internal fun HealthCamerasSection(
    cameras: List<CameraHealth>,
    cameraLabel: (String) -> String,
    nowMillis: Long,
    onOpenCamera: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val sorted = sortCamerasForHealth(cameras, cameraLabel)
    Column(modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp)) {
        Group(stringResource(R.string.set_health_cameras)) {
            if (sorted.isEmpty()) {
                Text(
                    stringResource(R.string.no_cameras),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                )
            } else {
                sorted.forEachIndexed { index, camera ->
                    if (index > 0) {
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Palette.Outline)
                    }
                    CameraHealthRow(
                        label = cameraLabel(camera.name),
                        camera = camera,
                        nowMillis = nowMillis,
                        onOpen = { onOpenCamera(camera.name) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraHealthRow(
    label: String,
    camera: CameraHealth,
    nowMillis: Long,
    onOpen: () -> Unit,
) {
    var expanded by rememberSaveable(camera.name) { mutableStateOf(false) }
    val statusIcon = cameraStatusIcon(camera.status)
    val statusTint = cameraStatusColor(camera.status)
    val summary = cameraSummaryLine(camera, nowMillis).resolve()
    val stripSummary = dayStripDescription(camera.states24h)?.resolve()
    val detailLines = buildCameraDetailLines(camera)
    val spoken = if (stripSummary != null) {
        stringResource(R.string.health_camera_spoken_strip, label, summary, stripSummary)
    } else {
        stringResource(R.string.health_camera_spoken, label, summary)
    }
    val openLabel = stringResource(R.string.health_camera_open_action, label)
    val detailColor = when (camera.status) {
        CameraHealthStatus.PROBLEM -> healthProblemColor()
        CameraHealthStatus.WARNING -> healthWarnColor()
        else -> Palette.TextSecondary
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .clickable(onClickLabel = openLabel, onClick = onOpen)
                    .semantics(mergeDescendants = true) { contentDescription = spoken }
                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Icon(statusIcon, contentDescription = null, tint = statusTint, modifier = Modifier.size(22.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        label,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (camera.status == CameraHealthStatus.DISABLED) Palette.TextSecondary else Palette.TextPrimary,
                    )
                    Text(
                        summary,
                        style = MaterialTheme.typography.bodyMedium.merge(Tabular),
                        color = detailColor,
                    )
                    if (camera.states24h.isNotEmpty() && camera.status != CameraHealthStatus.DISABLED) {
                        DayHealthStrip(camera.states24h)
                    }
                }
                Icon(
                    Icons.Outlined.ChevronRight,
                    contentDescription = null,
                    tint = Palette.TextSecondary.copy(alpha = ROW_CHEVRON_ALPHA),
                    modifier = Modifier.size(18.dp),
                )
            }
            if (detailLines.isNotEmpty()) {
                val toggleDescription = stringResource(
                    if (expanded) R.string.health_camera_less_desc else R.string.health_camera_more_desc,
                    label,
                )
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier
                        .padding(end = 6.dp)
                        .semantics { contentDescription = toggleDescription },
                ) {
                    Text(stringResource(if (expanded) R.string.health_camera_less else R.string.health_camera_more))
                }
            }
        }

        if (expanded && detailLines.isNotEmpty()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 52.dp, end = 16.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                detailLines.forEach { line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.bodySmall.merge(Tabular),
                        color = Palette.TextSecondary,
                    )
                }
            }
        }
    }
}

@Composable
private fun DayHealthStrip(states: List<DayCellState>) {
    val okColor = healthOkColor()
    val degradedColor = healthWarnColor()
    val offlineColor = healthProblemColor()
    val noneColor = Palette.Outline
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clearAndSetSemantics {},
    ) {
        val count = states.size
        if (count == 0) return@Canvas
        val gap = 2.dp.toPx()
        val cellWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(1f)
        val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
        states.forEachIndexed { index, state ->
            val color: Color = when (state) {
                DayCellState.OK -> okColor
                DayCellState.DEGRADED -> degradedColor
                DayCellState.OFFLINE -> offlineColor
                DayCellState.NONE -> noneColor
            }
            drawRoundRect(
                color = color,
                topLeft = Offset(index * (cellWidth + gap), 0f),
                size = Size(cellWidth, size.height),
                cornerRadius = radius,
            )
        }
    }
}

@Composable
private fun buildCameraDetailLines(camera: CameraHealth): List<String> {
    if (camera.status == CameraHealthStatus.DISABLED) return emptyList()
    val lines = mutableListOf<String>()
    camera.detectionFps?.let { lines += stringResource(R.string.health_detail_detect_fps, decimal(it)) }
    camera.skippedPct?.takeIf { it > 0.0 }?.let { lines += stringResource(R.string.health_detail_skipped, it.roundToInt()) }
    camera.droppedPct?.takeIf { it > 0.0 }?.let { lines += stringResource(R.string.health_detail_dropped, it.roundToInt()) }
    camera.uptime24hPercent?.let { lines += stringResource(R.string.health_detail_uptime, decimal(it)) }
    camera.outages24h?.takeIf { it > 0 }?.let {
        lines += pluralStringResource(R.plurals.health_detail_outages, it, it)
    }
    camera.restarts24h?.takeIf { it > 0 }?.let {
        lines += pluralStringResource(R.plurals.health_detail_restarts, it, it)
    }
    camera.reconnectsLastHour?.takeIf { it > 0 }?.let {
        lines += pluralStringResource(R.plurals.health_detail_reconnects, it, it)
    }
    camera.recording?.let { rec ->
        rec.coveragePercent?.let { lines += stringResource(R.string.health_detail_recording_coverage, decimal(it)) }
        rec.missingSeconds?.takeIf { it >= 1.0 }?.let {
            lines += stringResource(R.string.health_detail_recording_missing, formatShortDuration(it).resolve())
        }
    }
    camera.stream?.let { stream ->
        lines += when {
            stream.connected == false -> stringResource(R.string.health_detail_stream_disconnected)
            stream.connected == true && stream.codecs.isNotEmpty() ->
                stringResource(R.string.health_detail_stream_connected_codecs, stream.codecs.joinToString(", "))
            stream.connected == true -> stringResource(R.string.health_detail_stream_connected)
            else -> ""
        }
    }
    camera.ping?.let { ping ->
        lines += when {
            ping.reachable == false -> stringResource(R.string.health_detail_ping_unreachable)
            ping.ms != null && (ping.loss ?: 0.0) > 0.0 ->
                stringResource(R.string.health_detail_ping_ms_loss, decimal(ping.ms), (ping.loss ?: 0.0).roundToInt())
            ping.ms != null -> stringResource(R.string.health_detail_ping_ms, decimal(ping.ms))
            ping.reachable == true -> stringResource(R.string.health_detail_ping_ok)
            else -> ""
        }
    }
    camera.audioDbfs?.takeIf { camera.audioEnabled != false }?.let {
        lines += stringResource(R.string.health_detail_audio, decimal(it))
    }
    if (camera.softwareDecoding) {
        lines += stringResource(R.string.health_detail_sw_decode)
    }
    camera.cpuPercent?.let { lines += stringResource(R.string.health_detail_cpu, it.roundToInt()) }
    camera.storage?.usedMb?.let { used ->
        val perHour = camera.storage.mbPerHour
        lines += if (perHour != null && perHour > 0.0) {
            stringResource(R.string.health_detail_storage_rate, size(used).resolve(), size(perHour * HOURS_PER_DAY).resolve())
        } else {
            stringResource(R.string.health_detail_storage_only, size(used).resolve())
        }
    }
    return lines.filter { it.isNotEmpty() }
}

private fun cameraStatusIcon(status: CameraHealthStatus): ImageVector = when (status) {
    CameraHealthStatus.OK -> Icons.Outlined.CheckCircle
    CameraHealthStatus.WARNING -> Icons.Outlined.WarningAmber
    CameraHealthStatus.PROBLEM -> Icons.Outlined.ErrorOutline
    CameraHealthStatus.STARTING -> Icons.Outlined.Schedule
    CameraHealthStatus.DISABLED -> Icons.Outlined.VideocamOff
    CameraHealthStatus.UNKNOWN -> Icons.AutoMirrored.Outlined.HelpOutline
}

@Composable
private fun cameraStatusColor(status: CameraHealthStatus): Color = when (status) {
    CameraHealthStatus.OK -> healthOkColor()
    CameraHealthStatus.WARNING -> healthWarnColor()
    CameraHealthStatus.PROBLEM -> healthProblemColor()
    CameraHealthStatus.STARTING, CameraHealthStatus.DISABLED, CameraHealthStatus.UNKNOWN -> Palette.TextSecondary
}

private const val ROW_CHEVRON_ALPHA = 0.42f
private const val HOURS_PER_DAY = 24.0
