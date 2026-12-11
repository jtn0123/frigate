package com.jtn.frigateviewer.data

import java.net.HttpURLConnection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

/** Time range accepted by `GET /api/fork/app/health/history`. */
enum class HealthHistoryRange(val wire: String) {
    ONE_HOUR("1h"),
    TWENTY_FOUR_HOURS("24h"),
    SEVEN_DAYS("7d"),
    ;

    companion object {
        fun fromWire(value: String?): HealthHistoryRange = when (value?.lowercase()) {
            "1h" -> ONE_HOUR
            "7d" -> SEVEN_DAYS
            else -> TWENTY_FOUR_HOURS
        }
    }
}

/** Availability status reported by `GET /api/fork/app/health/history`. */
enum class HealthHistoryStatus {
    OK,
    DISABLED,
    UNAVAILABLE,
    ;

    companion object {
        fun fromWire(value: String?): HealthHistoryStatus = when (value?.lowercase()) {
            "ok" -> OK
            "disabled" -> DISABLED
            else -> UNAVAILABLE
        }
    }
}

/**
 * Bucketed history series for Server health sparklines. Each series holds at most
 * [MAX_POINTS] cells where `null` represents missing data (a gap, never zero).
 */
data class HealthHistory(
    val status: HealthHistoryStatus,
    val range: HealthHistoryRange,
    val start: Long? = null,
    val cellSeconds: Int? = null,
    val cpu: List<Double?> = emptyList(),
    val mem: List<Double?> = emptyList(),
    val detectorInferenceMs: Map<String, List<Double?>> = emptyMap(),
    val storageFreeMb: List<Double?> = emptyList(),
) {
    val isAvailable: Boolean
        get() = status == HealthHistoryStatus.OK

    /** True when at least one plotted series has enough non-null points to draw a sparkline. */
    fun hasAnySparkline(detectorNames: Collection<String>): Boolean {
        if (!isAvailable) return false
        val hasSystem = cpu.hasEnoughPoints() || mem.hasEnoughPoints()
        return hasSystem || detectorNames.any { name -> detectorInferenceMs[name].hasEnoughPoints() }
    }

    companion object {
        const val MIN_SPARKLINE_POINTS = 3
        const val MAX_POINTS = 48

        fun unavailable(range: HealthHistoryRange): HealthHistory = HealthHistory(
            status = HealthHistoryStatus.UNAVAILABLE,
            range = range,
        )
    }
}

/**
 * Bucketed server health history for sparklines. A 404 from an older server
 * degrades to an unavailable history rather than failing.
 */
suspend fun FrigateApi.healthHistory(range: HealthHistoryRange = HealthHistoryRange.TWENTY_FOUR_HOURS): HealthHistory {
    val target = url("api/fork/app/health/history").newBuilder()
        .addQueryParameter("range", range.wire)
        .build()
    return try {
        getBody(target) { body -> parseHealthHistory(body, fallbackRange = range) }
    } catch (e: HttpException) {
        if (e.code != HttpURLConnection.HTTP_NOT_FOUND) throw e
        HealthHistory.unavailable(range)
    }
}

/** Asks Frigate to restart (admin only). Sent as one-shot so OkHttp never auto-retries it. */
suspend fun FrigateApi.restart() {
    val once = object : RequestBody() {
        override fun contentType() = null
        override fun contentLength() = 0L
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) = Unit
    }
    call(Request.Builder().url(url("api/restart")).post(once).build()) {}
}

/**
 * Parses `GET /api/fork/app/health/history` defensively: unknown keys are ignored,
 * any missing or malformed block degrades to empty lists, and non-numeric cells become null.
 */
fun parseHealthHistory(
    historyJson: String,
    fallbackRange: HealthHistoryRange = HealthHistoryRange.TWENTY_FOUR_HOURS,
): HealthHistory {
    val root = Json.parseToJsonElement(historyJson) as? JsonObject ?: return HealthHistory.unavailable(fallbackRange)
    val status = HealthHistoryStatus.fromWire(root["status"].text())
    val range = root["range"].text()?.let(HealthHistoryRange::fromWire) ?: fallbackRange
    val series = root["series"] as? JsonObject
    val system = series?.get("system") as? JsonObject
    val detectors = series?.get("detectors") as? JsonObject
    val storage = series?.get("storage") as? JsonObject

    val detectorSeries = buildMap {
        detectors?.forEach { (name, element) ->
            val obj = element as? JsonObject ?: return@forEach
            val values = obj["inference_ms"].doubleSeries()
            if (values.isNotEmpty()) put(name, values)
        }
    }

    return HealthHistory(
        status = status,
        range = range,
        start = root["start"].finiteDouble()?.toLong(),
        cellSeconds = root["cell_seconds"].finiteDouble()?.toInt(),
        cpu = system?.get("cpu").doubleSeries(),
        mem = system?.get("mem").doubleSeries(),
        detectorInferenceMs = detectorSeries,
        storageFreeMb = storage?.get("free_mb").doubleSeries(),
    )
}

private fun List<Double?>?.hasEnoughPoints(): Boolean =
    this != null && count { it != null && it.isFinite() } >= HealthHistory.MIN_SPARKLINE_POINTS

private fun JsonElement?.doubleSeries(): List<Double?> {
    val array = this as? JsonArray ?: return emptyList()
    return array.takeLast(HealthHistory.MAX_POINTS).map { element ->
        if (element is JsonNull) null else element.finiteDouble()
    }
}

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonElement?.finiteDouble(): Double? =
    (this as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
