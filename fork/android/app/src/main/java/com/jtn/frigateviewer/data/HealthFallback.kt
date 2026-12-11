package com.jtn.frigateviewer.data

import java.net.HttpURLConnection

/**
 * Remembers a 404 on `GET /api/fork/app/health` for the current session so older
 * or upstream servers are not probed with a 404 on every 15-second poll, while
 * still re-probing at most once every 10 minutes in case the server is upgraded.
 */
class HealthFallback(private val nowMillis: () -> Long = System::currentTimeMillis) {
    @Volatile
    private var skipUntilMillis: Long? = null

    internal fun shouldSkipEndpoint(): Boolean = skipUntilMillis?.let { nowMillis() < it } ?: false

    internal fun noteNotFound() {
        skipUntilMillis = nowMillis() + FALLBACK_REPROBE_MS
    }

    internal fun noteAvailable() {
        skipUntilMillis = null
    }

    fun reset() {
        skipUntilMillis = null
    }
}

/** Ready-made server health summary, falling back to `/api/stats` on 404 for older or upstream servers. */
suspend fun FrigateApi.health(
    cameraEnabled: Map<String, Boolean>? = null,
    allowedCameras: Set<String>? = null,
    endpointFallback: HealthFallback? = null,
): ServerHealth {
    if (endpointFallback?.shouldSkipEndpoint() == true) {
        return healthFromStats(stats(), cameraEnabled = cameraEnabled, allowedCameras = allowedCameras)
    }
    return try {
        getBody(url("api/fork/app/health"), parse = ::parseHealth).also { endpointFallback?.noteAvailable() }
    } catch (e: HttpException) {
        if (e.code != HttpURLConnection.HTTP_NOT_FOUND) throw e
        endpointFallback?.noteNotFound()
        healthFromStats(stats(), cameraEnabled = cameraEnabled, allowedCameras = allowedCameras)
    }
}

/**
 * Derives a reduced [ServerHealth] locally from `/api/stats` when the server
 * returns 404 for `/api/fork/app/health` (an older or upstream Frigate).
 * Applies the same status thresholds as the server endpoint where the data exists,
 * without comparing the phone's clock against the server's clock.
 */
fun healthFromStats(
    stats: ServerStats,
    cameraEnabled: Map<String, Boolean>? = null,
    allowedCameras: Set<String>? = null,
): ServerHealth {
    val starting = stats.uptimeSeconds != null && stats.uptimeSeconds < STARTUP_GRACE_SECONDS
    val issues = mutableListOf<HealthIssue>()

    val visibleStatsCameras = if (allowedCameras != null) {
        stats.cameras.filter { it.name in allowedCameras }
    } else {
        stats.cameras
    }
    val cameras = visibleStatsCameras.map { cam ->
        classifyFallbackCamera(cam, enabled = cameraEnabled?.get(cam.name), starting = starting, issues = issues)
    }
    val totalDetectionFps = stats.cameras.sumOf { it.detectionFps }
    val detectors = stats.detectors.map { det ->
        classifyFallbackDetector(det, totalDetectionFps, stats.detectors.size, starting = starting, issues = issues)
    }

    if (!starting) {
        classifySystemLoad(stats.cpuPercent, "system_cpu_high", issues)
        classifySystemLoad(stats.memoryPercent, "system_mem_high", issues)
    }

    val storage = buildFallbackStorage(stats, issues)
    val sortedIssues = issues.sortedBy { it.severity.ordinal }
    val problemCount = sortedIssues.count { it.severity == IssueSeverity.PROBLEM }
    val warningCount = sortedIssues.count { it.severity == IssueSeverity.WARNING }
    val verdictStatus = when {
        problemCount > 0 -> VerdictStatus.PROBLEM
        starting -> VerdictStatus.STARTING
        warningCount > 0 -> VerdictStatus.WARNING
        cameras.any { it.status == CameraHealthStatus.UNKNOWN } -> VerdictStatus.UNKNOWN
        else -> VerdictStatus.OK
    }

    val system = if (stats.cpuPercent != null || stats.memoryPercent != null || stats.gpus.isNotEmpty()) {
        SystemHealth(
            cpuPercent = stats.cpuPercent,
            memPercent = stats.memoryPercent,
            gpus = stats.gpus.map { GpuHealth(it.name, gpuPercent = it.usagePercent, memPercent = it.memoryPercent) },
        )
    } else {
        null
    }

    return ServerHealth(
        generated = stats.lastUpdated,
        statsAgeSeconds = null,
        role = null,
        limited = false,
        verdict = HealthVerdict(verdictStatus, problemCount, warningCount, sortedIssues),
        service = HealthService(uptimeSeconds = stats.uptimeSeconds, version = stats.version),
        cameras = cameras,
        detectors = detectors,
        system = system,
        storage = storage,
        unavailable = emptyList(),
        isFallback = true,
    )
}

