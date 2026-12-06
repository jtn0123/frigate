package com.jtn.frigateviewer.alerts

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.jtn.frigateviewer.data.ReviewItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** One opt-in, including reviews the server can return again across polling windows. */
@Serializable
data class AlertCursor(
    val enabledAtMs: Long,
    val objects: Set<String> = emptySet(),
    val enabledServerMs: Long? = null,
    val after: Long? = null,
    val seen: Set<String> = emptySet(),
    val postedAtMs: Long? = null,
    val latestId: String? = null,
) {
    fun due(serverNowMs: Long): Boolean = postedAtMs == null || serverNowMs - postedAtMs >= COOLDOWN_MS

    internal fun advance(camera: String, page: List<ReviewItem>, startedMs: Long, offsetMs: Long): AlertBatch {
        val serverStart = enabledServerMs ?: (enabledAtMs + offsetMs)
        val enabledAt = serverStart / MS_PER_SECOND.toDouble()
        val alerts = page.filter {
            it.camera == camera && it.isAlert && it.startTime >= enabledAt && (after == null || it.endTime == null || it.endTime > after)
        }.filter { item -> objects.isEmpty() || item.data.objects.any { it.removeSuffix("-verified") in objects } }.distinctBy { it.id }
        val fresh = alerts.filter { it.id !in seen }
        val latest = fresh.maxByOrNull { it.startTime }
        val boundary = (startedMs + offsetMs) / MS_PER_SECOND
        // A capped page can temporarily displace an ongoing segment. Keep its ID until an uncapped read.
        val retained = if (page.size >= PAGE_SIZE) seen else emptySet()
        val next = copy(
            after = boundary,
            enabledServerMs = serverStart,
            seen = retained + alerts.filter { it.endTime == null || it.endTime > boundary }.map { it.id },
            postedAtMs = if (latest != null) startedMs + offsetMs else postedAtMs,
            latestId = latest?.id ?: latestId,
        )
        return AlertBatch(next, fresh.size, page.size >= PAGE_SIZE, latest, offsetMs)
    }
}

internal data class AlertBatch(
    val next: AlertCursor,
    val count: Int,
    val capped: Boolean,
    val latest: ReviewItem?,
    val serverOffsetMs: Long,
)
internal const val PAGE_SIZE = 100
internal const val MS_PER_SECOND = 1000L
private const val COOLDOWN_MS = 5 * 60 * MS_PER_SECOND
private val selections = stringPreferencesKey("camera_alerts")

internal fun Preferences.cameraAlerts(): Map<String, AlertCursor> = this[selections]?.let {
    try {
        Json.decodeFromString<Map<String, AlertCursor>>(it)
    } catch (_: SerializationException) {
        emptyMap()
    }
}.orEmpty()

internal fun MutablePreferences.writeAlerts(alerts: Map<String, AlertCursor>) {
    if (alerts.isEmpty()) remove(selections) else this[selections] = Json.encodeToString(alerts)
}
