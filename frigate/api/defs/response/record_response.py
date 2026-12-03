"""Response models for recording endpoints."""

from typing import Literal

from pydantic import MISSING, BaseModel, ConfigDict

StreamType = Literal["main", "sub"]


class RecordingCoverageSpanResponse(BaseModel):
    model_config = ConfigDict(extra="forbid")

    start_time: float
    end_time: float
    streams: list[StreamType]


class StreamMediaSummaryResponse(BaseModel):
    model_config = ConfigDict(extra="forbid")

    video_codec: str | None
    audio_rate: int | None
    audio_codec: str | None
    has_audio: bool | None
    bitrate: int | None


class PlaybackTimelineSpanResponse(BaseModel):
    model_config = ConfigDict(extra="forbid")

    start_time: float
    end_time: float
    duration: int


class RecordingCoverageTimelinesResponse(BaseModel):
    model_config = ConfigDict(extra="forbid")

    auto: list[PlaybackTimelineSpanResponse]
    main: list[PlaybackTimelineSpanResponse]
    sub: list[PlaybackTimelineSpanResponse]


class RecordingCoverageResponse(BaseModel):
    model_config = ConfigDict(extra="forbid")

    spans: list[RecordingCoverageSpanResponse]
    codecs_compatible: bool
    streams: dict[StreamType, StreamMediaSummaryResponse]
    timelines: RecordingCoverageTimelinesResponse | MISSING = MISSING
