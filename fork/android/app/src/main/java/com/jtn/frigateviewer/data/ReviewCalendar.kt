package com.jtn.frigateviewer.data

import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

internal data class DayWindow(val after: Long, val before: Long) {
    fun contains(item: ReviewItem) = item.startTime >= after && item.startTime < before

    companion object {
        fun of(day: LocalDate, zone: ZoneId) = DayWindow(
            day.atStartOfDay(zone).toEpochSecond(),
            day.plusDays(1).atStartOfDay(zone).toEpochSecond(),
        )
    }
}

@Serializable
internal data class DayCounts(
    @SerialName("total_alert") val alerts: Int = 0,
    @SerialName("total_detection") val detections: Int = 0,
) {
    fun count(severity: Severity) = when (severity) {
        Severity.ALERT -> alerts
        Severity.DETECTION -> detections
        Severity.ALL -> alerts + detections
    }
}

internal suspend fun FrigateApi.dayCounts(zone: ZoneId, camera: String?): Map<LocalDate, DayCounts> {
    val url = url("api/review/summary").newBuilder().addQueryParameter("timezone", zone.id)
        .apply { camera?.let { addQueryParameter("cameras", it) } }.build()
    val summary = getJson<JsonObject>(url)
    return buildMap {
        for ((key, counts) in summary) {
            val day = try {
                LocalDate.parse(key)
            } catch (_: DateTimeParseException) {
                continue
            }
            put(day, json.decodeFromJsonElement(DayCounts.serializer(), counts))
        }
    }
}

/** The recorder reports retained days across the cameras the current user can see. */
internal suspend fun FrigateApi.reviewRecordingDays(zone: ZoneId, camera: String?): List<LocalDate> {
    val url = url("api/recordings/summary").newBuilder().addQueryParameter("timezone", zone.id)
        .apply { camera?.let { addQueryParameter("cameras", it) } }.build()
    return getJson<Map<String, Boolean>>(url).filterValues { it }.keys.mapNotNull {
        try {
            LocalDate.parse(it)
        } catch (_: DateTimeParseException) {
            null
        }
    }.sorted()
}
