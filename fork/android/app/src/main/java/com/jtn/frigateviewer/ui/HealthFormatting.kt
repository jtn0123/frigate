package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.CameraHealth
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.DayCellState
import com.jtn.frigateviewer.data.HealthService
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

/** Sorts cameras to match the server order: problems, warnings, starting, unknown, healthy, disabled. */
internal fun sortCamerasForHealth(cameras: List<CameraHealth>, cameraLabel: (String) -> String): List<CameraHealth> =
    cameras.sortedWith(
        compareBy<CameraHealth>(
            { CAMERA_SORT_ORDER[it.status] ?: Int.MAX_VALUE },
            { cameraLabel(it.name).lowercase(Locale.getDefault()) },
        ),
    )

/** Turns a technical config key like "intel-qsv", "cpu1", or "recording" into a localized readable title. */
internal fun friendlyHealthName(raw: String): UiText {
    val key = raw.lowercase(Locale.ROOT)
    val cpuLabel = if (key == "cpu") {
        "CPU"
    } else if (key.startsWith("cpu")) {
        val rest = raw.drop("cpu".length)
        when {
            rest.all(Char::isDigit) -> "CPU $rest"
            rest[0] == '_' || rest[0] == '-' || rest[0] == ' ' -> {
                val tail = rest.drop(1).replace('_', ' ').replace('-', ' ').trim()
                if (tail.isEmpty()) "CPU" else "CPU $tail"
            }
            else -> null
        }
    } else {
        null
    }
    return FRIENDLY_NAME_RESOURCES[key]?.let(::uiText)
        ?: FRIENDLY_BRAND_NAMES[key]?.let(UiText::Plain)
        ?: cpuLabel?.let(UiText::Plain)
        ?: UiText.Plain(raw.replace('_', ' ').replace('-', ' ').replaceFirstChar { it.titlecase(Locale.getDefault()) })
}

/** "3d 4h", "5h 12m", "8m", or "Just started" under one minute. */
internal fun formatUptime(seconds: Long): UiText {
    val safe = seconds.coerceAtLeast(0L)
    if (safe < 60L) return uiText(R.string.health_just_started)
    val days = safe / 86_400
    val hours = safe % 86_400 / 3_600
    val minutes = safe % 3_600 / 60
    return when {
        days > 0 -> uiText(R.string.set_uptime_days, days, hours)
        hours > 0 -> uiText(R.string.set_uptime_hours, hours, minutes)
        else -> uiText(R.string.set_uptime_minutes, minutes)
    }
}

/** "3 days 4 hours", "5 hours 12 minutes", "8 minutes", or "Just started", for TalkBack. */
internal fun formatSpokenUptime(seconds: Long): UiText {
    val safe = seconds.coerceAtLeast(0L)
    if (safe < 60L) return uiText(R.string.health_just_started)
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
            uiPlural(R.plurals.health_strip_unstable_hours, degraded),
        )
        offline > 0 -> uiPlural(R.plurals.health_strip_offline_hours, offline)
        else -> uiPlural(R.plurals.health_strip_unstable_hours, degraded)
    }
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

/** Formats a used/total storage pair in consistent units ("1.0 TB of 1.0 TB used.", never "1,000 GB of 1 TB"). */
internal fun formatStorageUsedOf(usedMb: Double, totalMb: Double, locale: Locale = Locale.getDefault()): UiText =
    if (totalMb >= MIB_PER_TIB && usedMb >= TB_BOUNDARY_MIB) {
        uiText(
            R.string.health_storage_used_of,
            uiText(R.string.set_size_tb, decimal(usedMb / MIB_PER_TIB, locale, minFractionDigits = 1)),
            uiText(R.string.set_size_tb, decimal(totalMb / MIB_PER_TIB, locale, minFractionDigits = 1)),
        )
    } else {
        uiText(R.string.health_storage_used_of, size(usedMb), size(totalMb))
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

/** [value] to one decimal place in [locale]'s digits: "3.5", or "3,5" in German. */
internal fun decimal(value: Double, locale: Locale = Locale.getDefault(), minFractionDigits: Int = 0): String =
    NumberFormat.getNumberInstance(locale).run {
        minimumFractionDigits = minFractionDigits
        maximumFractionDigits = 1
        roundingMode = RoundingMode.HALF_UP
        format(value)
    }

private val CAMERA_SORT_ORDER = mapOf(
    CameraHealthStatus.PROBLEM to 0,
    CameraHealthStatus.WARNING to 1,
    CameraHealthStatus.STARTING to 2,
    CameraHealthStatus.UNKNOWN to 3,
    CameraHealthStatus.OK to 4,
    CameraHealthStatus.DISABLED to 5,
)

private val FRIENDLY_NAME_RESOURCES = mapOf(
    "intel-qsv" to R.string.health_name_intel_qsv,
    "intel_qsv" to R.string.health_name_intel_qsv,
    "intel-vaapi" to R.string.health_name_intel_vaapi,
    "intel_vaapi" to R.string.health_name_intel_vaapi,
    "nvidia" to R.string.health_name_nvidia_gpu,
    "amd-vaapi" to R.string.health_name_amd_vaapi,
    "amd_vaapi" to R.string.health_name_amd_vaapi,
    "recordings" to R.string.health_name_recording,
    "recording" to R.string.health_name_recording,
    "embeddings" to R.string.health_name_embeddings,
    "audio_detector" to R.string.health_name_audio_detector,
)

private val FRIENDLY_BRAND_NAMES = mapOf(
    "go2rtc" to "go2rtc",
    "coral" to "Coral",
)

private const val MIB_PER_GIB = 1024.0
private const val MIB_PER_TIB = 1024.0 * 1024.0
private const val TB_BOUNDARY_MIB = 1000.0 * MIB_PER_GIB
