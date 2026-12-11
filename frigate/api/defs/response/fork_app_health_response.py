"""Fork (I191): response models for the mobile server health summary endpoint."""

from typing import Literal

from pydantic import BaseModel, Field


class HealthVerdictCounts(BaseModel):
    """Total visible problem and warning counts before capping the issue list."""

    problem: int = Field(ge=0, description="Number of problem-severity issues")
    warning: int = Field(ge=0, description="Number of warning-severity issues")


class HealthIssue(BaseModel):
    """One active server health issue."""

    code: str = Field(description="Stable machine-readable issue code")
    severity: Literal["problem", "warning"] = Field(description="Issue severity")
    kind: str = Field(
        description="Issue category: camera, detector, system, storage, or login"
    )
    scope: str | None = Field(
        default=None,
        description="Target camera, detector, or subsystem name, if applicable",
    )
    since: float | None = Field(
        default=None,
        description="Unix timestamp when the issue began, when known",
    )
    value: float | int | str | None = Field(
        default=None,
        description="Observed metric value that triggered the issue, when applicable",
    )
    limit: float | int | str | None = Field(
        default=None,
        description="Threshold that was crossed, when applicable",
    )
    notice_id: str | None = Field(
        default=None,
        description="Backing notice id for POST /api/notices/acknowledge when this issue came from a notice (admin only; null for non-admins)",
    )


class HealthVerdict(BaseModel):
    """Overall server health judgment and top issues."""

    status: Literal["ok", "warning", "problem", "starting", "unknown"] = Field(
        description="Overall server health state"
    )
    counts: HealthVerdictCounts = Field(description="Counts of problems and warnings")
    issues: list[HealthIssue] = Field(
        description="Active issues, most severe first, capped at 20"
    )


class ServiceUpdateHealth(BaseModel):
    """Fork release comparison from the fork update checker."""

    status: str = Field(
        description="up-to-date, available, development, unknown, or disabled"
    )
    latest_tag: str | None = Field(
        default=None, description="Tag of the newest published fork release"
    )
    newer_count: int = Field(
        ge=0, description="Number of fork releases newer than the running build"
    )


class ServiceHealth(BaseModel):
    """Running Frigate service metadata."""

    uptime_seconds: int | None = Field(
        default=None, description="Seconds since the Frigate process started"
    )
    version: str | None = Field(
        default=None, description="Version string of the running build"
    )
    update: ServiceUpdateHealth | None = Field(
        default=None,
        description="Fork update status, null when version_check is off or unavailable",
    )
    restarts_24h: int | None = Field(
        default=None,
        description="Count of Frigate restarts in the last 24 hours, null when unknown",
    )


class CameraRecordingHealth(BaseModel):
    """Saved main recording coverage over the last 24 hours."""

    status: str = Field(description="ok, gaps, unknown, not_continuous, or disabled")
    coverage_percent: float | None = Field(
        default=None,
        description="Share of analyzed time with saved main recordings",
    )
    missing_seconds: float = Field(description="Uncovered seconds in analyzed periods")
    longest_gap_seconds: float = Field(
        description="Longest uncovered gap in analyzed periods"
    )


class CameraStreamHealth(BaseModel):
    """Worst state across a camera's go2rtc streams."""

    connected: bool = Field(
        description="True when every configured go2rtc stream for the camera is connected"
    )
    codecs: list[str] = Field(
        description="Unique codec names reported by connected go2rtc producers"
    )


class CameraPingHealth(BaseModel):
    """Last network ping result for a camera's host."""

    reachable: bool = Field(description="Whether any ping attempt was answered")
    ms: float | None = Field(
        default=None,
        description="Best round trip time in milliseconds (admin only)",
    )
    loss: float = Field(
        description="Share of unanswered ping attempts, from 0.0 to 1.0"
    )


class CameraStorageHealth(BaseModel):
    """Per-camera recording storage usage and write rate (admin only)."""

    used_mb: float = Field(description="Recording storage used by this camera in MB")
    mb_per_hour: float = Field(description="Estimated recording write rate in MB/hr")


