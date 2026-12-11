package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.CameraHealth
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.DayCellState
import com.jtn.frigateviewer.data.DetectorHealth
import com.jtn.frigateviewer.data.DetectorStatus
import com.jtn.frigateviewer.data.HealthService
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/** Sorts cameras with problems first, warnings next, healthy, then disabled; ties broken by friendly label. */
internal fun sortCamerasForHealth(cameras: List<CameraHealth>, cameraLabel: (String) -> String): List<CameraHealth> =
    cameras.sortedWith(
        compareBy<CameraHealth>(
            { CAMERA_SORT_ORDER[it.status] ?: Int.MAX_VALUE },
            { cameraLabel(it.name).lowercase(Locale.getDefault()) },
        ),
    )

/** Turns a technical config key like "intel-qsv" or "go2rtc" into a readable title. */
internal fun friendlyHealthName(raw: String): String = FRIENDLY_NAMES[raw.lowercase(Locale.ROOT)]
    ?: raw.replace('_', ' ').replace('-', ' ').replaceFirstChar { it.titlecase(Locale.getDefault()) }

/** "3d 4h", "5h 12m" or "8m". */
internal fun formatUptime(seconds: Long): UiText {
    val safe = seconds.coerceAtLeast(0L)
    val days = safe / 86_400
    val hours = safe % 86_400 / 3_600
    val minutes = safe % 3_600 / 60
    return when {
        days > 0 -> uiText(R.string.set_uptime_days, days, hours)
        hours > 0 -> uiText(R.string.set_uptime_hours, hours, minutes)
        else -> uiText(R.string.set_uptime_minutes, minutes)
    }
}

/** "3 days 4 hours", "5 hours 12 minutes" or "8 minutes", for TalkBack. */
internal fun formatSpokenUptime(seconds: Long): UiText {
    val safe = seconds.coerceAtLeast(0L)
    val days = (safe / 86_400).toInt()
    val hours = (safe % 86_400 / 3_600).toInt()
    val minutes = (safe % 3_600 / 60).toInt()
    return when {
        days > 0 && hours > 0 -> uiText(
            R.string.health_spoken_two_units,
            uiPlural(R.plurals.health_spoken_days, days),
            uiPlural(R.plurals.health_spoken_hours, hours),
        )
        days > 0 -> uiPlural(R.plurals.health_spoken_days, days)
        hours > 0 && minutes > 0 -> uiText(
            R.string.health_spoken_two_units,
            uiPlural(R.plurals.health_spoken_hours, hours),
            uiPlural(R.plurals.health_spoken_minutes, minutes),
        )
        hours > 0 -> uiPlural(R.plurals.health_spoken_hours, hours)
        else -> uiPlural(R.plurals.health_spoken_minutes, minutes)
    }
}

/** "Updated just now", "Updated 5 s ago", "Updated 2 m ago", or "Updated 1 h ago". */
internal fun formatFreshness(updatedAtMillis: Long, nowMillis: Long, spoken: Boolean = false): UiText {
    val seconds = ((nowMillis - updatedAtMillis) / 1000L).coerceAtLeast(0L)
    return when {
        seconds < 5 -> uiText(R.string.health_updated_just_now)
        seconds < 60 -> uiPlural(
            if (spoken) R.plurals.health_updated_seconds_spoken else R.plurals.health_updated_seconds,
            seconds.toInt(),
        )
        seconds < 3_600 -> uiPlural(
            if (spoken) R.plurals.health_updated_minutes_spoken else R.plurals.health_updated_minutes,
            (seconds / 60).toInt(),
        )
        else -> uiPlural(
            if (spoken) R.plurals.health_updated_hours_spoken else R.plurals.health_updated_hours,
            (seconds / 3_600).toInt(),
        )
    }
}

/** Summarizes a camera's 24-hour strip for TalkBack; null when there is no history. */
internal fun dayStripDescription(states: List<DayCellState>): UiText? {
    val active = states.filter { it != DayCellState.NONE }
    if (active.isEmpty()) return null
    val offline = active.count { it == DayCellState.OFFLINE }
    val degraded = active.count { it == DayCellState.DEGRADED }
    return when {
        offline == 0 && degraded == 0 -> uiText(R.string.health_strip_all_ok)
        offline > 0 && degraded > 0 -> uiText(
            R.string.health_strip_both,
            uiPlural(R.plurals.health_strip_offline_hours, offline),
            uiPlural(R.plurals.health_strip_degraded_hours, degraded),
        )
        offline > 0 -> uiPlural(R.plurals.health_strip_offline_hours, offline)
        else -> uiPlural(R.plurals.health_strip_degraded_hours, degraded)
    }
}

