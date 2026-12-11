package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.AppPattern
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.RecordingsStorageHealth
import com.jtn.frigateviewer.data.ServerHealth
import java.text.DateFormat
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Builds a plain-text Server health summary suitable for the Android share sheet:
 * timestamp, server version, limited-view and cached-data notes when applicable, verdict,
 * restarts count, issues, storage/detectors/system summaries, and one line per camera.
 * Redacts any URLs, IP addresses, tokens, or command-line secrets.
 */
internal fun buildHealthReport(
    health: ServerHealth,
    cameraLabel: (String) -> String,
    resolve: (UiText) -> String,
    nowMillis: Long = System.currentTimeMillis(),
    cachedAtMillis: Long? = null,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val lines = mutableListOf<String>()
    val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
    lines += resolve(uiText(R.string.health_report_title))
    lines += resolve(uiText(R.string.health_report_generated, dateFormat.format(Date(nowMillis))))
    health.service.version?.takeIf { it.isNotBlank() }?.let { version ->
        lines += resolve(uiText(R.string.set_health_version, version))
    }
    val nonAdminRole = health.role != null && !health.role.equals("admin", ignoreCase = true)
    if (health.limited || nonAdminRole) {
        lines += resolve(uiText(R.string.health_viewer_limited))
    }
    cachedAtMillis?.let { cachedAt ->
        lines += resolve(uiText(R.string.health_report_cached, dateFormat.format(Date(cachedAt))))
    }
    val verdictText = resolve(verdictHeadlineText(health, cameraLabel, nowMillis, zone))
    lines += resolve(uiText(R.string.health_report_verdict, verdictText))
    verdictSublineText(health)?.let { subline ->
        lines += resolve(subline)
    }
    health.service.restarts24h?.takeIf { it >= 1 }?.let { restarts ->
        lines += resolve(uiPlural(R.plurals.health_system_restarts_last_day, restarts))
    }

    appendReportIssues(lines, health, cameraLabel, resolve, nowMillis, zone)
    appendReportOverview(lines, health, resolve, locale)
    appendReportCameras(lines, health, cameraLabel, resolve, nowMillis, zone)
    return sanitizeReportText(lines.joinToString("\n"))
}

private fun appendReportIssues(
    lines: MutableList<String>,
    health: ServerHealth,
    cameraLabel: (String) -> String,
    resolve: (UiText) -> String,
    nowMillis: Long,
    zone: ZoneId,
) {
    if (health.verdict.issues.isEmpty()) return
    lines += ""
    lines += resolve(uiText(R.string.health_report_issues_heading))
    health.verdict.issues.forEach { issue ->
        val sentence = resolve(issueSentence(issue, cameraLabel, nowMillis, zone))
        lines += resolve(uiText(R.string.health_report_bullet, sentence))
    }
}

private fun appendReportOverview(
    lines: MutableList<String>,
    health: ServerHealth,
    resolve: (UiText) -> String,
    locale: Locale,
) {
    val overview = mutableListOf<String>()
    health.storage?.recordings?.let { recordings ->
        val summary = recordingsSummaryForReport(recordings, resolve, locale)
        if (summary.isNotEmpty()) {
            overview += resolve(uiText(R.string.health_report_storage, summary))
        }
    }
    if (health.detectors.isNotEmpty()) {
        val summary = health.detectors.joinToString(", ") { det ->
            val name = resolve(friendlyHealthName(det.name))
            val detail = resolve(detectorDetailLine(det, health.verdict.issues))
            resolve(uiText(R.string.health_report_detector_item, name, detail))
        }
        overview += resolve(uiText(R.string.health_report_detectors, summary))
    }
    val systemParts = buildList {
        health.system?.cpuPercent?.let { add(resolve(uiText(R.string.health_report_cpu, it.roundToInt()))) }
        health.system?.memPercent?.let { add(resolve(uiText(R.string.health_report_memory, it.roundToInt()))) }
        health.service.uptimeSeconds?.let { seconds ->
            add(
                if (seconds < 60L) {
                    resolve(uiText(R.string.health_just_started))
                } else {
                    resolve(uiText(R.string.health_up_for, formatUptime(seconds)))
                },
            )
        }
    }
    if (systemParts.isNotEmpty()) {
        overview += resolve(uiText(R.string.health_report_system, systemParts.joinToString(" · ")))
    }
    if (overview.isNotEmpty()) {
        lines += ""
        lines += overview
    }
}

private fun appendReportCameras(
    lines: MutableList<String>,
    health: ServerHealth,
    cameraLabel: (String) -> String,
    resolve: (UiText) -> String,
    nowMillis: Long,
    zone: ZoneId,
) {
    val sortedCameras = sortCamerasForHealth(health.cameras, cameraLabel)
    if (sortedCameras.isEmpty()) return
    lines += ""
    lines += resolve(uiText(R.string.health_report_cameras_heading))
    sortedCameras.forEach { camera ->
        val summary = resolve(cameraSummaryLine(camera, nowMillis, zone))
        lines += resolve(uiText(R.string.health_report_camera_line, cameraLabel(camera.name), summary))
    }
}

private fun recordingsSummaryForReport(
    recordings: RecordingsStorageHealth,
    resolve: (UiText) -> String,
    locale: Locale,
): String {
    val parts = mutableListOf<String>()
    val configured = recordings.daysConfigured
    val capacity = recordings.daysCapacity
    if (recordings.retentionUnmet) {
        parts += if (configured != null && configured > 0.0) {
            val count = configured.roundToInt().coerceAtLeast(1)
            resolve(UiText.Plural(R.plurals.health_storage_retention_unmet_days, count, listOf(decimal(configured, locale))))
        } else {
            resolve(uiText(R.string.health_storage_retention_unmet_plain))
        }
    } else if (capacity != null) {
        parts += if (capacity < 1.0) {
            resolve(uiText(R.string.health_storage_holds_less_day))
        } else {
            val count = capacity.roundToInt().coerceAtLeast(1)
            resolve(UiText.Plural(R.plurals.health_storage_holds_days, count, listOf(decimal(capacity, locale))))
        }
    }
    if (recordings.usedMb != null && recordings.totalMb != null && recordings.totalMb > 0.0) {
        parts += resolve(formatStorageUsedOf(recordings.usedMb, recordings.totalMb, locale))
    }
    return parts.joinToString(" ")
}

/** Strips URLs (with or without credentials), IP addresses, and token-like values from report output. */
internal fun sanitizeReportText(text: String): String = text
    .replace(AppPattern.REPORT_URL.regex, REDACTED)
    .replace(AppPattern.REPORT_BEARER.regex, REDACTED)
    .replace(AppPattern.REPORT_SECRET_KV.regex, REDACTED)
    .replace(AppPattern.REPORT_JWT.regex, REDACTED)
    .replace(AppPattern.IPV4.regex, REDACTED)
    .replace(AppPattern.REPORT_IPV6.regex, REDACTED)

private const val REDACTED = "[redacted]"
