package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.CameraHealth
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.CameraPingHealth
import com.jtn.frigateviewer.data.DetectorHealth
import com.jtn.frigateviewer.data.DetectorStatus
import com.jtn.frigateviewer.data.HealthIssue
import com.jtn.frigateviewer.data.IssueSeverity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/** Wraps [sentence] with ", since <time>" (or ", since <day> at <time>" when on an earlier day). */
internal fun withSince(
    sentence: UiText,
    sinceEpochSeconds: Long?,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): UiText {
    val since = sinceEpochSeconds ?: return sentence
    val today: LocalDate = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val date = Instant.ofEpochSecond(since).atZone(zone).toLocalDate()
    val clock = formatTime(since.toDouble())
    return if (date == today) {
        uiText(R.string.health_since, sentence, clock)
    } else {
        uiText(R.string.health_since_day, sentence, dayLabel(date, today), clock)
    }
}

/**
 * Turns a [HealthIssue] into a plain-language sentence using string resources.
 * Maps the exact issue codes emitted by `frigate/fork/app_health.py`; future
 * unknown codes fall back cleanly to a generic sentence.
 */
internal fun issueSentence(
    issue: HealthIssue,
    cameraLabel: (String) -> String,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): UiText {
    val scopeName: UiText? = issue.scope?.let { scope ->
        if (issue.kind == "camera") UiText.Plain(cameraLabel(scope)) else friendlyHealthName(scope)
    }
    val code = issue.code.lowercase(Locale.ROOT)
    val base = ISSUE_MAPPERS[code]?.invoke(issue, scopeName) ?: fallbackIssue(issue.severity, scopeName)
    return withSince(base, issue.since, nowMillis, zone)
}

/** One-line plain summary for a camera row. */
internal fun cameraSummaryLine(
    camera: CameraHealth,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): UiText = when (camera.status) {
    CameraHealthStatus.DISABLED -> uiText(R.string.health_camera_disabled)
    CameraHealthStatus.STARTING -> uiText(R.string.health_camera_starting)
    CameraHealthStatus.UNKNOWN -> if ("no_stats" in camera.reasons) {
        uiText(R.string.health_camera_no_stats)
    } else {
        uiText(R.string.health_camera_unknown)
    }
    CameraHealthStatus.OK -> healthyCameraLine(camera)
    CameraHealthStatus.PROBLEM, CameraHealthStatus.WARNING -> troubledCameraLine(camera, nowMillis, zone)
}

private fun healthyCameraLine(camera: CameraHealth): UiText {
    val base = when {
        camera.cameraFps != null && camera.expectedFps != null && camera.expectedFps > 0.0 ->
            uiText(R.string.health_camera_working_fps, decimal(camera.cameraFps), decimal(camera.expectedFps))
        camera.cameraFps != null -> uiText(R.string.health_camera_working_fps_only, decimal(camera.cameraFps))
        else -> uiText(R.string.health_camera_working)
    }
    return if (camera.recordEnabled == true) uiText(R.string.health_camera_working_recording, base) else base
}

private fun troubledCameraLine(camera: CameraHealth, nowMillis: Long, zone: ZoneId): UiText {
    val primary = camera.reasons.firstOrNull()?.lowercase(Locale.ROOT)
    if (primary == "offline" || camera.outageSince != null) {
        return offlineCameraLine(camera.outageSince, nowMillis, zone)
    }
    return CAMERA_REASON_MAPPERS[primary]?.invoke(camera)
        ?: uiText(if (camera.status == CameraHealthStatus.PROBLEM) R.string.health_status_problem else R.string.health_status_warning)
}

private fun offlineCameraLine(since: Long?, nowMillis: Long, zone: ZoneId): UiText {
    if (since == null) return uiText(R.string.health_camera_offline)
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val date = Instant.ofEpochSecond(since).atZone(zone).toLocalDate()
    val clock = formatTime(since.toDouble())
    return if (date == today) {
        uiText(R.string.health_camera_offline_since, clock)
    } else {
        uiText(R.string.health_since_day, uiText(R.string.health_camera_offline), dayLabel(date, today), clock)
    }
}

/**
 * Plain-language summary line for a detector row, combining server status,
 * active detector issues, and numbers so a stuck or starting detector is never mislabeled.
 */
internal fun detectorDetailLine(detector: DetectorHealth, issues: List<HealthIssue> = emptyList()): UiText {
    val scoped = issues.filter { it.kind == "detector" && it.scope == detector.name }
    val ms = detector.inferenceMs
    return when {
        scoped.any { it.code == "detector_stuck" } -> uiText(R.string.health_detector_stopped)
        detector.status == DetectorStatus.STARTING -> uiText(R.string.health_detector_starting)
        ms == null || ms <= 0.0 -> uiText(R.string.health_detector_no_figure)
        else -> detectorSpeedWithExtras(detector, ms, scoped)
    }
}