/** Plain-language summary line for a detector row. */
internal fun detectorDetailLine(detector: DetectorHealth): UiText {
    val ms = detector.inferenceMs ?: return uiText(R.string.health_detector_no_figure)
    val msStr = decimal(ms)
    val baseStr = detector.baselineMs?.let { decimal(it) }
    val (plainRes, usualRes) = when (detector.status) {
        DetectorStatus.PROBLEM -> R.string.health_detector_very_slow to R.string.health_detector_very_slow_usual
        DetectorStatus.WARNING -> R.string.health_detector_slow to R.string.health_detector_slow_usual
        DetectorStatus.OK, DetectorStatus.UNKNOWN -> R.string.health_detector_fast to R.string.health_detector_fast_usual
    }
    var text = if (baseStr != null) uiText(usualRes, msStr, baseStr) else uiText(plainRes, msStr)
    detector.loadPercent?.let { load ->
        text = uiText(R.string.health_detector_busy, text, load.roundToInt())
    }
    detector.temperature?.let { temp ->
        text = uiText(R.string.health_detector_temp, text, temp.roundToInt())
    }
    return text
}

/** Informational version line using only `service.update` from the fork health endpoint. */
internal fun serviceVersionLine(service: HealthService): UiText? {
    val version = service.version ?: return null
    val update = service.update?.takeIf { it.hasUpdate } ?: return uiText(R.string.set_health_version, version)
    val tag = update.latestTag?.removePrefix("fork/")
    return when {
        !tag.isNullOrBlank() -> uiText(R.string.health_version_update_tag, version, tag)
        update.newerCount > 0 -> uiText(
            R.string.health_version_update_combined,
            version,
            uiPlural(R.plurals.health_version_update_count, update.newerCount),
        )
        else -> uiText(R.string.set_health_version, version)
    }
}

/** Formats a short missing-recording duration like "12m" or "1h 15m". */
internal fun formatShortDuration(seconds: Double): UiText {
    val total = seconds.toLong().coerceAtLeast(1L)
    val hours = total / 3_600
    val minutes = (total % 3_600) / 60
    return when {
        hours > 0 -> uiText(R.string.set_uptime_hours, hours, minutes)
        minutes > 0 -> uiText(R.string.set_uptime_minutes, minutes)
        else -> uiText(R.string.age_seconds, total)
    }
}

/** MiB as "512 MB", "3.4 GB" or "1.2 TB". */
internal fun size(mb: Double): UiText = when {
    mb >= MIB_PER_TIB -> uiText(R.string.set_size_tb, decimal(mb / MIB_PER_TIB))
    mb >= MIB_PER_GIB -> uiText(R.string.set_size_gb, decimal(mb / MIB_PER_GIB))
    else -> uiText(R.string.set_size_mb, mb.toLong().toString())
}

/** [value] to one decimal place, without a trailing zero, in [locale]'s digits: "3.5", or "3,5" in German. */
internal fun decimal(value: Double, locale: Locale = Locale.getDefault()): String = NumberFormat.getNumberInstance(locale).run {
    maximumFractionDigits = 1
    roundingMode = RoundingMode.HALF_UP
    format(value)
}

private val CAMERA_SORT_ORDER = mapOf(
    CameraHealthStatus.PROBLEM to 0,
    CameraHealthStatus.WARNING to 1,
    CameraHealthStatus.OK to 2,
    CameraHealthStatus.STARTING to 3,
    CameraHealthStatus.UNKNOWN to 4,
    CameraHealthStatus.DISABLED to 5,
)

private val FRIENDLY_NAMES = mapOf(
    "go2rtc" to "go2rtc",
    "coral" to "Coral",
    "cpu" to "CPU",
    "cpu1" to "CPU1",
    "cpu2" to "CPU2",
    "intel-qsv" to "Intel Quick Sync",
    "intel_qsv" to "Intel Quick Sync",
    "intel-vaapi" to "Intel VA-API",
    "intel_vaapi" to "Intel VA-API",
    "nvidia" to "NVIDIA GPU",
    "amd-vaapi" to "AMD VA-API",
    "amd_vaapi" to "AMD VA-API",
    "recordings" to "Recording",
    "recording" to "Recording",
    "embeddings" to "Embeddings",
    "audio_detector" to "Audio detector",
)

private const val MIB_PER_GIB = 1024.0
private const val MIB_PER_TIB = 1024.0 * 1024.0
