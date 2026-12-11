package com.jtn.frigateviewer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.CameraHealth
import com.jtn.frigateviewer.data.HealthIssue
import com.jtn.frigateviewer.data.HealthStorage
import com.jtn.frigateviewer.data.IssueSeverity
import com.jtn.frigateviewer.data.RecordingsStorageHealth
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun HealthStorageSection(
    storage: HealthStorage?,
    issues: List<HealthIssue>,
    cameras: List<CameraHealth>,
    cameraLabel: (String) -> String,
    modifier: Modifier = Modifier,
) {
    val recordings = storage?.recordings
    val recordingsIssues = issues.filter { issue ->
        issue.kind == "storage" && issue.code.lowercase(Locale.ROOT) !in SHM_ISSUE_CODES
    }
    val cameraStorage = cameras
        .mapNotNull { cam -> cam.storage?.usedMb?.let { used -> Triple(cameraLabel(cam.name), used, cam.storage.mbPerHour) } }
        .sortedByDescending { it.second }

    Column(modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp)) {
        Group(stringResource(R.string.set_health_storage)) {
            if (recordings == null) {
                Text(
                    stringResource(R.string.health_storage_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                )
            } else {
                RecordingsStorageCard(recordings, recordingsIssues)
                if (cameraStorage.isNotEmpty()) {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Palette.Outline)
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(R.string.health_storage_by_camera),
                            style = MaterialTheme.typography.labelLarge,
                            color = Palette.TextSecondary,
                        )
                        cameraStorage.forEach { (label, usedMb, mbPerHour) ->
                            val usage = if (mbPerHour != null && mbPerHour > 0.0) {
                                stringResource(
                                    R.string.health_storage_camera_rate,
                                    size(usedMb).resolve(),
                                    size(mbPerHour * HOURS_PER_DAY).resolve(),
                                )
                            } else {
                                size(usedMb).resolve()
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .semantics(mergeDescendants = true) {},
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                Text(
                                    usage,
                                    style = MaterialTheme.typography.bodyMedium.merge(Tabular),
                                    color = Palette.TextSecondary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingsStorageCard(recordings: RecordingsStorageHealth, issues: List<HealthIssue>) {
    // Derive alarm state strictly from verdict.issues rather than re-classifying on the app side.
    val isProblem = issues.any { it.severity == IssueSeverity.PROBLEM }
    val isWarning = !isProblem && issues.any { it.severity == IssueSeverity.WARNING }
    val statusIcon = when {
        isProblem -> Icons.Outlined.ErrorOutline
        isWarning -> Icons.Outlined.WarningAmber
        else -> Icons.Outlined.CheckCircle
    }
    val statusTint = when {
        isProblem -> healthProblemColor()
        isWarning -> healthWarnColor()
        else -> healthOkColor()
    }
    // A full disk alone is Frigate's normal steady state; the bar turns red/amber only on a real alarm.
    val barColor = when {
        isProblem -> healthProblemColor()
        isWarning -> healthWarnColor()
        else -> Palette.Accent
    }

    val summaryText = buildRecordingsSummary(recordings, isProblem, isWarning)
    val usedPct = (recordings.usedFraction * 100f).roundToInt()
    val barState = stringResource(R.string.health_storage_bar_state, usedPct)

    Column(
        Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(statusIcon, contentDescription = null, tint = statusTint, modifier = Modifier.size(20.dp))
            Text(
                stringResource(R.string.health_storage_recordings),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            if (isProblem || isWarning) {
                Text(
                    stringResource(if (isProblem) R.string.health_status_problem else R.string.health_status_warning),
                    style = MaterialTheme.typography.labelMedium,
                    color = statusTint,
                )
            }
        }
        if (summaryText.isNotEmpty()) {
            Text(
                summaryText,
                style = MaterialTheme.typography.bodyMedium.merge(Tabular),
                color = if (isProblem) healthProblemColor() else Palette.TextSecondary,
            )
        }
        if (recordings.totalMb != null && recordings.totalMb > 0.0 && recordings.usedMb != null) {
            LinearProgressIndicator(
                progress = { recordings.usedFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .semantics { stateDescription = barState },
                color = barColor,
                trackColor = Palette.Outline,
                drawStopIndicator = {},
            )
        }
    }
}

@Composable
private fun buildRecordingsSummary(
    recordings: RecordingsStorageHealth,
    isProblem: Boolean,
    isWarning: Boolean,
): String {
    val parts = mutableListOf<String>()
    val configured = recordings.daysConfigured
    val capacity = recordings.daysCapacity
    if (isProblem && recordings.retentionUnmet) {
        parts += if (configured != null && configured > 0.0) {
            val count = configured.roundToInt().coerceAtLeast(1)
            pluralStringResource(R.plurals.health_storage_retention_unmet_days, count, decimal(configured))
        } else {
            stringResource(R.string.health_storage_retention_unmet_plain)
        }
    } else if (capacity != null) {
        parts += if (capacity < 1.0) {
            stringResource(R.string.health_storage_holds_less_day)
        } else {
            val count = capacity.roundToInt().coerceAtLeast(1)
            pluralStringResource(R.plurals.health_storage_holds_days, count, decimal(capacity))
        }
        if (configured != null && configured > 0.0) {
            val count = configured.roundToInt().coerceAtLeast(1)
            parts += if (isWarning) {
                pluralStringResource(R.plurals.health_storage_below_target, count, decimal(configured))
            } else {
                pluralStringResource(R.plurals.health_storage_setting_keeps, count, decimal(configured))
            }
        }
    } else if (isProblem) {
        parts += stringResource(R.string.health_storage_retention_unmet_plain)
    }

    if (recordings.usedMb != null && recordings.totalMb != null && recordings.totalMb > 0.0) {
        parts += stringResource(
            R.string.health_storage_used_of,
            size(recordings.usedMb).resolve(),
            size(recordings.totalMb).resolve(),
        )
    }
    return parts.joinToString(" ")
}

private const val HOURS_PER_DAY = 24.0
private val SHM_ISSUE_CODES = setOf("shm_too_low", "shm_low", "shm_full")
