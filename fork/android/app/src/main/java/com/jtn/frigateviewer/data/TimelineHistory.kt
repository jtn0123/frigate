package com.jtn.frigateviewer.data

import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

@Serializable
private data class RecordingDay(val day: String)

/** The camera's retained dates in the same time zone as the timeline. */
internal suspend fun FrigateApi.recordedDays(camera: String, zone: ZoneId): List<LocalDate> {
    val address = url("api").newBuilder().addPathSegment(camera).addPathSegments("recordings/summary")
        .addQueryParameter("timezone", zone.id).build()
    return getBody(address) { body ->
        val rows = json.decodeFromString<List<RecordingDay>>(body)
        try {
            rows.map { LocalDate.parse(it.day) }.distinct().sorted()
        } catch (e: DateTimeParseException) {
            throw SerializationException("Invalid recording date", e)
        }
    }
}

/** Event marks for a camera's selected day, oldest first for jumping between them. */
internal suspend fun FrigateApi.timelineEvents(camera: String, from: Long, end: Long): List<ReviewItem> {
    val address = url("api/review").newBuilder().addQueryParameter("cameras", camera)
        .addQueryParameter("after", from.toString()).addQueryParameter("before", end.toString())
        .addQueryParameter("limit", FrigateApi.REVIEW_LIMIT.toString()).build()
    return getBody(address) { json.decodeFromString<List<ReviewItem>>(it).sortedBy { row -> row.startTime } }
}

/** Whether [marks] filled the request's limit, so the day may have more events than are marked. */
internal fun marksCut(marks: List<ReviewItem>) = marks.size >= FrigateApi.REVIEW_LIMIT
