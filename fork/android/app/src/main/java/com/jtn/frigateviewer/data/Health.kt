package com.jtn.frigateviewer.data

/**
 * Overall verdict reported by `GET /api/fork/app/health` or derived locally
 * from `/api/stats` on older or upstream servers.
 */
enum class VerdictStatus {
    OK,
    WARNING,
    PROBLEM,
    STARTING,
    UNKNOWN,
    ;

    companion object {
        fun fromWire(value: String?): VerdictStatus = when (value?.lowercase()) {
            "ok" -> OK
            "warning" -> WARNING
            "problem" -> PROBLEM
            "starting" -> STARTING
            "unknown" -> UNKNOWN
            else -> UNKNOWN
        }
    }
}

/** Severity of one issue in [HealthVerdict.issues]. */
enum class IssueSeverity {
    PROBLEM,
    WARNING,
    ;

    companion object {
        fun fromWire(value: String?): IssueSeverity = when (value?.lowercase()) {
            "problem", "error", "critical" -> PROBLEM
            else -> WARNING
        }
    }
}

/** Per-camera status from the health summary. */
enum class CameraHealthStatus {
    OK,
    WARNING,
    PROBLEM,
    STARTING,
    DISABLED,
    UNKNOWN,
    ;

    companion object {
        fun fromWire(value: String?): CameraHealthStatus = when (value?.lowercase()) {
            "ok" -> OK
            "warning", "degraded" -> WARNING
            "problem", "offline" -> PROBLEM
            "starting" -> STARTING
            "disabled" -> DISABLED
            "unknown" -> UNKNOWN
            else -> UNKNOWN
        }
    }
}

/** One hour cell in a camera's 24-hour health strip. */
enum class DayCellState {
    OK,
    DEGRADED,
    OFFLINE,
    NONE,
    ;

    companion object {
        fun fromWire(value: String?): DayCellState = when (value?.lowercase()) {
            "ok" -> OK
            "degraded", "warning" -> DEGRADED
            "offline", "problem" -> OFFLINE
            else -> NONE
        }
    }
}

/** Status of a detector row. */
enum class DetectorStatus {
    OK,
    WARNING,
    PROBLEM,
    STARTING,
    UNKNOWN,
    ;

    companion object {
        fun fromWire(value: String?): DetectorStatus = when (value?.lowercase()) {
            "ok" -> OK
            "warning" -> WARNING
            "problem" -> PROBLEM
            "starting" -> STARTING
            else -> UNKNOWN
        }
    }
}

/** Ready-made server health summary from `GET /api/fork/app/health` (or local fallback). */
data class ServerHealth(
    val generated: Long?,
    val statsAgeSeconds: Long?,
    val role: String?,
    val limited: Boolean,
    val verdict: HealthVerdict,
    val service: HealthService,
    val cameras: List<CameraHealth>,
    val detectors: List<DetectorHealth>,
    val system: SystemHealth?,
    val storage: HealthStorage?,
    val unavailable: List<String> = emptyList(),
    /** True when built locally from `/api/stats` after `/api/fork/app/health` returned 404. */
    val isFallback: Boolean = false,
)

data class HealthVerdict(
    val status: VerdictStatus,
    val problemCount: Int,
    val warningCount: Int,
    val issues: List<HealthIssue>,
)

data class HealthIssue(
    val code: String,
    val severity: IssueSeverity,
    val kind: String? = null,
    val scope: String? = null,
    val since: Long? = null,
    val value: Double? = null,
    val limit: Double? = null,
)

data class HealthService(
    val uptimeSeconds: Long? = null,
    val version: String? = null,
    val update: ServiceUpdate? = null,
    val restarts24h: Int? = null,
)

/** Fork release check summary from `service.update`; informational only. */
data class ServiceUpdate(
    val status: String,
    val latestTag: String? = null,
    val newerCount: Int = 0,
) {
    val hasUpdate: Boolean
        get() = status.equals("available", ignoreCase = true) && (newerCount > 0 || !latestTag.isNullOrBlank())
}

data class CameraRecordingHealth(
    val status: String? = null,
    val coveragePercent: Double? = null,
    val missingSeconds: Double? = null,
    val longestGapSeconds: Double? = null,
)

data class CameraStreamHealth(
    val connected: Boolean? = null,
    val codecs: List<String> = emptyList(),
)

data class CameraPingHealth(
    val reachable: Boolean? = null,
    val ms: Double? = null,
    val loss: Double? = null,
)

data class CameraStorageHealth(
    val usedMb: Double? = null,
    val mbPerHour: Double? = null,
)

data class CameraHealth(
    val name: String,
    val status: CameraHealthStatus,
    val reasons: List<String> = emptyList(),
    val enabled: Boolean = true,
    val cameraFps: Double? = null,
    val expectedFps: Double? = null,
    val detectionFps: Double? = null,
    val skippedPct: Double? = null,
    val droppedPct: Double? = null,
    val detectEnabled: Boolean? = null,
    val recordEnabled: Boolean? = null,
    val audioEnabled: Boolean? = null,
    val connectionQuality: String? = null,
    val reconnectsLastHour: Int? = null,
    val stallsLastHour: Int? = null,
    val outageSince: Long? = null,
    val outages24h: Int? = null,
    val restarts24h: Int? = null,
    val uptime24hPercent: Double? = null,
    val softwareDecoding: Boolean = false,
    val recording: CameraRecordingHealth? = null,
    val stream: CameraStreamHealth? = null,
    val ping: CameraPingHealth? = null,
    val audioDbfs: Double? = null,
    val states24h: List<DayCellState> = emptyList(),
    val cpuPercent: Double? = null,
    val storage: CameraStorageHealth? = null,
)

data class DetectorHealth(
    val name: String,
    val status: DetectorStatus = DetectorStatus.UNKNOWN,
    val type: String? = null,
    val inferenceMs: Double? = null,
    val baselineMs: Double? = null,
    val loadPercent: Double? = null,
    val cpuPercent: Double? = null,
    val memPercent: Double? = null,
    val temperature: Double? = null,
)

data class GpuHealth(
    val name: String,
    val gpuPercent: Double? = null,
    val memPercent: Double? = null,
    val temperature: Double? = null,
)

data class ProcessHealth(
    val name: String,
    val running: Boolean? = null,
    val cpuPercent: Double? = null,
    val memPercent: Double? = null,
)

data class Go2RtcHealth(val available: Boolean? = null)

data class SystemHealth(
    val cpuPercent: Double? = null,
    val memPercent: Double? = null,
    val gpus: List<GpuHealth> = emptyList(),
    val processes: List<ProcessHealth> = emptyList(),
    val go2rtc: Go2RtcHealth? = null,
)

data class RecordingsStorageHealth(
    val totalMb: Double? = null,
    val usedMb: Double? = null,
    val freeMb: Double? = null,
    val mbPerHour: Double? = null,
    val retentionUnmet: Boolean = false,
    val daysCapacity: Double? = null,
    val daysConfigured: Double? = null,
    val oldestRecording: Long? = null,
) {
    val usedFraction: Float
        get() {
            val total = totalMb ?: return 0f
            val used = usedMb ?: return 0f
            return if (total > 0.0) (used / total).toFloat().coerceIn(0f, 1f) else 0f
        }
}

data class ShmStorageHealth(
    val totalMb: Double? = null,
    val usedMb: Double? = null,
    val minMb: Double? = null,
    val ok: Boolean? = null,
)

data class HealthStorage(
    val recordings: RecordingsStorageHealth? = null,
    val shm: ShmStorageHealth? = null,
)
