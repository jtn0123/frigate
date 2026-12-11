package com.jtn.frigateviewer.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Parses `GET /api/fork/app/health`. Missing blocks, null values, unknown status
 * strings and unknown issue codes degrade safely rather than failing the screen.
 */
fun parseHealth(healthJson: String): ServerHealth {
    val root = Json.parseToJsonElement(healthJson).jsonObject
    val serviceObj = root["service"] as? JsonObject
    val updateObj = serviceObj?.get("update") as? JsonObject
    val service = HealthService(
        uptimeSeconds = serviceObj?.get("uptime_seconds").number()?.toLong(),
        version = serviceObj?.get("version").text(),
        update = updateObj?.let { upd ->
            upd["status"].text()?.let { status ->
                ServiceUpdate(
                    status = status,
                    latestTag = upd["latest_tag"].text(),
                    newerCount = upd["newer_count"].number()?.toInt()?.coerceAtLeast(0) ?: 0,
                )
            }
        },
        restarts24h = serviceObj?.get("restarts_24h").number()?.toInt(),
    )
    return ServerHealth(
        generated = root["generated"].number()?.toLong(),
        statsAgeSeconds = root["stats_age_seconds"].number()?.toLong(),
        role = root["role"].text(),
        limited = root["limited"].bool() ?: false,
        verdict = parseVerdict(root["verdict"] as? JsonObject),
        service = service,
        cameras = (root["cameras"] as? JsonObject).entries(::parseCamera),
        detectors = (root["detectors"] as? JsonObject).entries { name, obj ->
            DetectorHealth(
                name = name,
                status = DetectorStatus.fromWire(obj["status"].text()),
                type = obj["type"].text(),
                inferenceMs = obj["inference_ms"].number(),
                baselineMs = obj["baseline_ms"].number(),
                loadPercent = obj["load_percent"].number(),
                cpuPercent = obj["cpu_percent"].number(),
                memPercent = obj["mem_percent"].number(),
                temperature = obj["temperature"].number(),
            )
        },
        system = (root["system"] as? JsonObject)?.let(::parseSystem),
        storage = (root["storage"] as? JsonObject)?.let(::parseStorage),
        unavailable = (root["unavailable"] as? JsonArray).orEmpty().mapNotNull { it.text() },
        isFallback = false,
    )
}

private fun parseVerdict(obj: JsonObject?): HealthVerdict {
    if (obj == null) {
        return HealthVerdict(VerdictStatus.UNKNOWN, problemCount = 0, warningCount = 0, issues = emptyList())
    }
    val issues = (obj["issues"] as? JsonArray).orEmpty().mapNotNull { element ->
        val issue = element as? JsonObject ?: return@mapNotNull null
        val code = issue["code"].text() ?: return@mapNotNull null
        HealthIssue(
            code = code,
            severity = IssueSeverity.fromWire(issue["severity"].text()),
            kind = issue["kind"].text(),
            scope = issue["scope"].text(),
            since = issue["since"].number()?.toLong(),
            value = issue["value"].number(),
            limit = issue["limit"].number(),
        )
    }.sortedBy { it.severity.ordinal }
    val counts = obj["counts"] as? JsonObject
    val problems = counts?.get("problem").number()?.toInt() ?: issues.count { it.severity == IssueSeverity.PROBLEM }
    val warnings = counts?.get("warning").number()?.toInt() ?: issues.count { it.severity == IssueSeverity.WARNING }
    return HealthVerdict(
        status = VerdictStatus.fromWire(obj["status"].text()),
        problemCount = problems.coerceAtLeast(0),
        warningCount = warnings.coerceAtLeast(0),
        issues = issues,
    )
}