private fun classifyFallbackCamera(
    cam: CameraStats,
    enabled: Boolean?,
    starting: Boolean,
    issues: MutableList<HealthIssue>,
): CameraHealth {
    val skippedPct = if (cam.cameraFps > 0.0) (cam.skippedFps / cam.cameraFps) * PERCENT_SCALE else 0.0
    if (enabled == false) {
        return CameraHealth(
            name = cam.name,
            status = CameraHealthStatus.DISABLED,
            enabled = false,
            cameraFps = cam.cameraFps,
            detectionFps = cam.detectionFps,
            skippedPct = skippedPct,
            detectEnabled = cam.detectionEnabled,
        )
    }

    val zeroFps = cam.cameraFps <= 0.0
    val skipping = !zeroFps && skippedPct >= SKIPPED_WARN_PCT
    val status: CameraHealthStatus
    val reasons = mutableListOf<String>()

    when {
        starting && (zeroFps || skipping) -> status = CameraHealthStatus.STARTING
        // Without config confirming the camera is enabled, never flag 0 fps as offline/red.
        enabled == null && zeroFps -> status = CameraHealthStatus.UNKNOWN
        zeroFps -> {
            status = CameraHealthStatus.PROBLEM
            reasons += "offline"
            issues += HealthIssue(code = "offline", severity = IssueSeverity.PROBLEM, kind = "camera", scope = cam.name)
        }
        skipping -> {
            status = CameraHealthStatus.WARNING
            reasons += "skipping"
            issues += HealthIssue(
                code = "skipping",
                severity = IssueSeverity.WARNING,
                kind = "camera",
                scope = cam.name,
                value = skippedPct,
                limit = SKIPPED_WARN_PCT,
            )
        }
        else -> status = CameraHealthStatus.OK
    }

    return CameraHealth(
        name = cam.name,
        status = status,
        reasons = reasons,
        enabled = true,
        cameraFps = cam.cameraFps,
        detectionFps = cam.detectionFps,
        skippedPct = skippedPct,
        detectEnabled = cam.detectionEnabled,
    )
}

private fun classifyFallbackDetector(
    det: DetectorStats,
    totalDetectionFps: Double,
    detectorCount: Int,
    starting: Boolean,
    issues: MutableList<HealthIssue>,
): DetectorHealth {
    val ms = det.inferenceMs
    val loadPercent = if (ms != null && detectorCount > 0 && totalDetectionFps > 0.0) {
        (totalDetectionFps * ms / MILLIS_PER_SECOND / detectorCount) * PERCENT_SCALE
    } else {
        null
    }
    val status = when {
        starting -> if (detectorNeedsWarmup(ms, loadPercent)) DetectorStatus.STARTING else DetectorStatus.OK
        ms == null -> DetectorStatus.UNKNOWN
        ms > DETECTOR_PROBLEM_MS -> {
            issues += HealthIssue("detector_slow", IssueSeverity.PROBLEM, "detector", det.name, value = ms, limit = DETECTOR_PROBLEM_MS)
            DetectorStatus.PROBLEM
        }
        ms > DETECTOR_WARN_MS -> {
            issues += HealthIssue("detector_slow", IssueSeverity.WARNING, "detector", det.name, value = ms, limit = DETECTOR_WARN_MS)
            DetectorStatus.WARNING
        }
        loadPercent != null && loadPercent > DETECTOR_LOAD_WARN_PCT -> {
            issues += HealthIssue(
                "detector_high_load",
                IssueSeverity.WARNING,
                "detector",
                det.name,
                value = loadPercent,
                limit = DETECTOR_LOAD_WARN_PCT,
            )
            DetectorStatus.WARNING
        }
        else -> DetectorStatus.OK
    }
    return DetectorHealth(
        name = det.name,
        status = status,
        inferenceMs = ms,
        loadPercent = loadPercent,
    )
}

