package com.jtn.frigateviewer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.HealthIssue
import com.jtn.frigateviewer.data.IssueSeverity
import com.jtn.frigateviewer.data.ServerHealth
import com.jtn.frigateviewer.data.VerdictStatus
import java.time.ZoneId

/** Contrast-safe healthy color for both dark and light surfaces. */
@Composable
@ReadOnlyComposable
internal fun healthOkColor(): Color = if (Palette.Background.luminance() > 0.5f) Color(0xFF047857) else Palette.Ok

/** Contrast-safe warning color for both dark and light surfaces. */
@Composable
@ReadOnlyComposable
internal fun healthWarnColor(): Color = if (Palette.Background.luminance() > 0.5f) Color(0xFFB45309) else Palette.Detection

/** Contrast-safe problem color from the active palette. */
@Composable
@ReadOnlyComposable
internal fun healthProblemColor(): Color = Palette.Alert

@Composable
internal fun VerdictCard(
    health: ServerHealth,
    cameraLabel: (String) -> String,
    updatedAtMillis: Long?,
    nowMillis: Long,
    availableSections: Set<String>,
    onOpenCamera: (String) -> Unit,
    onFocusSection: (String) -> Unit,
) {
    var showAllIssues by rememberSaveable { mutableStateOf(false) }
    val verdict = health.verdict
    val partialOk = health.partialOk
    val accent = when {
        partialOk -> Palette.TextSecondary
        verdict.status == VerdictStatus.OK -> healthOkColor()
        verdict.status == VerdictStatus.WARNING -> healthWarnColor()
        verdict.status == VerdictStatus.PROBLEM -> healthProblemColor()
        else -> Palette.TextSecondary
    }
    val icon = when {
        partialOk -> Icons.Outlined.Info
        verdict.status == VerdictStatus.OK -> Icons.Outlined.CheckCircle
        verdict.status == VerdictStatus.WARNING -> Icons.Outlined.WarningAmber
        verdict.status == VerdictStatus.PROBLEM -> Icons.Outlined.ErrorOutline
        verdict.status == VerdictStatus.STARTING -> Icons.Outlined.Schedule
        else -> Icons.AutoMirrored.Outlined.HelpOutline
    }

    val singleTopProblem = health.singleTopProblem
    val headline = verdictHeadlineText(health, cameraLabel, nowMillis).resolve()
    val subline = verdictSublineText(health)?.resolve()
    val listedIssues = if (singleTopProblem) verdict.issues.drop(1) else verdict.issues
    val visibleIssues = if (showAllIssues) listedIssues else listedIssues.take(MAX_COLLAPSED_ISSUES)

    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(Palette.Surface)
                .padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val singleCameraTarget = if (singleTopProblem) {
                verdict.issues.first().takeIf { it.kind == "camera" && !it.scope.isNullOrBlank() }?.scope
            } else {
                null
            }
            val headerModifier = if (singleCameraTarget != null) {
                val openAction = stringResource(R.string.health_camera_open_action, cameraLabel(singleCameraTarget))
                Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = openAction) { onOpenCamera(singleCameraTarget) }
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            } else {
                Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {}
                    .padding(horizontal = 16.dp)
            }
            Row(
                headerModifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = BADGE_TINT_ALPHA)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(24.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        headline,
                        style = MaterialTheme.typography.titleMedium,
                        color = Palette.TextPrimary,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (subline != null) {
                        Text(subline, style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                    }
                    val restarts = health.service.restarts24h
                    if (restarts != null && restarts > 0) {
                        Text(
                            pluralStringResource(R.plurals.health_restarted_today, restarts, restarts),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.TextSecondary,
                        )
                    }
                }
                if (singleCameraTarget != null) {
                    Icon(
                        Icons.Outlined.ChevronRight,
                        contentDescription = null,
                        tint = Palette.TextSecondary.copy(alpha = CHEVRON_MUTED_ALPHA),
                    )
                }
            }

            if (visibleIssues.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Palette.Outline)
                Column {
                    visibleIssues.forEach { issue ->
                        IssueRow(
                            issue = issue,
                            sentence = issueSentence(issue, cameraLabel, nowMillis).resolve(),
                            cameraLabel = cameraLabel,
                            availableSections = availableSections,
                            onOpenCamera = onOpenCamera,
                            onFocusSection = onFocusSection,
                        )
                    }
                }
                if (listedIssues.size > MAX_COLLAPSED_ISSUES) {
                    TextButton(
                        onClick = { showAllIssues = !showAllIssues },
                        modifier = Modifier.padding(horizontal = 8.dp),
                    ) {
                        Text(
                            if (showAllIssues) {
                                stringResource(R.string.health_show_fewer)
                            } else {
                                stringResource(R.string.health_show_all, listedIssues.size)
                            },
                        )
                    }
                }
            }
        }

        FreshnessLine(
            updatedAtMillis = updatedAtMillis ?: health.generated?.times(1000L),
            uptimeSeconds = health.service.uptimeSeconds,
            nowMillis = nowMillis,
        )

        if (health.limited) {
            HealthBannerNote(stringResource(R.string.health_viewer_limited))
        }
        if (health.isFallback) {
            HealthBannerNote(stringResource(R.string.health_fallback_note))
        }
        if (health.unavailable.isNotEmpty() && !partialOk) {
            HealthBannerNote(stringResource(R.string.health_unavailable_note))
        }
    }
}