private fun detectorSpeedWithExtras(detector: DetectorHealth, ms: Double, scoped: List<HealthIssue>): UiText {
    val msStr = decimal(ms)
    val baseStr = detector.baselineMs?.let { decimal(it) }
    val slowSeverity = detectorSlowSeverity(detector.status, scoped)
    val base = if (detector.status == DetectorStatus.UNKNOWN) {
        uiText(R.string.health_detector_neutral_ms, msStr)
    } else {
        val (plainRes, usualRes) = DETECTOR_SPEED_RESOURCES[slowSeverity]
            ?: (R.string.health_detector_fast to R.string.health_detector_fast_usual)
        if (baseStr != null) uiText(usualRes, msStr, baseStr) else uiText(plainRes, msStr)
    }
    val withLoad = detector.loadPercent?.let { uiText(R.string.health_detector_busy, base, it.roundToInt()) } ?: base
    return detector.temperature?.let { uiText(R.string.health_detector_temp, withLoad, it.roundToInt()) } ?: withLoad
}

private fun detectorSlowSeverity(status: DetectorStatus, scoped: List<HealthIssue>): IssueSeverity? {
    val slow = scoped.firstOrNull { it.code == "detector_slow" }
    if (slow != null || scoped.isNotEmpty()) return slow?.severity
    return when (status) {
        DetectorStatus.PROBLEM -> IssueSeverity.PROBLEM
        DetectorStatus.WARNING -> IssueSeverity.WARNING
        else -> null
    }
}

private val DETECTOR_SPEED_RESOURCES = mapOf(
    IssueSeverity.PROBLEM to (R.string.health_detector_very_slow to R.string.health_detector_very_slow_usual),
    IssueSeverity.WARNING to (R.string.health_detector_slow to R.string.health_detector_slow_usual),
)

/** Formats ping reachability, latency, and packet loss (server sends 0.0 to 1.0 share). */
internal fun pingDetailLine(ping: CameraPingHealth): UiText? {
    val lossPct = ping.loss?.let { (it * 100.0).roundToInt().coerceIn(0, 100) } ?: 0
    return when {
        ping.reachable == false -> uiText(R.string.health_detail_ping_unreachable)
        ping.ms != null && lossPct > 0 -> uiText(R.string.health_detail_ping_ms_loss, decimal(ping.ms), lossPct)
        ping.ms != null -> uiText(R.string.health_detail_ping_ms, decimal(ping.ms))
        ping.reachable == true -> uiText(R.string.health_detail_ping_ok)
        else -> null
    }
}

private fun fallbackIssue(severity: IssueSeverity, scopeName: UiText?): UiText = when {
    scopeName != null && severity == IssueSeverity.PROBLEM -> uiText(R.string.health_issue_unknown_problem_scoped, scopeName)
    scopeName != null -> uiText(R.string.health_issue_unknown_warning_scoped, scopeName)
    severity == IssueSeverity.PROBLEM -> uiText(R.string.health_issue_unknown_problem)
    else -> uiText(R.string.health_issue_unknown_warning)
}

private typealias IssueMapper = (HealthIssue, UiText?) -> UiText?

