"""Response models for recording endpoints."""

from typing import Literal

from pydantic import BaseModel

StreamType = Literal["main", "sub"]


class RecordingCoverageSpanResponse(BaseModel):
    start_time: float
    end_time: float
    streams: list[StreamType]


class StreamMediaSummaryResponse(BaseModel):
    video_codec: str | None
    audio_rate: int | None
    audio_codec: str | None
    has_audio: bool | None
    bitrate: int | None


class PlaybackTimelineSpanResponse(BaseModel):
    start_time: float
    end_time: float
    duration: int


class RecordingCoverageTimelinesResponse(BaseModel):
    auto: list[PlaybackTimelineSpanResponse]
    main: list[PlaybackTimelineSpanResponse]
    sub: list[PlaybackTimelineSpanResponse]


class RecordingCoverageResponse(BaseModel):
    spans: list[RecordingCoverageSpanResponse]
    codecs_compatible: bool
    streams: dict[StreamType, StreamMediaSummaryResponse]
    timelines: RecordingCoverageTimelinesResponse | None = None