/** True when an OK verdict cannot be trusted fully because a verdict-feeding reader failed. */
internal val ServerHealth.partialOk: Boolean
    get() = verdict.status == VerdictStatus.OK && unavailable.any { it in VERDICT_READERS }

internal val ServerHealth.singleTopProblem: Boolean
    get() = verdict.status == VerdictStatus.PROBLEM &&
        verdict.problemCount == 1 &&
        verdict.warningCount == 0 &&
        verdict.issues.isNotEmpty()

/** Plain-language headline for the verdict card and shareable health report. */
internal fun verdictHeadlineText(
    health: ServerHealth,
    cameraLabel: (String) -> String,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): UiText {
    val verdict = health.verdict
    return when (verdict.status) {
        VerdictStatus.OK -> uiText(
            if (health.partialOk) R.string.health_verdict_partial_ok else R.string.health_verdict_ok,
        )
        VerdictStatus.STARTING -> uiText(R.string.health_verdict_starting)
        VerdictStatus.UNKNOWN -> uiText(R.string.health_verdict_unknown)
        VerdictStatus.PROBLEM -> when {
            health.singleTopProblem -> uiText(
                R.string.health_verdict_single_problem,
                issueSentence(verdict.issues.first(), cameraLabel, nowMillis, zone),
            )
            verdict.problemCount > 0 && verdict.warningCount > 0 -> uiText(
                R.string.health_verdict_problems_and_warnings,
                uiPlural(R.plurals.health_verdict_problems, verdict.problemCount),
                uiPlural(R.plurals.health_verdict_warnings, verdict.warningCount),
            )
            else -> uiPlural(R.plurals.health_verdict_problems, verdict.problemCount.coerceAtLeast(1))
        }
        VerdictStatus.WARNING -> uiPlural(R.plurals.health_verdict_warnings, verdict.warningCount.coerceAtLeast(1))
    }
}

/** Optional supporting sentence beneath the verdict headline (starting grace or stale stats). */
internal fun verdictSublineText(health: ServerHealth): UiText? = when (health.verdict.status) {
    VerdictStatus.STARTING -> uiText(R.string.health_verdict_starting_detail)
    VerdictStatus.UNKNOWN -> {
        val age = health.statsAgeSeconds
        when {
            age != null && age >= 120L -> uiPlural(R.plurals.health_verdict_stale_minutes, (age / 60L).toInt().coerceAtLeast(2))
            age != null && age > 60L -> uiText(R.string.health_verdict_stale_just_over)
            else -> null
        }
    }
    else -> null
}