private fun parseCamera(name: String, obj: JsonObject): CameraHealth {
    val enabled = obj["enabled"].bool() ?: true
    val rawStatus = CameraHealthStatus.fromWire(obj["status"].text())
    // Disabled cameras must never appear offline or in a problem state.
    val status = if (!enabled) CameraHealthStatus.DISABLED else rawStatus
    return CameraHealth(
        name = name,
        status = status,
        reasons = if (!enabled) emptyList() else (obj["reasons"] as? JsonArray).orEmpty().mapNotNull { it.text() },
        enabled = enabled,
        cameraFps = obj["camera_fps"].number(),
        expectedFps = obj["expected_fps"].number(),
        detectionFps = obj["detection_fps"].number(),
        skippedPct = obj["skipped_pct"].number(),
        droppedPct = obj["dropped_pct"].number(),
        detectEnabled = obj["detect_enabled"].bool(),
        recordEnabled = obj["record_enabled"].bool(),
        audioEnabled = obj["audio_enabled"].bool(),
        connectionQuality = obj["connection_quality"].text(),
        reconnectsLastHour = obj["reconnects_last_hour"].number()?.toInt(),
        stallsLastHour = obj["stalls_last_hour"].number()?.toInt(),
        outageSince = obj["outage_since"].number()?.toLong(),
        outages24h = obj["outages_24h"].number()?.toInt(),
        restarts24h = obj["restarts_24h"].number()?.toInt(),
        uptime24hPercent = obj["uptime_24h_percent"].number(),
        softwareDecoding = obj["software_decoding"].bool() ?: false,
        recording = (obj["recording"] as? JsonObject)?.let { rec ->
            CameraRecordingHealth(
                status = rec["status"].text(),
                coveragePercent = rec["coverage_percent"].number(),
                missingSeconds = rec["missing_seconds"].number(),
                longestGapSeconds = rec["longest_gap_seconds"].number(),
            )
        },
        stream = (obj["stream"] as? JsonObject)?.let { stream ->
            CameraStreamHealth(
                connected = stream["connected"].bool(),
                codecs = (stream["codecs"] as? JsonArray).orEmpty().mapNotNull { it.text() },
            )
        },
        ping = (obj["ping"] as? JsonObject)?.let { ping ->
            CameraPingHealth(reachable = ping["reachable"].bool(), ms = ping["ms"].number(), loss = ping["loss"].number())
        },
        audioDbfs = obj["audio_dbfs"].number(),
        states24h = (obj["states_24h"] as? JsonArray).orEmpty().mapNotNull { it.text() }.map(DayCellState::fromWire),
        cpuPercent = obj["cpu_percent"].number(),
        storage = (obj["storage"] as? JsonObject)?.let { st ->
            CameraStorageHealth(usedMb = st["used_mb"].number(), mbPerHour = st["mb_per_hour"].number())
        },
    )
}

private fun parseSystem(obj: JsonObject) = SystemHealth(
    cpuPercent = obj["cpu_percent"].number(),
    memPercent = obj["mem_percent"].number(),
    gpus = (obj["gpus"] as? JsonObject).entries { name, gpu ->
        GpuHealth(
            name = name,
            gpuPercent = gpu["gpu_percent"].number(),
            memPercent = gpu["mem_percent"].number(),
            temperature = gpu["temperature"].number(),
        )
    },
    processes = (obj["processes"] as? JsonObject).entries { name, proc ->
        ProcessHealth(
            name = name,
            running = proc["running"].bool(),
            cpuPercent = proc["cpu_percent"].number(),
            memPercent = proc["mem_percent"].number(),
        )
    },
    go2rtc = (obj["go2rtc"] as? JsonObject)?.let { Go2RtcHealth(available = it["available"].bool()) },
)

private fun parseStorage(obj: JsonObject) = HealthStorage(
    recordings = (obj["recordings"] as? JsonObject)?.let { rec ->
        RecordingsStorageHealth(
            totalMb = rec["total_mb"].number(),
            usedMb = rec["used_mb"].number(),
            freeMb = rec["free_mb"].number(),
            mbPerHour = rec["mb_per_hour"].number(),
            retentionUnmet = rec["retention_unmet"].bool() ?: false,
            daysCapacity = rec["days_capacity"].number(),
            daysConfigured = rec["days_configured"].number(),
            oldestRecording = rec["oldest_recording"].number()?.toLong(),
        )
    },
    shm = (obj["shm"] as? JsonObject)?.let { shm ->
        ShmStorageHealth(
            totalMb = shm["total_mb"].number(),
            usedMb = shm["used_mb"].number(),
            minMb = shm["min_mb"].number(),
            ok = shm["ok"].bool(),
        )
    },
)

private fun <T> JsonObject?.entries(read: (String, JsonObject) -> T): List<T> =
    this?.mapNotNull { (name, value) -> (value as? JsonObject)?.let { read(name, it) } }.orEmpty()

private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonElement?.number(): Double? = text()?.trim()?.removeSuffix("%")?.trim()?.toDoubleOrNull()

private fun JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.let {
    it.booleanOrNull ?: it.doubleOrNull?.let { num -> num != 0.0 }
}