/** Exact issue codes emitted by `frigate/fork/app_health.py` (excluding removed `live_stream_down` and `camera_no_stats`). */
private val ISSUE_MAPPERS: Map<String, IssueMapper> = mapOf(
    "stats_unavailable" to { _, _ -> uiText(R.string.health_issue_stats_unavailable) },
    "stats_stale" to { _, _ -> uiText(R.string.health_issue_stats_stale) },
    "go2rtc_unavailable" to { _, _ -> uiText(R.string.health_issue_go2rtc_unavailable) },
    "retention_unmet" to { _, _ -> uiText(R.string.health_issue_retention_unmet) },
    "storage_low" to { _, _ -> uiText(R.string.health_issue_storage_low) },
    "storage_below_retention" to { _, _ -> uiText(R.string.health_issue_storage_below_retention) },
    "shm_too_low" to { _, _ -> uiText(R.string.health_issue_shm_too_low) },
    "detector_stuck" to { _, name ->
        name?.let { uiText(R.string.health_issue_detector_stuck, it) } ?: uiText(R.string.health_issue_detector_stuck_generic)
    },
    "detector_slow" to { issue, name ->
        val label = name ?: uiText(R.string.health_name_detector_generic)
        issue.value?.let { uiText(R.string.health_issue_detector_slow_value, label, decimal(it)) }
            ?: uiText(R.string.health_issue_detector_slow, label)
    },
    "detector_high_load" to { issue, name ->
        val label = name ?: uiText(R.string.health_name_detector_generic)
        issue.value?.let { uiText(R.string.health_issue_detector_high_load_value, label, it.roundToInt()) }
            ?: uiText(R.string.health_issue_detector_high_load, label)
    },
    "offline" to { _, name ->
        name?.let { uiText(R.string.health_issue_offline, it) } ?: uiText(R.string.health_issue_offline_generic)
    },
    "recording_gaps" to { issue, name ->
        name?.let {
            issue.value?.let { v -> uiText(R.string.health_issue_recording_gaps_value, it, v.roundToInt()) }
                ?: uiText(R.string.health_issue_recording_gaps, it)
        }
    },
    "system_cpu_high" to { issue, _ ->
        issue.value?.let { uiText(R.string.health_issue_system_cpu_high_value, it.roundToInt()) }
            ?: uiText(R.string.health_issue_system_cpu_high)
    },
    "system_mem_high" to { issue, _ ->
        issue.value?.let { uiText(R.string.health_issue_system_mem_high_value, it.roundToInt()) }
            ?: uiText(R.string.health_issue_system_mem_high)
    },
    "low_fps" to { issue, name ->
        name?.let {
            issue.value?.let { v -> uiText(R.string.health_issue_low_fps_value, it, decimal(v)) }
                ?: uiText(R.string.health_issue_low_fps, it)
        }
    },
    "skipping" to { issue, name ->
        name?.let {
            issue.value?.let { v -> uiText(R.string.health_issue_skipping_value, it, v.roundToInt()) }
                ?: uiText(R.string.health_issue_skipping, it)
        }
    },
    "unstable" to { _, name -> name?.let { uiText(R.string.health_issue_unstable, it) } },
    "restarting" to { issue, name ->
        name?.let {
            val count = issue.value?.roundToInt()?.coerceAtLeast(1)
            if (count != null) {
                UiText.Plural(R.plurals.health_issue_restarting_count, count, listOf(it, count))
            } else {
                uiText(R.string.health_issue_restarting, it)
            }
        }
    },
    "model_download_failed" to { issue, _ ->
        val model = issue.scope
            ?.trim()
            ?.substringBeforeLast('/')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (model != null) {
            uiText(R.string.health_issue_model_download_failed_scoped, model)
        } else {
            uiText(R.string.health_issue_model_download_failed)
        }
    },
    "object_processing_behind" to { _, _ -> uiText(R.string.health_issue_object_processing_behind) },
    "recording_video_integrity" to { _, name ->
        name?.let { uiText(R.string.health_issue_recording_video_integrity, it) }
            ?: uiText(R.string.health_issue_recording_video_integrity_generic)
    },
    "recording_audio_integrity" to { _, name ->
        name?.let { uiText(R.string.health_issue_recording_audio_integrity, it) }
            ?: uiText(R.string.health_issue_recording_audio_integrity_generic)
    },
    "failed_login" to { issue, _ ->
        val count = issue.value?.roundToInt()?.takeIf { it > 0 }
        if (count != null) {
            uiPlural(R.plurals.health_issue_failed_login_count, count)
        } else {
            uiText(R.string.health_issue_failed_login)
        }
    },
)

private val CAMERA_REASON_MAPPERS: Map<String, (CameraHealth) -> UiText> = mapOf(
    "recording_gaps" to { cam ->
        cam.recording?.coveragePercent?.let { uiText(R.string.health_camera_recording_gaps, it.roundToInt()) }
            ?: uiText(R.string.health_camera_recording_gaps_plain)
    },
    "unstable" to { cam ->
        val freezes = cam.stallsLastHour ?: 0
        if (freezes > 0) {
            uiText(R.string.health_camera_unstable_detail, uiPlural(R.plurals.health_camera_freezes, freezes))
        } else {
            uiText(R.string.health_camera_unstable)
        }
    },
    "low_fps" to { cam ->
        if (cam.cameraFps != null && cam.expectedFps != null && cam.expectedFps > 0.0) {
            uiText(R.string.health_camera_low_fps, decimal(cam.cameraFps), decimal(cam.expectedFps))
        } else {
            uiText(R.string.health_camera_low_fps_plain)
        }
    },
    "skipping" to { cam ->
        cam.skippedPct?.let { uiText(R.string.health_camera_skipping, it.roundToInt()) }
            ?: uiText(R.string.health_camera_skipping_plain)
    },
    "restarting" to { cam -> uiPlural(R.plurals.health_camera_restarting, (cam.restarts24h ?: 1).coerceAtLeast(1)) },
)