@Composable
private fun IssueRow(
    issue: HealthIssue,
    sentence: String,
    cameraLabel: (String) -> String,
    availableSections: Set<String>,
    onOpenCamera: (String) -> Unit,
    onFocusSection: (String) -> Unit,
) {
    val tint = if (issue.severity == IssueSeverity.PROBLEM) healthProblemColor() else healthWarnColor()
    val icon: ImageVector = if (issue.severity == IssueSeverity.PROBLEM) {
        Icons.Outlined.ErrorOutline
    } else {
        Icons.Outlined.WarningAmber
    }
    val severityLabel = stringResource(
        if (issue.severity == IssueSeverity.PROBLEM) R.string.health_status_problem else R.string.health_status_warning,
    )
    val cameraTarget = issue.scope?.takeIf { issue.kind == "camera" }
    val sectionTarget = issue.kind?.takeIf { it in availableSections }
    val clickAction: (() -> Unit)? = when {
        cameraTarget != null -> ({ onOpenCamera(cameraTarget) })
        sectionTarget != null -> ({ onFocusSection(sectionTarget) })
        else -> null
    }
    val clickLabel = when {
        cameraTarget != null -> stringResource(R.string.health_camera_open_action, cameraLabel(cameraTarget))
        sectionTarget != null -> sectionJumpLabel(sectionTarget)
        else -> null
    }
    val spoken = stringResource(R.string.health_camera_spoken, severityLabel, sentence)

    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (clickAction != null) {
                    Modifier.clickable(onClickLabel = clickLabel, onClick = clickAction)
                } else {
                    Modifier
                },
            )
            .semantics(mergeDescendants = true) { contentDescription = spoken }
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Text(
            sentence,
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.TextPrimary,
            modifier = Modifier.weight(1f),
        )
        if (clickAction != null) {
            Icon(
                Icons.Outlined.ChevronRight,
                contentDescription = null,
                tint = Palette.TextSecondary.copy(alpha = CHEVRON_MUTED_ALPHA),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun sectionJumpLabel(section: String): String {
    val name = when (section) {
        "storage" -> stringResource(R.string.set_health_storage)
        "detector" -> stringResource(R.string.health_detectors_section)
        else -> stringResource(R.string.health_system_section)
    }
    return stringResource(R.string.health_issue_jump_section, name)
}

@Composable
private fun FreshnessLine(updatedAtMillis: Long?, uptimeSeconds: Long?, nowMillis: Long) {
    val updatedVisual = updatedAtMillis?.let { formatFreshness(it, nowMillis, spoken = false).resolve() }
    val updatedSpoken = updatedAtMillis?.let { formatFreshness(it, nowMillis, spoken = true).resolve() }
    val uptimeVisual = uptimeSeconds?.let { seconds ->
        if (seconds < 60L) {
            stringResource(R.string.health_just_started)
        } else {
            stringResource(R.string.health_up_for, formatUptime(seconds).resolve())
        }
    }
    val uptimeSpoken = uptimeSeconds?.let { seconds ->
        if (seconds < 60L) {
            stringResource(R.string.health_just_started)
        } else {
            stringResource(R.string.health_up_for, formatSpokenUptime(seconds).resolve())
        }
    }

    val visual = when {
        updatedVisual != null && uptimeVisual != null -> stringResource(R.string.health_meta_pair, updatedVisual, uptimeVisual)
        updatedVisual != null -> updatedVisual
        uptimeVisual != null -> uptimeVisual
        else -> return
    }
    val spoken = when {
        updatedSpoken != null && uptimeSpoken != null -> stringResource(R.string.health_camera_spoken, updatedSpoken, uptimeSpoken)
        updatedSpoken != null -> updatedSpoken
        uptimeSpoken != null -> uptimeSpoken
        else -> visual
    }

    Text(
        visual,
        style = MaterialTheme.typography.bodySmall.merge(Tabular),
        color = Palette.TextSecondary,
        modifier = Modifier
            .padding(horizontal = 16.dp)
            .semantics { contentDescription = spoken },
    )
}

@Composable
private fun HealthBannerNote(text: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Outlined.Info, contentDescription = null, tint = Palette.TextSecondary, modifier = Modifier.size(16.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
    }
}

/** Loading skeleton shaped like the verdict card and rows beneath it. */
@Composable
internal fun HealthSkeleton() {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(96.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(Palette.Surface),
        )
        repeat(3) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(68.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Palette.Surface),
            )
        }
    }
}

private const val MAX_COLLAPSED_ISSUES = 3
private const val BADGE_TINT_ALPHA = 0.16f
private const val CHEVRON_MUTED_ALPHA = 0.45f

/** Sub-readers from `frigate/api/fork_app_health.py` whose failure can hide a verdict issue. */
private val VERDICT_READERS = setOf(
    "stats",
    "system_history",
    "recording_health",
    "go2rtc",
    "storage_usages",
    "notices",
)