class CameraHealth(BaseModel):
    """Per-camera health classification and supporting metrics."""

    status: Literal["ok", "warning", "problem", "starting", "disabled", "unknown"] = (
        Field(description="Classified camera health state")
    )
    reasons: list[str] = Field(
        description="Machine-readable reason codes for warning or problem states"
    )
    enabled: bool = Field(description="Whether the camera is enabled")
    camera_fps: float | None = Field(default=None, description="Incoming camera fps")
    expected_fps: float | None = Field(
        default=None, description="Configured expected detect fps"
    )
    detection_fps: float | None = Field(
        default=None, description="Frames per second sent to object detection"
    )
    skipped_pct: float | None = Field(
        default=None, description="Percentage of frames skipped by detection"
    )
    dropped_pct: float | None = Field(
        default=None, description="Percentage of frames dropped in processing"
    )
    detect_enabled: bool = Field(description="Whether object detection is enabled")
    record_enabled: bool = Field(description="Whether recording is enabled")
    audio_enabled: bool = Field(description="Whether audio detection is enabled")
    connection_quality: str | None = Field(
        default=None,
        description="excellent, fair, poor, or unusable",
    )
    reconnects_last_hour: int | None = Field(
        default=None, description="Stream reconnects in the last hour"
    )
    stalls_last_hour: int | None = Field(
        default=None, description="Stream stalls in the last hour"
    )
    outage_since: float | None = Field(
        default=None,
        description="Unix timestamp when the current outage began, or null",
    )
    outages_24h: int | None = Field(
        default=None, description="Count of outages in the last 24 hours"
    )
    restarts_24h: int | None = Field(
        default=None, description="Count of ffmpeg restarts in the last 24 hours"
    )
    uptime_24h_percent: float | None = Field(
        default=None,
        description="Percentage of samples not offline over the last 24 hours",
    )
    software_decoding: bool = Field(
        description="True when hardware decoding fell back to software decoding"
    )
    recording: CameraRecordingHealth | None = Field(
        default=None, description="24-hour main recording coverage, or null"
    )
    stream: CameraStreamHealth | None = Field(
        default=None, description="Worst go2rtc stream state, or null"
    )
    ping: CameraPingHealth | None = Field(
        default=None, description="Last host ping state, or null"
    )
    audio_dbfs: float | None = Field(
        default=None, description="Current audio level in dBFS, null when audio is off"
    )
    states_24h: list[str] | None = Field(
        default=None,
        description="24 hourly cells of ok, degraded, offline, or none",
    )
    cpu_percent: float | None = Field(
        default=None,
        description="Sum of ffmpeg, capture, and detect CPU percent (admin only)",
    )
    storage: CameraStorageHealth | None = Field(
        default=None,
        description="Per-camera recording usage and rate (admin only)",
    )


class DetectorHealth(BaseModel):
    """Per-detector health classification and metrics."""

    status: Literal["ok", "warning", "problem", "starting", "unknown"] = Field(
        description="Classified detector health state"
    )
    type: str | None = Field(
        default=None, description="Detector backend type, such as openvino or edgetpu"
    )
    inference_ms: float | None = Field(
        default=None, description="Average inference time in milliseconds"
    )
    baseline_ms: float | None = Field(
        default=None,
        description="7-day median inference time in milliseconds, or null",
    )
    load_percent: float | None = Field(
        default=None,
        description="Estimated detector utilization percentage across active detection fps",
    )
    cpu_percent: float | None = Field(
        default=None, description="Detector process CPU percentage"
    )
    mem_percent: float | None = Field(
        default=None, description="Detector process memory percentage"
    )
    temperature: float | None = Field(
        default=None, description="Detector hardware temperature in degrees Celsius"
    )


class GpuHealth(BaseModel):
    """Whole-GPU usage and temperature reading."""

    gpu_percent: float | None = Field(
        default=None, description="GPU utilization percent"
    )
    mem_percent: float | None = Field(
        default=None, description="GPU memory utilization percent"
    )
    temperature: float | None = Field(
        default=None, description="GPU temperature in degrees Celsius"
    )


class ProcessHealth(BaseModel):
    """Core Frigate process status and resource usage (admin only)."""

    running: bool = Field(description="Whether the process is currently running")
    cpu_percent: float | None = Field(default=None, description="Process CPU percent")
    mem_percent: float | None = Field(
        default=None, description="Process memory percent"
    )


class Go2rtcHealth(BaseModel):
    """go2rtc availability state."""

    available: bool = Field(description="Whether go2rtc answered its streams API")


class SystemHealth(BaseModel):
    """Host and Frigate process resource metrics."""

    cpu_percent: float | None = Field(
        default=None, description="Whole-system CPU usage percent"
    )
    mem_percent: float | None = Field(
        default=None, description="Whole-system memory usage percent"
    )
    gpus: dict[str, GpuHealth] | None = Field(
        default=None, description="Usage per detected GPU, null when stats unavailable"
    )
    processes: dict[str, ProcessHealth] | None = Field(
        default=None, description="Core Frigate processes (admin only)"
    )
    go2rtc: Go2rtcHealth | None = Field(
        default=None, description="go2rtc availability, null when reader failed"
    )


