package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.CameraHealth
import com.jtn.frigateviewer.data.CameraHealthStatus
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
 * Unknown codes fall back cleanly so a newer server never breaks an older app.
 */
internal fun issueSentence(
    issue: HealthIssue,
    cameraLabel: (String) -> String,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): UiText {
    val scopeName = issue.scope?.let { scope ->
        if (issue.kind == "camera") cameraLabel(scope) else friendlyHealthName(scope)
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
    CameraHealthStatus.UNKNOWN -> uiText(R.string.health_camera_unknown)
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
    if (primary == "offline" || primary == "no_frames" || camera.outageSince != null) {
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

private fun fallbackIssue(severity: IssueSeverity, scopeName: String?): UiText = when {
    scopeName != null && severity == IssueSeverity.PROBLEM -> uiText(R.string.health_issue_unknown_problem_scoped, scopeName)
    scopeName != null -> uiText(R.string.health_issue_unknown_warning_scoped, scopeName)
    severity == IssueSeverity.PROBLEM -> uiText(R.string.health_issue_unknown_problem)
    else -> uiText(R.string.health_issue_unknown_warning)
}

private typealias IssueMapper = (HealthIssue, String?) -> UiText?

private val offlineIssue: IssueMapper = { _, name ->
    name?.let { uiText(R.string.health_issue_offline, it) } ?: uiText(R.string.health_issue_offline_generic)
}
private val lowFpsIssue: IssueMapper = { issue, name ->
    name?.let {
        issue.value?.let { v -> uiText(R.string.health_issue_low_fps_value, it, decimal(v)) }
            ?: uiText(R.string.health_issue_low_fps, it)
    }
}
private val skippingIssue: IssueMapper = { issue, name ->
    name?.let {
        issue.value?.let { v -> uiText(R.string.health_issue_skipping_value, it, v.roundToInt()) }
            ?: uiText(R.string.health_issue_skipping, it)
    }
}
private val unstableIssue: IssueMapper = { _, name -> name?.let { uiText(R.string.health_issue_unstable, it) } }
private val restartingIssue: IssueMapper = { issue, name ->
    name?.let {
        val count = issue.value?.roundToInt()?.coerceAtLeast(1)
        if (count != null) {
            UiText.Plural(R.plurals.health_issue_restarting_count, count, listOf(it, count))
        } else {
            uiText(R.string.health_issue_restarting, it)
        }
    }
}
private val recordingGapsIssue: IssueMapper = { issue, name ->
    name?.let {
        issue.value?.let { v -> uiText(R.string.health_issue_recording_gaps_value, it, v.roundToInt()) }
            ?: uiText(R.string.health_issue_recording_gaps, it)
    }
}
private val liveStreamDownIssue: IssueMapper = { _, name -> name?.let { uiText(R.string.health_issue_live_stream_down, it) } }
private val cameraNoStatsIssue: IssueMapper = { _, name ->
    name?.let { uiText(R.string.health_issue_camera_no_stats, it) } ?: uiText(R.string.health_issue_camera_no_stats_generic)
}
private val detectorSlowIssue: IssueMapper = { issue, name ->
    val label = name ?: friendlyHealthName("detector")
    issue.value?.let { uiText(R.string.health_issue_detector_slow_value, label, decimal(it)) }
        ?: uiText(R.string.health_issue_detector_slow, label)
}
private val detectorStuckIssue: IssueMapper = { _, name ->
    name?.let { uiText(R.string.health_issue_detector_stuck, it) } ?: uiText(R.string.health_issue_detector_stuck_generic)
}
private val detectorLoadIssue: IssueMapper = { issue, name ->
    val label = name ?: friendlyHealthName("detector")
    issue.value?.let { uiText(R.string.health_issue_detector_load_value, label, it.roundToInt()) }
        ?: uiText(R.string.health_issue_detector_load, label)
}
private val cpuHighIssue: IssueMapper = { issue, _ ->
    issue.value?.let { uiText(R.string.health_issue_cpu_high_value, it.roundToInt()) } ?: uiText(R.string.health_issue_cpu_high)
}
private val memoryHighIssue: IssueMapper = { issue, _ ->
    issue.value?.let { uiText(R.string.health_issue_memory_high_value, it.roundToInt()) } ?: uiText(R.string.health_issue_memory_high)
}
private val processDownIssue: IssueMapper = { _, name ->
    name?.let { uiText(R.string.health_issue_process_down, it) } ?: uiText(R.string.health_issue_process_down_generic)
}

private val ISSUE_MAPPERS: Map<String, IssueMapper> = mapOf(
    "offline" to offlineIssue,
    "camera_offline" to offlineIssue,
    "no_frames" to offlineIssue,
    "low_fps" to lowFpsIssue,
    "camera_low_fps" to lowFpsIssue,
    "skipping" to skippingIssue,
    "camera_skipping" to skippingIssue,
    "skipped_frames" to skippingIssue,
    "unstable" to unstableIssue,
    "camera_unstable" to unstableIssue,
    "poor_connection" to unstableIssue,
    "stalls" to unstableIssue,
    "restarting" to restartingIssue,
    "camera_restarting" to restartingIssue,
    "recording_gaps" to recordingGapsIssue,
    "camera_recording_gaps" to recordingGapsIssue,
    "live_stream_down" to liveStreamDownIssue,
    "stream_down" to liveStreamDownIssue,
    "camera_no_stats" to cameraNoStatsIssue,
    "no_stats" to cameraNoStatsIssue,
    "detector_slow" to detectorSlowIssue,
    "detector_inference_slow" to detectorSlowIssue,
    "detector_stuck" to detectorStuckIssue,
    "detector_load" to detectorLoadIssue,
    "detector_busy" to detectorLoadIssue,
    "detector_high_load" to detectorLoadIssue,
    "cpu_high" to cpuHighIssue,
    "system_cpu_high" to cpuHighIssue,
    "high_cpu" to cpuHighIssue,
    "memory_high" to memoryHighIssue,
    "system_memory_high" to memoryHighIssue,
    "mem_high" to memoryHighIssue,
    "high_memory" to memoryHighIssue,
    "retention_unmet" to { _, _ -> uiText(R.string.health_issue_retention_unmet) },
    "storage_critical" to { _, _ -> uiText(R.string.health_issue_storage_critical) },
    "recordings_critical" to { _, _ -> uiText(R.string.health_issue_storage_critical) },
    "storage_low" to { _, _ -> uiText(R.string.health_issue_storage_low) },
    "storage_capacity_low" to { _, _ -> uiText(R.string.health_issue_storage_low) },
    "recordings_low" to { _, _ -> uiText(R.string.health_issue_storage_low) },
    "disk_low" to { _, _ -> uiText(R.string.health_issue_storage_low) },
    "shm_too_low" to { _, _ -> uiText(R.string.health_issue_shm_too_low) },
    "shm_low" to { _, _ -> uiText(R.string.health_issue_shm_too_low) },
    "shm_full" to { _, _ -> uiText(R.string.health_issue_shm_too_low) },
    "go2rtc_unavailable" to { _, _ -> uiText(R.string.health_issue_go2rtc_down) },
    "go2rtc_down" to { _, _ -> uiText(R.string.health_issue_go2rtc_down) },
    "process_down" to processDownIssue,
    "process_not_running" to processDownIssue,
    "stats_stale" to { _, _ -> uiText(R.string.health_issue_stats_stale) },
)

private val unstableCam: (CameraHealth) -> UiText = { cam ->
    val stalls = cam.stallsLastHour ?: 0
    if (stalls > 0) {
        uiText(R.string.health_camera_unstable_detail, uiPlural(R.plurals.health_camera_stalls, stalls))
    } else {
        uiText(R.string.health_camera_unstable)
    }
}
private val skippingCam: (CameraHealth) -> UiText = { cam ->
    cam.skippedPct?.let { uiText(R.string.health_camera_skipping, it.roundToInt()) } ?: uiText(R.string.health_camera_skipping_plain)
}
private val liveDownCam: (CameraHealth) -> UiText = { uiText(R.string.health_camera_live_down) }

private val CAMERA_REASON_MAPPERS: Map<String, (CameraHealth) -> UiText> = mapOf(
    "recording_gaps" to { cam ->
        cam.recording?.coveragePercent?.let { uiText(R.string.health_camera_recording_gaps, it.roundToInt()) }
            ?: uiText(R.string.health_camera_recording_gaps_plain)
    },
    "unstable" to unstableCam,
    "poor_connection" to unstableCam,
    "stalls" to unstableCam,
    "low_fps" to { cam ->
        if (cam.cameraFps != null && cam.expectedFps != null && cam.expectedFps > 0.0) {
            uiText(R.string.health_camera_low_fps, decimal(cam.cameraFps), decimal(cam.expectedFps))
        } else {
            uiText(R.string.health_camera_low_fps_plain)
        }
    },
    "skipping" to skippingCam,
    "skipped_frames" to skippingCam,
    "restarting" to { cam -> uiPlural(R.plurals.health_camera_restarting, (cam.restarts24h ?: 1).coerceAtLeast(1)) },
    "live_stream_down" to liveDownCam,
    "stream_down" to liveDownCam,
    "camera_no_stats" to { uiText(R.string.health_camera_no_stats) },
    "no_stats" to { uiText(R.string.health_camera_no_stats) },
)