private fun detectorNeedsWarmup(ms: Double?, loadPercent: Double?): Boolean {
    val speedUnready = ms == null || ms <= 0.0 || ms > DETECTOR_WARN_MS
    return speedUnready || (loadPercent ?: 0.0) > DETECTOR_LOAD_WARN_PCT
}

private fun classifySystemLoad(percent: Double?, code: String, issues: MutableList<HealthIssue>) {
    val value = percent ?: return
    when {
        value >= SYSTEM_PROBLEM_PCT -> issues += HealthIssue(
            code = code,
            severity = IssueSeverity.PROBLEM,
            kind = "system",
            value = value,
            limit = SYSTEM_PROBLEM_PCT,
        )
        value >= SYSTEM_WARN_PCT -> issues += HealthIssue(
            code = code,
            severity = IssueSeverity.WARNING,
            kind = "system",
            value = value,
            limit = SYSTEM_WARN_PCT,
        )
    }
}

private fun buildFallbackStorage(stats: ServerStats, issues: MutableList<HealthIssue>): HealthStorage? {
    val shmMount = stats.storage.firstOrNull { it.mount == SHM_MOUNT }
    val recordingsMount = stats.storage.firstOrNull { it.mount == RECORDINGS_MOUNT }
        ?: stats.storage.firstOrNull { it.mount != SHM_MOUNT && it.mount.contains("recordings") }
        ?: stats.storage.firstOrNull { it.mount != SHM_MOUNT }

    if (stats.retentionUnmet) {
        issues += HealthIssue(code = "retention_unmet", severity = IssueSeverity.PROBLEM, kind = "storage", scope = "recordings")
    }

    val recordings = recordingsMount?.let { mount ->
        RecordingsStorageHealth(
            totalMb = mount.totalMb,
            usedMb = mount.usedMb,
            freeMb = (mount.totalMb - mount.usedMb).coerceAtLeast(0.0),
            retentionUnmet = stats.retentionUnmet,
        )
    } ?: if (stats.retentionUnmet) {
        RecordingsStorageHealth(retentionUnmet = true)
    } else {
        null
    }

    val shm = shmMount?.let { mount ->
        ShmStorageHealth(totalMb = mount.totalMb, usedMb = mount.usedMb, ok = null)
    }

    return if (recordings != null || shm != null) HealthStorage(recordings = recordings, shm = shm) else null
}

private const val MILLIS_PER_SECOND = 1000L
private const val FALLBACK_REPROBE_MS = 10 * 60 * 1000L
private const val STARTUP_GRACE_SECONDS = 120L
private const val SKIPPED_WARN_PCT = 50.0
private const val PERCENT_SCALE = 100.0
private const val DETECTOR_WARN_MS = 50.0
private const val DETECTOR_PROBLEM_MS = 100.0
private const val DETECTOR_LOAD_WARN_PCT = 80.0
private const val SYSTEM_WARN_PCT = 85.0
private const val SYSTEM_PROBLEM_PCT = 95.0
private const val SHM_MOUNT = "/dev/shm"
private const val RECORDINGS_MOUNT = "/media/frigate/recordings"