class RecordingsStorageHealth(BaseModel):
    """Recordings volume capacity and retention forecast."""

    total_mb: float | None = Field(default=None, description="Volume size in MB")
    used_mb: float | None = Field(default=None, description="Volume used space in MB")
    free_mb: float | None = Field(default=None, description="Volume free space in MB")
    mb_per_hour: float | None = Field(
        default=None, description="Combined camera recording rate in MB/hr"
    )
    retention_unmet: bool = Field(
        description="True when storage maintenance had to delete retained footage early"
    )
    days_capacity: float | None = Field(
        default=None, description="Estimated days of recordings that fit on disk"
    )
    days_configured: float | None = Field(
        default=None,
        description="Longest configured continuous or motion recording retention in days, null when none",
    )
    oldest_recording: float | None = Field(
        default=None, description="Unix timestamp of the oldest recording segment"
    )


class ShmStorageHealth(BaseModel):
    """Shared memory mount status."""

    total_mb: float | None = Field(
        default=None, description="/dev/shm total size in MB"
    )
    used_mb: float | None = Field(default=None, description="/dev/shm used space in MB")
    min_mb: float | None = Field(
        default=None, description="Recommended minimum /dev/shm size in MB"
    )
    ok: bool = Field(description="True when /dev/shm meets the recommended minimum")


class StorageHealth(BaseModel):
    """Recordings disk and shared memory status."""

    recordings: RecordingsStorageHealth | None = Field(
        default=None, description="Recordings volume health, or null"
    )
    shm: ShmStorageHealth | None = Field(
        default=None, description="/dev/shm health, or null"
    )


class AppHealthResponse(BaseModel):
    """Compact server health summary for Frigate Viewer."""

    generated: float = Field(description="Unix timestamp when this summary was built")
    stats_age_seconds: float | None = Field(
        default=None,
        description="Seconds between generated and stats.service.last_updated",
    )
    role: Literal["admin", "viewer"] = Field(description="Effective caller role")
    limited: bool = Field(
        description="True when camera scoping or viewer redaction was applied"
    )
    verdict: HealthVerdict = Field(description="Overall server health verdict")
    service: ServiceHealth = Field(description="Frigate service status and version")
    cameras: dict[str, CameraHealth] = Field(
        description="Per-camera health, sorted with problems first"
    )
    detectors: dict[str, DetectorHealth] | None = Field(
        default=None,
        description="Per-detector health, null when stats are unavailable",
    )
    system: SystemHealth = Field(description="System CPU, memory, GPUs, and processes")
    storage: StorageHealth = Field(description="Recordings disk and /dev/shm status")
    unavailable: list[str] = Field(
        default_factory=list,
        description="Names of sub-readers that failed while building this summary",
    )


class SystemHistorySeries(BaseModel):
    """Whole-system CPU and memory percentage series (null for empty cells)."""

    cpu: list[float | None] = Field(
        description="Whole-system CPU percent per cell, null when no data"
    )
    mem: list[float | None] = Field(
        description="Whole-system memory percent per cell, null when no data"
    )


class DetectorHistorySeries(BaseModel):
    """Per-detector inference latency series (null for empty cells)."""

    inference_ms: list[float | None] = Field(
        description="Average inference time in milliseconds per cell, null when no data"
    )


class StorageHistorySeries(BaseModel):
    """Recordings mount free space series (null for empty cells)."""

    free_mb: list[float | None] = Field(
        description="Recordings volume free space in MB per cell, null when no data"
    )


class AppHealthHistorySeries(BaseModel):
    """Bucketed history series for mobile health sparklines."""

    system: SystemHistorySeries = Field(
        description="Whole-system CPU and memory series"
    )
    detectors: dict[str, DetectorHistorySeries] = Field(
        description="Per-detector inference latency series keyed by detector name"
    )
    storage: StorageHistorySeries = Field(
        description="Recordings volume free space series"
    )


class AppHealthHistoryResponse(BaseModel):
    """Compact server health history series for Frigate Viewer sparklines."""

    status: Literal["ok", "disabled", "unavailable"] = Field(
        description="History availability state"
    )
    range: Literal["1h", "24h", "7d"] = Field(description="Requested history range")
    start: int = Field(description="Unix epoch seconds at the start of the first cell")
    cell_seconds: int = Field(
        gt=0, description="Duration of each bucket cell in seconds"
    )
    series: AppHealthHistorySeries = Field(
        description="Metric series aligned to start + i * cell_seconds when status is ok; empty arrays and empty detectors map when status is disabled or unavailable"
    )
