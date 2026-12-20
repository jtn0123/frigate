"""Image and video apis."""

import asyncio
import glob
import logging
import math
import os
import subprocess as sp
import tempfile
import time
from collections.abc import Iterator
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from enum import Enum
from pathlib import Path as FilePath
from typing import IO, Any
from urllib.parse import unquote

import cv2
import numpy as np
from fastapi import APIRouter, Depends, HTTPException, Path, Query, Request, Response
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse
from pathvalidate import sanitize_filename
from peewee import DoesNotExist, fn
from tzlocal import get_localzone_name

from frigate.api.auth import (
    allow_any_authenticated,
    require_camera_access,
    require_role,
)
from frigate.api.defs.query.media_query_parameters import (
    Extension,
    MediaEventsSnapshotQueryParams,
    MediaLatestFrameQueryParams,
    MediaMjpegFeedQueryParams,
)
from frigate.api.defs.tags import Tags
from frigate.api.fork_preview_frames import select_preview_frames
from frigate.api.plus_util import plus_rate_limited_response
from frigate.camera.state import CameraState
from frigate.config import FrigateConfig
from frigate.config.camera.snapshots import SnapshotsConfig
from frigate.const import (
    CACHE_DIR,
    INSTALL_DIR,
    MAX_SEGMENT_DURATION,
    STREAM_TYPE_MAIN,
    STREAM_TYPE_SUB,
)
from frigate.models import Event, Previews, Recordings, Regions, ReviewSegment
from frigate.output.preview import get_most_recent_preview_frame
from frigate.plus import PlusRateLimitError
from frigate.record.export import EXPORT_TRACK_TIMESCALE
from frigate.track.object_processing import TrackedObjectProcessor
from frigate.util.ffmpeg import terminate_ffmpeg_stream
from frigate.util.file import (
    get_event_snapshot_bytes,
    get_event_snapshot_path,
    get_event_thumbnail_bytes,
    load_event_snapshot_image,
)
from frigate.util.image import (
    get_image_from_recording,
    get_image_quality_params,
    read_image,
)
from frigate.util.object import create_empty_regions_grid
from frigate.util.path import safe_join
from frigate.util.recording_coverage import (
    audio_is_uniform,
    build_spans,
    known_video_codecs,
    manifest_intervals,
    plan_clip,
    recording_overlap,
    resolve_coverage,
    sequence_needs_audio,
    stream_media_summary,
)
from frigate.util.time import get_timezone

_PRIVATE_YEAR_CACHE_CONTROL = "private, max-age=31536000"
_PREVIEW_NOT_FOUND = "Preview not found"
_CAMERA_NOT_FOUND = "Camera not found"
_IMAGE_WEBP = "image/webp"
_IMAGE_JPEG = "image/jpeg"
_EVENT_NOT_FOUND = "Event not found"
_VIDEO_MP4 = "video/mp4"
_UNABLE_TO_CREATE_PREVIEW_GIF = "Unable to create preview gif"
_PIPE_FILE = "pipe,file"
_STDIN = "/dev/stdin"

logger = logging.getLogger(__name__)


# tail of ffmpeg's stderr kept for the clip download failure log
CLIP_STDERR_LOG_BYTES = 8192

# how long a drained clip download waits for ffmpeg to exit on its own
CLIP_FFMPEG_EXIT_TIMEOUT = 10
# must match the patched MAX_CLIPS in docker/main/build_nginx.sh; a
# normal hour needs ~360, one clip per recording file
NGINX_VOD_MAX_CLIPS = 1080


class VodStreamPreference(str, Enum):
    """Stream pin for the path-segment VOD route.

    nginx-vod derives its mapping fetch URI from the playlist URL path
    (query params are dropped), so the preference must be a path segment.
    """

    main = STREAM_TYPE_MAIN
    sub = STREAM_TYPE_SUB


router = APIRouter(tags=[Tags.media])


def _resolve_cache_age(max_cache_age: int) -> int:
    """Return max_cache_age as an int.

    When a media handler is invoked directly by another handler instead of
    through its route, FastAPI doesn't resolve the Query() default and
    max_cache_age arrives as the Query object; fall back to its int default.
    """
    if isinstance(max_cache_age, int):
        return max_cache_age

    return max_cache_age.default


@router.get(
    "/{camera_name}",
    dependencies=[Depends(require_camera_access)],
    description=(
        "An MJPEG stream of the camera's latest processed frame, intended for debugging only. "
        "Every frame of every open stream is color converted, annotated, resized, and JPEG "
        "encoded in Frigate's main process, which adds load to the system and can slow down "
        "Frigate's processing. It is strictly not recommended to view this stream "
        "continuously, such as on a dashboard. For live viewing, use a go2rtc restream "
        "instead. The frame rate and resolution can be raised with the fps and height "
        "parameters, for example ?fps=10&height=1080, at the cost of additional load."
    ),
)
async def mjpeg_feed(
    request: Request,
    camera_name: str,
    params: MediaMjpegFeedQueryParams = Depends(),
):
    draw_options = {
        "bounding_boxes": params.bbox,
        "timestamp": params.timestamp,
        "zones": params.zones,
        "mask": params.mask,
        "motion_boxes": params.motion,
        "regions": params.regions,
    }
    if camera_name in request.app.frigate_config.cameras:
        # return a multipart response
        return StreamingResponse(
            imagestream(
                request.app.detected_frames_processor,
                camera_name,
                params.fps,
                params.height,
                draw_options,
            ),
            media_type="multipart/x-mixed-replace;boundary=frame",
        )
    else:
        return JSONResponse(
            content={"success": False, "message": _CAMERA_NOT_FOUND},
            status_code=404,
        )


def imagestream(
    detected_frames_processor: TrackedObjectProcessor,
    camera_name: str,
    fps: int,
    height: int,
    draw_options: dict[str, Any],
):
    while True:
        # max out at specified FPS
        time.sleep(1 / fps)
        frame = detected_frames_processor.get_current_frame(camera_name, draw_options)
        if frame is None:
            frame = np.zeros((360, 640, 3), np.uint8)

        frame_height = min(height, frame.shape[0])
        width = int(frame_height * frame.shape[1] / frame.shape[0])
        frame = cv2.resize(
            frame, dsize=(width, frame_height), interpolation=cv2.INTER_LINEAR
        )

        _, jpg = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), 70])
        yield (
            b"--frame\r\n"
            b"Content-Type: image/jpeg\r\n\r\n" + bytearray(jpg.tobytes()) + b"\r\n\r\n"
        )


def _resolve_snapshot_settings(
    snapshot_config: SnapshotsConfig, params: MediaEventsSnapshotQueryParams
) -> dict[str, Any]:
    return {
        "timestamp": snapshot_config.timestamp
        if params.timestamp is None
        else bool(params.timestamp),
        "bounding_box": snapshot_config.bounding_box
        if params.bbox is None
        else bool(params.bbox),
        "crop": snapshot_config.crop if params.crop is None else bool(params.crop),
        "height": snapshot_config.height if params.height is None else params.height,
        "quality": snapshot_config.quality
        if params.quality is None
        else params.quality,
    }


@router.get("/{camera_name}/ptz/info", dependencies=[Depends(require_camera_access)])
async def camera_ptz_info(request: Request, camera_name: str):
    if camera_name in request.app.frigate_config.cameras:
        # Schedule get_camera_info in the OnvifController's event loop
        future = asyncio.run_coroutine_threadsafe(
            request.app.onvif.get_camera_info(camera_name), request.app.onvif.loop
        )
        # Await instead of future.result(): that loop runs on its own thread,
        # so a slow camera no longer blocks this one.
        result = await asyncio.wrap_future(future)
        return JSONResponse(content=result)
    else:
        return JSONResponse(
            content={"success": False, "message": _CAMERA_NOT_FOUND},
            status_code=404,
        )


@router.get(
    "/{camera_name}/latest.{extension}",
    dependencies=[Depends(require_camera_access)],
    response_class=Response,
    description="Returns the latest frame from the specified camera in the requested format (jpg, png, webp). Falls back to preview frames if the camera is offline.",
    responses={
        200: {
            "description": "Latest camera frame, cached preview frame, or placeholder error image.",
            "content": {
                "image/jpeg": {},
                "image/png": {},
                "image/webp": {},
            },
            "headers": {
                "X-Frigate-Offline": {
                    "description": "Set to 'true' when the camera is offline and the response body is a cached preview frame.",
                    "schema": {"type": "string", "enum": ["true"]},
                },
                "X-Frigate-Placeholder": {
                    "description": "Set to 'true' when neither a live frame nor a preview frame is available and the response body is the camera error placeholder image.",
                    "schema": {"type": "string", "enum": ["true"]},
                },
            },
        },
    },
)
def latest_frame(
    request: Request,
    camera_name: str,
    extension: Extension,
    params: MediaLatestFrameQueryParams = Depends(),
):
    frame_processor: TrackedObjectProcessor = request.app.detected_frames_processor
    draw_options = {
        "bounding_boxes": params.bbox,
        "timestamp": params.timestamp,
        "zones": params.zones,
        "mask": params.mask,
        "motion_boxes": params.motion,
        "paths": params.paths,
        "regions": params.regions,
    }
    quality_params = get_image_quality_params(extension.value, params.quality)

    camera_config = request.app.frigate_config.cameras.get(camera_name)
    if camera_config is not None:
        frame = frame_processor.get_current_frame(camera_name, draw_options)
        retry_interval = float(camera_config.ffmpeg.retry_interval or 10)

        is_offline = False
        is_placeholder = False
        if frame is None or datetime.now().timestamp() > (
            frame_processor.get_current_frame_time(camera_name) + retry_interval
        ):
            last_frame_time = frame_processor.get_current_frame_time(camera_name)
            preview_path = get_most_recent_preview_frame(
                camera_name, before=last_frame_time
            )

            if preview_path:
                logger.debug(f"Using most recent preview frame for {camera_name}")
                frame = read_image(preview_path, cv2.IMREAD_UNCHANGED)

                if frame is not None:
                    is_offline = True

            if frame is None or not is_offline:
                logger.debug(
                    f"No live or preview frame available for {camera_name}. Using error image."
                )
                if request.app.camera_error_image is None:
                    error_image = glob.glob(
                        os.path.join(INSTALL_DIR, "frigate/images/camera-error.jpg")
                    )

                    if len(error_image) > 0:
                        request.app.camera_error_image = cv2.imread(
                            error_image[0], cv2.IMREAD_UNCHANGED
                        )

                frame = request.app.camera_error_image
                is_placeholder = True

        if frame is None:
            return JSONResponse(
                content={"success": False, "message": "Unable to get valid frame"},
                status_code=500,
            )

        height = min(params.height or frame.shape[0], frame.shape[0])
        width = int(height * frame.shape[1] / frame.shape[0])

        if height < 1 or width < 1:
            return JSONResponse(
                content="Invalid height / width requested :: {} / {}".format(
                    height, width
                ),
                status_code=400,
            )

        frame = cv2.resize(frame, dsize=(width, height), interpolation=cv2.INTER_AREA)

        _, img = cv2.imencode(f".{extension.value}", frame, quality_params)

        headers = {
            "Cache-Control": "no-store" if not params.store else "private, max-age=60",
        }

        if is_offline:
            headers["X-Frigate-Offline"] = "true"
        elif is_placeholder:
            headers["X-Frigate-Placeholder"] = "true"

        return Response(
            content=img.tobytes(),
            media_type=extension.get_mime_type(),
            headers=headers,
        )
    elif (
        camera_name == "birdseye"
        and request.app.frigate_config.birdseye.enabled
        and request.app.frigate_config.birdseye.restream
    ):
        frame = frame_processor.get_current_frame(camera_name)

        if frame is None:
            return JSONResponse(
                content={"success": False, "message": "Unable to get valid frame"},
                status_code=500,
            )

        frame = cv2.cvtColor(frame, cv2.COLOR_YUV2BGR_I420)

        height = min(params.height or frame.shape[0], frame.shape[0])
        width = int(height * frame.shape[1] / frame.shape[0])

        frame = cv2.resize(frame, dsize=(width, height), interpolation=cv2.INTER_AREA)

        _, img = cv2.imencode(f".{extension.value}", frame, quality_params)
        return Response(
            content=img.tobytes(),
            media_type=extension.get_mime_type(),
            headers={
                "Cache-Control": "no-store"
                if not params.store
                else "private, max-age=60",
            },
        )
    else:
        return JSONResponse(
            content={"success": False, "message": _CAMERA_NOT_FOUND},
            status_code=404,
        )


@router.get(
    "/{camera_name}/recordings/{frame_time}/snapshot.{format}",
    dependencies=[Depends(require_camera_access)],
)
def get_snapshot_from_recording(
    request: Request,
    camera_name: str,
    frame_time: float,
    format: str = Path(json_schema_extra={"enum": ["png", "jpg"]}),
    height: int = None,
):
    if camera_name not in request.app.frigate_config.cameras:
        return JSONResponse(
            content={"success": False, "message": _CAMERA_NOT_FOUND},
            status_code=404,
        )
    recording: Recordings | None = None

    try:
        recording = (
            Recordings.select(
                Recordings.path,
                Recordings.start_time,
            )
            .where(recording_overlap(frame_time, frame_time))
            .where(Recordings.camera == camera_name)
            .order_by(Recordings.stream_type.asc(), Recordings.start_time.desc())
            .limit(1)
            .get()
        )
    except DoesNotExist:
        # try again with a rounded frame time as it may be between
        # the rounded segment start time
        frame_time = math.ceil(frame_time)
        try:
            recording = (
                Recordings.select(
                    Recordings.path,
                    Recordings.start_time,
                )
                .where(recording_overlap(frame_time, frame_time))
                .where(Recordings.camera == camera_name)
                .order_by(Recordings.stream_type.asc(), Recordings.start_time.desc())
                .limit(1)
                .get()
            )
        except DoesNotExist:
            pass

    if recording is not None:
        time_in_segment = frame_time - recording.start_time
        codec = "png" if format == "png" else "mjpeg"
        mime_type = "png" if format == "png" else "jpeg"
        config: FrigateConfig = request.app.frigate_config

        image_data = get_image_from_recording(
            config.ffmpeg, recording.path, time_in_segment, codec, height
        )

        if not image_data:
            return JSONResponse(
                content=(
                    {
                        "success": False,
                        "message": f"Unable to parse frame at time {frame_time}",
                    }
                ),
                status_code=404,
            )
        return Response(image_data, headers={"Content-Type": f"image/{mime_type}"})
    else:
        return JSONResponse(
            content={
                "success": False,
                "message": "Recording not found at {}".format(frame_time),
            },
            status_code=404,
        )


@router.post(
    "/{camera_name}/plus/{frame_time}", dependencies=[Depends(require_role(["admin"]))]
)
async def submit_recording_snapshot_to_plus(
    request: Request, camera_name: str, frame_time: str
):
    if camera_name not in request.app.frigate_config.cameras:
        return JSONResponse(
            content={"success": False, "message": _CAMERA_NOT_FOUND},
            status_code=404,
        )

    frame_time = float(frame_time)
    recording_query = (
        Recordings.select(
            Recordings.path,
            Recordings.start_time,
        )
        .where(recording_overlap(frame_time, frame_time))
        .where(Recordings.camera == camera_name)
        .order_by(Recordings.stream_type.asc(), Recordings.start_time.desc())
        .limit(1)
    )

    try:
        config: FrigateConfig = request.app.frigate_config
        recording: Recordings = await asyncio.to_thread(recording_query.get)
        time_in_segment = frame_time - recording.start_time
        image_data = await asyncio.to_thread(
            get_image_from_recording,
            config.ffmpeg,
            recording.path,
            time_in_segment,
            "png",
        )

        if not image_data:
            return JSONResponse(
                content={
                    "success": False,
                    "message": f"Unable to parse frame at time {frame_time}",
                },
                status_code=404,
            )

        nd = cv2.imdecode(np.frombuffer(image_data, dtype=np.int8), cv2.IMREAD_COLOR)
        try:
            await asyncio.to_thread(
                request.app.frigate_config.plus_api.upload_image, nd, camera_name
            )
        except PlusRateLimitError as err:
            return plus_rate_limited_response(err)

        return JSONResponse(
            content={
                "success": True,
                "message": "Successfully submitted image.",
            },
            status_code=200,
        )
    except DoesNotExist:
        return JSONResponse(
            content={
                "success": False,
                "message": "Recording not found at {}".format(frame_time),
            },
            status_code=404,
        )


def _read_stderr_tail(stderr_file: IO[bytes]) -> str:
    """Read back the last CLIP_STDERR_LOG_BYTES of a captured stderr file."""
    stderr_file.seek(0, os.SEEK_END)
    stderr_file.seek(max(0, stderr_file.tell() - CLIP_STDERR_LOG_BYTES))
    return stderr_file.read().decode("utf-8", "replace")


def _run_clip_download(ffmpeg_cmd: list[str], file_path: str) -> Iterator[bytes]:
    """Stream an ffmpeg concat remux to the client, always cleaning up after it."""
    stderr_file = None
    ffmpeg = None

    try:
        stderr_file = tempfile.TemporaryFile()
        ffmpeg = sp.Popen(ffmpeg_cmd, stdout=sp.PIPE, stderr=stderr_file)

        while True:
            data = ffmpeg.stdout.read(8192)

            if not data:
                break

            yield data

        try:
            # wait rather than signal, so the real exit code survives
            ffmpeg.wait(timeout=CLIP_FFMPEG_EXIT_TIMEOUT)
        except sp.TimeoutExpired:
            pass
    finally:
        if ffmpeg is not None:
            # read before terminating: a None here is our teardown, not a failure
            exit_code = ffmpeg.poll()
            terminate_ffmpeg_stream(ffmpeg)

            if exit_code:
                logger.error(
                    "Failed to generate clip, ffmpeg logs: %s",
                    _read_stderr_tail(stderr_file),
                )

        if stderr_file is not None:
            stderr_file.close()

        FilePath(file_path).unlink(missing_ok=True)


@dataclass
class _ClipStage:
    """One single-stream run of a mixed clip, rendered to its own file first."""

    concat: str
    dest: str
    cmd: list[str]


def _clip_runs(
    camera_name: str, start_ts: float, end_ts: float
) -> tuple[list[list[list[Any]]], set[str], bool]:
    """Resolve a clip range the way the vod route does, grouped by stream.

    Returns the merged spans split into runs of one stream type each, the
    known video codecs, and whether audio survives a hand-off.
    """
    intervals = manifest_intervals(resolve_coverage(camera_name, start_ts, end_ts))
    runs: list[list[list[Any]]] = []

    for span in build_spans(intervals, None):
        if runs and runs[-1][-1][3] == span[3]:
            runs[-1].append(span)
        else:
            runs.append([span])

    return (
        runs,
        known_video_codecs(intervals),
        audio_is_uniform(stream_media_summary(intervals)),
    )


def _span_concat_lines(spans: list[list[Any]]) -> list[str]:
    """Concat demuxer lines that play exactly the given spans."""
    lines: list[str] = []

    for row, span_start, span_end, _is_main in spans:
        lines.append(f"file '{row.path}'")

        if span_start > row.start_time:
            lines.append(f"inpoint {span_start - row.start_time:.3f}")

        if span_end < row.end_time:
            lines.append(f"outpoint {span_end - row.start_time:.3f}")

    return lines


def _touching_clip_lines(camera_name: str, start_ts: float, end_ts: float) -> list[str]:
    """Concat lines for every row touching the range, main first then sub.

    Only reached when the resolver finds nothing playable, which leaves
    rows that merely meet the range's edges: served as before rather than
    turned into a 400.
    """

    def get_clip_query(stream_type: str):
        return (
            Recordings.select(
                Recordings.path,
                Recordings.start_time,
                Recordings.end_time,
            )
            .where(
                Recordings.camera == camera_name,
                Recordings.stream_type == stream_type,
                Recordings.start_time >= start_ts - MAX_SEGMENT_DURATION,
                Recordings.start_time <= end_ts,
                Recordings.end_time >= start_ts,
            )
            .order_by(Recordings.start_time.asc())
        )

    recordings = get_clip_query(STREAM_TYPE_MAIN)
    if not recordings.exists():
        recordings = get_clip_query(STREAM_TYPE_SUB)

    lines: list[str] = []
    clip: Recordings
    for clip in recordings:
        lines.append(f"file '{clip.path}'")

        # if this is the starting clip, add an inpoint
        if clip.start_time < start_ts:
            lines.append(f"inpoint {int(start_ts - clip.start_time)}")

        # if this is the ending clip, add an outpoint
        if clip.end_time > end_ts:
            lines.append(f"outpoint {int(end_ts - clip.start_time)}")

    return lines


def _clip_stages(
    ffmpeg_path: str, runs: list[list[list[Any]]], keep_audio: bool
) -> list[_ClipStage]:
    """Plan one staging pass per stream run of a mixed clip.

    Concatenating main and sub segments directly rescales every packet to
    the first file's timebase, so a 5fps sub run replays at main's rate
    with broken timestamps. Rendering each run to its own file with one
    common track timescale first (the export's staging) leaves the final
    concat nothing to reconcile, and each file keeps its own parameter
    sets across the resolution change.
    """
    token = os.urandom(4).hex()
    # audio is copied only when both streams agree on it, as in exports
    audio_args = ["-c:a", "copy"] if keep_audio else ["-an"]
    stages: list[_ClipStage] = []

    for index, spans in enumerate(runs):
        dest = os.path.join(CACHE_DIR, f"clip_stage_{token}_{index}.mp4")
        cmd = [
            ffmpeg_path,
            "-hide_banner",
            "-y",
            "-protocol_whitelist",
            _PIPE_FILE,
            "-f",
            "concat",
            "-safe",
            "0",
            "-i",
            _STDIN,
            *audio_args,
            "-c:v",
            "copy",
            "-video_track_timescale",
            str(EXPORT_TRACK_TIMESCALE),
            "-f",
            "mp4",
            dest,
        ]
        stages.append(_ClipStage("\n".join(_span_concat_lines(spans)), dest, cmd))

    return stages


def _stage_clip_runs(stages: list[_ClipStage]) -> bool:
    """Render every stage in order, stopping at the first failure."""
    for stage in stages:
        result = sp.run(
            stage.cmd,
            input=stage.concat.encode(),
            stdout=sp.DEVNULL,
            stderr=sp.PIPE,
        )

        if result.returncode != 0:
            logger.error(
                "Failed to stage clip run, ffmpeg logs: %s",
                result.stderr[-CLIP_STDERR_LOG_BYTES:].decode("utf-8", "replace"),
            )
            return False

    return True


def _run_staged_clip_download(
    stages: list[_ClipStage], ffmpeg_cmd: list[str], file_path: str
) -> Iterator[bytes]:
    """Stage a mixed clip's runs, then stream their concatenation.

    Staging runs lazily, once the body is read, so a client that never
    reads it leaves no staged files behind.
    """
    try:
        if _stage_clip_runs(stages):
            yield from _run_clip_download(ffmpeg_cmd, file_path)
    finally:
        FilePath(file_path).unlink(missing_ok=True)

        for stage in stages:
            FilePath(stage.dest).unlink(missing_ok=True)


def _clip_plan(
    camera_name: str, start_ts: float, end_ts: float, ffmpeg_path: str
) -> tuple[list[str], list[_ClipStage]]:
    """The concat lines for a clip and any runs to stage before them.

    Main is preferred and sub fills the gaps it leaves, as the vod and
    export paths do. A range whose streams disagree on video codec cannot
    share one mp4 track without re-encoding, which a download endpoint
    should not do, so it serves the longest single-stream run instead
    (the earliest on a tie).
    """
    runs, codecs, keep_audio = _clip_runs(camera_name, start_ts, end_ts)

    if not runs:
        return _touching_clip_lines(camera_name, start_ts, end_ts), []

    if len(runs) == 1:
        return _span_concat_lines(runs[0]), []

    if len(codecs) > 1:
        # the camera name comes from the request path, so it stays out of the log
        logger.warning(
            "Clip between %s and %s spans video codecs %s; serving the "
            "longest single-stream run",
            start_ts,
            end_ts,
            sorted(codecs),
        )
        longest = max(runs, key=lambda run: sum(span[2] - span[1] for span in run))
        return _span_concat_lines(longest), []

    stages = _clip_stages(ffmpeg_path, runs, keep_audio)
    return [f"file '{stage.dest}'" for stage in stages], stages


@router.get(
    "/{camera_name}/start/{start_ts}/end/{end_ts}/clip.mp4",
    dependencies=[Depends(require_camera_access)],
    description="For iOS devices, use the master.m3u8 HLS link instead of clip.mp4. Safari does not reliably process progressive mp4 files.",
)
def recording_clip(
    request: Request,
    camera_name: str,
    start_ts: float,
    end_ts: float,
):
    config: FrigateConfig = request.app.frigate_config
    lines, stages = _clip_plan(camera_name, start_ts, end_ts, config.ffmpeg.ffmpeg_path)

    if not lines:
        return JSONResponse(
            content={
                "success": False,
                "message": "No recordings found for the specified time range",
            },
            status_code=400,
        )

    file_name = sanitize_filename(
        f"playlist_{camera_name}_{start_ts}-{end_ts}_{os.urandom(4).hex()}.txt"
    )
    file_path = os.path.join(CACHE_DIR, file_name)
    with open(file_path, "w") as file:
        file.write("".join(f"{line}\n" for line in lines))

    if len(file_name) > 1000:
        return JSONResponse(
            content={
                "success": False,
                "message": "Filename exceeded max length of 1000",
            },
            status_code=403,
        )

    ffmpeg_cmd = [
        config.ffmpeg.ffmpeg_path,
        "-hide_banner",
        "-y",
        "-protocol_whitelist",
        _PIPE_FILE,
        "-f",
        "concat",
        "-safe",
        "0",
        "-i",
        file_path,
        "-c",
        "copy",
        "-movflags",
        "frag_keyframe+empty_moov",
        "-f",
        "mp4",
        "pipe:",
    ]

    body = (
        _run_staged_clip_download(stages, ffmpeg_cmd, file_path)
        if stages
        else _run_clip_download(ffmpeg_cmd, file_path)
    )
    response = StreamingResponse(body, media_type=_VIDEO_MP4)
    # Fork (E22): the generator only unlinks the list once the body is read, so
    # the public share route removes it when a client leaves before that.
    response.playlist_path = file_path
    return response


def _build_vod_clip(
    row: Any, start: float, end: float, needs_audio: bool = False
) -> tuple[dict[str, Any], int] | None:
    """Build one nginx-vod clip dict + duration (ms) for a recording row trimmed to [start, end).

    Realization comes entirely from the shared plan_clip, so the coverage
    endpoint's realized timelines match this manifest by construction.
    """
    plan = plan_clip(row, start, end, needs_audio)

    if plan.skipped:
        return None

    clip: dict[str, Any] = {"type": "source", "path": row.path}
    if plan.clip_from_ms is not None:
        clip["clipFrom"] = plan.clip_from_ms
    if plan.key_frame_durations is not None:
        # real gaps enable keyframe-aligned sub-file segments (bootstrap
        # ladder); the whole-clip fallback keeps one segment per file,
        # the only safe cut without an index
        if plan.first_key_frame_offset_ms > 0:
            clip["firstKeyFrameOffset"] = plan.first_key_frame_offset_ms
        clip["keyFrameDurations"] = plan.key_frame_durations
    else:
        clip["keyFrameDurations"] = [plan.duration_ms]
    logger.debug(
        "VOD: added clip %s duration_ms=%s clipFrom=%s",
        row.path,
        plan.duration_ms,
        clip.get("clipFrom"),
    )
    return clip, plan.duration_ms


def _collect_vod_media_signature(
    row: Any,
    video_codecs: set[str],
    audio_presence: set[bool],
    audio_params: set[tuple[str | None, int | None]],
) -> None:
    """Record one clip's media signature into the manifest-wide sets."""
    if row.video_codec is not None:
        video_codecs.add(row.video_codec)
    audio_presence.add(row.has_audio is not False)
    # legacy rows contribute no signature, so uniformly-unknown
    # history keeps the legacy shape
    if row.has_audio is not False and (
        row.audio_codec is not None or row.audio_rate is not None
    ):
        audio_params.add((row.audio_codec, row.audio_rate))


def _vod_response(
    camera_name: str,
    start_ts: float,
    end_ts: float,
    force_discontinuity: bool = False,
    stream_preference: str | None = None,
) -> JSONResponse:
    """Build an nginx-vod mapping JSON for a camera over a timestamp range.

    Always a single-sequence mapping; quality selection happens in the
    frontend by choosing between this route and the stream-pinned routes.

    Args:
        camera_name: The camera to build the mapping for
        start_ts: Range start as a unix timestamp
        end_ts: Range end as a unix timestamp
        force_discontinuity: Emit HLS discontinuity markers between clips
        stream_preference: Pin the manifest to one stream type ("main" or
            "sub"), serving only that stream's recordings
    """
    logger.debug(
        "VOD: Generating VOD for %s from %s to %s with force_discontinuity=%s",
        camera_name,
        start_ts,
        end_ts,
        force_discontinuity,
    )
    # rows contradicting their stream's audio composition are
    # truncated-shutdown glitches
    spans = build_spans(
        manifest_intervals(resolve_coverage(camera_name, start_ts, end_ts)),
        stream_preference,
    )
    needs_audio = sequence_needs_audio(spans)

    durations: list[int] = []
    clips: list[dict[str, Any]] = []
    # gathered after glitch-nulling and span building, so the policy
    # decisions below reflect the manifest's real contents
    video_codecs: set[str] = set()
    audio_presence: set[bool] = set()
    audio_params: set[tuple[str | None, int | None]] = set()
    span_streams: set[bool] = set()
    for row, span_start, span_end, span_is_main in spans:
        logger.debug(
            "VOD: processing recording: %s start=%s end=%s duration=%s",
            row.path,
            row.start_time,
            row.end_time,
            row.duration,
        )
        built = _build_vod_clip(row, span_start, span_end, needs_audio)

        if built is None:
            continue

        clips.append(built[0])
        durations.append(built[1])
        span_streams.add(span_is_main)
        _collect_vod_media_signature(row, video_codecs, audio_presence, audio_params)

    # nginx-vod requires a uniform track count per sequence, and adding or
    # removing an audio track across an MSE discontinuity is unproven
    if len(audio_presence) > 1:
        logger.debug(
            "VOD: %s mixes audio-bearing and audio-less recordings between "
            "%s and %s; serving the range without audio",
            camera_name,
            start_ts,
            end_ts,
        )
        for clip in clips:
            clip["tracks"] = "v"

    # discontinuity mode emits per-clip init segments, letting the decoder
    # reconfigure at each boundary. Stream type counts as a signature of
    # its own: the two encoders differ in SPS/PPS even when codec name and
    # audio params match, and a single-init manifest then decode-fails on
    # players that only configure from the init segment (iOS)
    use_discontinuity = (
        len(video_codecs) > 1 or len(audio_params) > 1 or len(span_streams) > 1
    )
    if use_discontinuity:
        logger.debug(
            "VOD: %s mixes media signatures between %s and %s (video codecs "
            "%s, audio params %s, streams %s); serving a discontinuity "
            "manifest with per-clip init segments",
            camera_name,
            start_ts,
            end_ts,
            sorted(video_codecs),
            sorted(audio_params, key=str),
            sorted(span_streams),
        )

    if not clips:
        logger.error("No recordings found during the requested time range")
        return JSONResponse(
            content={
                "success": False,
                "message": "No recordings found.",
            },
            status_code=404,
        )

    if len(clips) > NGINX_VOD_MAX_CLIPS:
        logger.warning(
            "VOD range needs %d clips between %s and %s, exceeding nginx's "
            "limit of %d; playback of this range will fail. This usually "
            "means the camera produced abnormally short recording segments "
            "(check the stream's timestamps)",
            len(clips),
            start_ts,
            end_ts,
            NGINX_VOD_MAX_CLIPS,
        )

    # segmentation comes from the vod_* nginx directives plus per-clip
    # keyFrameDurations; a segment_duration field here was always ignored
    # (nginx-vod parses only camelCase segmentDuration).
    # cache stays off: nginx-vod keys its mapping cache by URI alone and
    # serves hits without calling this endpoint, which would skip
    # require_camera_access for every later request of the same URI
    content = {
        "cache": False,
        "discontinuity": force_discontinuity or use_discontinuity,
        "consistentSequenceMediaInfo": True,
        "durations": durations,
        "sequences": [{"clips": clips}],
    }
    if use_discontinuity:
        # clip-indexed naming is what makes nginx-vod emit per-clip
        # EXT-X-MAP outside of its live mode
        content["initialClipIndex"] = 1
    return JSONResponse(content=content)


@router.get(
    "/vod/{camera_name}/start/{start_ts}/end/{end_ts}",
    dependencies=[Depends(require_camera_access)],
    description="Returns an HLS playlist for the specified timestamp-range on the specified camera. Append /master.m3u8 or /index.m3u8 for HLS playback.",
)
def vod_ts(
    camera_name: str,
    start_ts: float,
    end_ts: float,
    force_discontinuity: bool = False,
):
    return _vod_response(
        camera_name, start_ts, end_ts, force_discontinuity=force_discontinuity
    )


@router.get(
    "/vod/{year_month}/{day}/{hour}/{camera_name}",
    dependencies=[Depends(require_camera_access)],
    description="Returns an HLS playlist for the specified date-time on the specified camera. Append /master.m3u8 or /index.m3u8 for HLS playback.",
)
def vod_hour_no_timezone(year_month: str, day: int, hour: int, camera_name: str):
    """VOD for specific hour. Uses the default timezone (UTC)."""
    return vod_hour(
        year_month, day, hour, camera_name, get_localzone_name().replace("/", ",")
    )


@router.get(
    "/vod/{year_month}/{day}/{hour}/{camera_name}/{tz_name}",
    dependencies=[Depends(require_camera_access)],
    description="Returns an HLS playlist for the specified date-time (with timezone) on the specified camera. Append /master.m3u8 or /index.m3u8 for HLS playback.",
)
def vod_hour(year_month: str, day: int, hour: int, camera_name: str, tz_name: str):
    parts = year_month.split("-")
    # the requested date's own offset, so an hour across a DST change is
    # right; in UTC so the hour added below is an hour of real time
    start_date = datetime(
        int(parts[0]),
        int(parts[1]),
        day,
        hour,
        tzinfo=get_timezone(tz_name.replace(",", "/")),
    ).astimezone(UTC)
    end_date = start_date + timedelta(hours=1) - timedelta(milliseconds=1)
    start_ts = start_date.timestamp()
    end_ts = end_date.timestamp()

    return vod_ts(camera_name, start_ts, end_ts)


@router.get(
    "/vod/event/{event_id}",
    dependencies=[Depends(allow_any_authenticated())],
    description="Returns an HLS playlist for the specified object. Append /master.m3u8 or /index.m3u8 for HLS playback.",
)
async def vod_event(
    request: Request,
    event_id: str,
    # a negative padding shrinks the window to nothing, and the 404 that
    # follows would clear has_clip on an event whose clip exists
    padding: int = Query(0, ge=0, le=3600, description="Padding to apply to the vod."),
):
    try:
        event: Event = await asyncio.to_thread(Event.get, Event.id == event_id)
    except DoesNotExist:
        logger.error(f"Event not found: {event_id}")
        return JSONResponse(
            content={
                "success": False,
                "message": "Event not found.",
            },
            status_code=404,
        )

    await require_camera_access(event.camera, request=request)

    end_ts = (
        datetime.now().timestamp()
        if event.end_time is None
        else (event.end_time + padding)
    )
    vod_response = await asyncio.to_thread(
        vod_ts, event.camera, event.start_time - padding, end_ts
    )

    # If the recordings are not found and the event started more than 5 minutes ago, set has_clip to false
    if (
        event.start_time < datetime.now().timestamp() - 300
        and isinstance(vod_response, JSONResponse)
        and vod_response.status_code == 404
    ):
        await asyncio.to_thread(
            Event.update(has_clip=False).where(Event.id == event_id).execute
        )

    return vod_response


@router.get(
    "/vod/clip/{camera_name}/start/{start_ts}/end/{end_ts}",
    dependencies=[Depends(require_camera_access)],
    description="Returns an HLS playlist for a timestamp range with HLS discontinuity enabled. Append /master.m3u8 or /index.m3u8 for HLS playback.",
)
def vod_clip(
    camera_name: str,
    start_ts: float,
    end_ts: float,
):
    # the tracking-details player corrects its timeline from
    # sequences[0].clips[0].clipFrom
    return _vod_response(
        camera_name,
        start_ts,
        end_ts,
        force_discontinuity=True,
    )


# registered after /vod/clip/... on purpose: both routes are six path
# segments, Starlette matches structurally in registration order, and the
# enum validation on {stream} would otherwise 422 every /vod/clip request
@router.get(
    "/vod/{camera_name}/{stream}/start/{start_ts}/end/{end_ts}",
    dependencies=[Depends(require_camera_access)],
    description="Returns an HLS playlist pinned to one stream type (main or sub) for the specified timestamp-range on the specified camera. Append /master.m3u8 or /index.m3u8 for HLS playback.",
)
def vod_ts_stream(
    camera_name: str,
    stream: VodStreamPreference,
    start_ts: float,
    end_ts: float,
    force_discontinuity: bool = False,
):
    """VOD for a timestamp range pinned to one stream type.

    How the frontend selects quality, now that mappings are always
    single-sequence.
    """
    return _vod_response(
        camera_name,
        start_ts,
        end_ts,
        force_discontinuity=force_discontinuity,
        stream_preference=stream.value,
    )


@router.get(
    "/events/{event_id}/snapshot.jpg",
    dependencies=[Depends(allow_any_authenticated())],
    description="Returns a snapshot image for the specified object id.",
)
async def event_snapshot(
    request: Request,
    event_id: str,
    params: MediaEventsSnapshotQueryParams = Depends(),
):
    event_complete = False
    jpg_bytes = None
    frame_time = 0
    try:
        event = await asyncio.to_thread(
            Event.get, Event.id == event_id, Event.end_time != None
        )
        event_complete = True
        await require_camera_access(event.camera, request=request)
        if not event.has_snapshot:
            return JSONResponse(
                content={"success": False, "message": "Snapshot not available"},
                status_code=404,
            )
        snapshot_settings = _resolve_snapshot_settings(
            request.app.frigate_config.cameras[event.camera].snapshots, params
        )
        jpg_bytes, frame_time = get_event_snapshot_bytes(
            event,
            ext="jpg",
            timestamp=snapshot_settings["timestamp"],
            bounding_box=snapshot_settings["bounding_box"],
            crop=snapshot_settings["crop"],
            height=snapshot_settings["height"],
            quality=snapshot_settings["quality"],
            timestamp_style=request.app.frigate_config.cameras[
                event.camera
            ].timestamp_style,
            colormap=request.app.frigate_config.model_for_camera(event.camera).colormap,
        )
    except DoesNotExist:
        # see if the object is currently being tracked
        try:
            camera_states: list[CameraState] = (
                request.app.detected_frames_processor.get_camera_states()
            )
            for camera_state in camera_states:
                if event_id in camera_state.tracked_objects:
                    tracked_obj = camera_state.tracked_objects.get(event_id)
                    if tracked_obj is not None:
                        await require_camera_access(camera_state.name, request=request)
                        snapshot_settings = _resolve_snapshot_settings(
                            camera_state.camera_config.snapshots, params
                        )
                        jpg_bytes, frame_time = tracked_obj.get_img_bytes(
                            ext="jpg",
                            timestamp=snapshot_settings["timestamp"],
                            bounding_box=snapshot_settings["bounding_box"],
                            crop=snapshot_settings["crop"],
                            height=snapshot_settings["height"],
                            quality=snapshot_settings["quality"],
                        )
        except HTTPException:
            raise
        except Exception:
            return JSONResponse(
                content={"success": False, "message": "Ongoing event not found"},
                status_code=404,
            )
    except HTTPException:
        raise
    except Exception:
        return JSONResponse(
            content={"success": False, "message": "Unknown error occurred"},
            status_code=404,
        )

    if jpg_bytes is None:
        return JSONResponse(
            content={"success": False, "message": "Live frame not available"},
            status_code=404,
        )

    headers = {
        "Content-Type": _IMAGE_JPEG,
        "Cache-Control": _PRIVATE_YEAR_CACHE_CONTROL if event_complete else "no-store",
        "X-Frame-Time": str(frame_time),
    }

    if params.download:
        headers["Content-Disposition"] = f"attachment; filename=snapshot-{event_id}.jpg"

    return Response(
        jpg_bytes,
        media_type=_IMAGE_JPEG,
        headers=headers,
    )


@router.get(
    "/events/{event_id}/thumbnail.{extension}",
    dependencies=[Depends(allow_any_authenticated())],
)
async def event_thumbnail(
    request: Request,
    event_id: str,
    extension: Extension,
    max_cache_age: int = Query(
        2592000, description="Max cache age in seconds. Default 30 days in seconds."
    ),
    format: str = Query(default="ios", json_schema_extra={"enum": ["ios", "android"]}),
):
    thumbnail_bytes = None
    event_complete = False
    try:
        event: Event = await asyncio.to_thread(Event.get, Event.id == event_id)
        await require_camera_access(event.camera, request=request)
        if event.end_time is not None:
            event_complete = True

        thumbnail_bytes = get_event_thumbnail_bytes(event)
    except DoesNotExist:
        thumbnail_bytes = None

    if not thumbnail_bytes:
        # see if the object is currently being tracked
        try:
            camera_states = request.app.detected_frames_processor.get_camera_states()
            for camera_state in camera_states:
                if event_id in camera_state.tracked_objects:
                    tracked_obj = camera_state.tracked_objects.get(event_id)
                    if tracked_obj is not None:
                        await require_camera_access(camera_state.name, request=request)
                        thumbnail_bytes = tracked_obj.get_thumbnail(extension.value)
        except HTTPException:
            raise
        except Exception:
            return JSONResponse(
                content={"success": False, "message": _EVENT_NOT_FOUND},
                status_code=404,
            )

    if not thumbnail_bytes:
        return JSONResponse(
            content={"success": False, "message": _EVENT_NOT_FOUND},
            status_code=404,
        )

    img_as_np = np.frombuffer(thumbnail_bytes, dtype=np.uint8)
    img = cv2.imdecode(img_as_np, flags=1)

    if img is None:
        # thumbnail on disk is truncated or corrupt
        return JSONResponse(
            content={"success": False, "message": "Event not found"},
            status_code=404,
        )

    # android notifications prefer a 2:1 ratio
    if format == "android":
        img = cv2.copyMakeBorder(
            img,
            0,
            0,
            int(img.shape[1] * 0.5),
            int(img.shape[1] * 0.5),
            cv2.BORDER_CONSTANT,
            (0, 0, 0),
        )

    quality_params = None
    if extension in (Extension.jpg, Extension.jpeg):
        quality_params = [int(cv2.IMWRITE_JPEG_QUALITY), 70]
    elif extension == Extension.webp:
        quality_params = [int(cv2.IMWRITE_WEBP_QUALITY), 60]

    _, encoded = cv2.imencode(f".{extension.value}", img, quality_params)
    thumbnail_bytes = encoded.tobytes()

    return Response(
        thumbnail_bytes,
        media_type=extension.get_mime_type(),
        headers={
            "Cache-Control": f"private, max-age={_resolve_cache_age(max_cache_age)}"
            if event_complete
            else "no-store",
        },
    )


@router.get("/{camera_name}/grid.jpg", dependencies=[Depends(require_camera_access)])
def grid_snapshot(
    request: Request, camera_name: str, color: str = "green", font_scale: float = 0.5
):
    if camera_name in request.app.frigate_config.cameras:
        detect = request.app.frigate_config.cameras[camera_name].detect
        frame_processor: TrackedObjectProcessor = request.app.detected_frames_processor
        frame = frame_processor.get_current_frame(camera_name, {})
        retry_interval = float(
            request.app.frigate_config.cameras.get(camera_name).ffmpeg.retry_interval
            or 10
        )

        if frame is None or datetime.now().timestamp() > (
            frame_processor.get_current_frame_time(camera_name) + retry_interval
        ):
            return JSONResponse(
                content={"success": False, "message": "Unable to get valid frame"},
                status_code=500,
            )

        try:
            grid = (
                Regions.select(Regions.grid)
                .where(Regions.camera == camera_name)
                .get()
                .grid
            )
        except DoesNotExist:
            return JSONResponse(
                content={"success": False, "message": "Unable to get region grid"},
                status_code=500,
            )

        color_arg = color.lower()

        if color_arg == "red":
            draw_color = (0, 0, 255)
        elif color_arg == "blue":
            draw_color = (255, 0, 0)
        elif color_arg == "black":
            draw_color = (0, 0, 0)
        elif color_arg == "white":
            draw_color = (255, 255, 255)
        else:
            draw_color = (0, 255, 0)  # green

        grid_size = len(grid)
        grid_coef = 1.0 / grid_size
        width = detect.width
        height = detect.height
        for x in range(grid_size):
            for y in range(grid_size):
                cell = grid[x][y]

                if len(cell["sizes"]) == 0:
                    continue

                std_dev = round(cell["std_dev"] * width, 2)
                mean = round(cell["mean"] * width, 2)
                cv2.rectangle(
                    frame,
                    (int(x * grid_coef * width), int(y * grid_coef * height)),
                    (
                        int((x + 1) * grid_coef * width),
                        int((y + 1) * grid_coef * height),
                    ),
                    draw_color,
                    2,
                )
                cv2.putText(
                    frame,
                    f"#: {len(cell['sizes'])}",
                    (
                        int(x * grid_coef * width + 10),
                        int((y * grid_coef + 0.02) * height),
                    ),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    fontScale=font_scale,
                    color=draw_color,
                    thickness=2,
                )
                cv2.putText(
                    frame,
                    f"std: {std_dev}",
                    (
                        int(x * grid_coef * width + 10),
                        int((y * grid_coef + 0.05) * height),
                    ),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    fontScale=font_scale,
                    color=draw_color,
                    thickness=2,
                )
                cv2.putText(
                    frame,
                    f"avg: {mean}",
                    (
                        int(x * grid_coef * width + 10),
                        int((y * grid_coef + 0.08) * height),
                    ),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    fontScale=font_scale,
                    color=draw_color,
                    thickness=2,
                )

        _, jpg = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), 70])

        return Response(
            jpg.tobytes(),
            media_type=_IMAGE_JPEG,
            headers={"Cache-Control": "no-store"},
        )
    else:
        return JSONResponse(
            content={"success": False, "message": _CAMERA_NOT_FOUND},
            status_code=404,
        )


@router.delete(
    "/{camera_name}/region_grid", dependencies=[Depends(require_role(["admin"]))]
)
def clear_region_grid(request: Request, camera_name: str):
    """Clear the region grid for a camera."""
    if camera_name not in request.app.frigate_config.cameras:
        return JSONResponse(
            content={"success": False, "message": _CAMERA_NOT_FOUND},
            status_code=404,
        )

    # store an empty grid instead of deleting the row so the grid is
    # rebuilt from newly tracked objects and not from all past history
    region = {
        Regions.camera: camera_name,
        Regions.grid: create_empty_regions_grid(),
        Regions.last_update: datetime.now().timestamp(),
    }
    (
        Regions.insert(region)
        .on_conflict(
            conflict_target=[Regions.camera],
            update=region,
        )
        .execute()
    )
    return JSONResponse(
        content={"success": True, "message": "Region grid cleared"},
    )


@router.get(
    "/events/{event_id}/snapshot-clean.webp",
    dependencies=[Depends(allow_any_authenticated())],
)
async def event_snapshot_clean(request: Request, event_id: str, download: bool = False):
    webp_bytes = None
    event_complete = False
    try:
        event = await asyncio.to_thread(Event.get, Event.id == event_id)
        event_complete = event.end_time is not None
        await require_camera_access(event.camera, request=request)
        snapshot_config = request.app.frigate_config.cameras[event.camera].snapshots
        if not (snapshot_config.enabled and event.has_snapshot):
            return JSONResponse(
                content={
                    "success": False,
                    "message": "Snapshots must be enabled in the config",
                },
                status_code=404,
            )
        if event.end_time is None:
            # see if the object is currently being tracked
            try:
                camera_states = (
                    request.app.detected_frames_processor.get_camera_states()
                )
                for camera_state in camera_states:
                    if event_id in camera_state.tracked_objects:
                        tracked_obj = camera_state.tracked_objects.get(event_id)
                        if tracked_obj is not None:
                            webp_bytes = tracked_obj.get_clean_webp()
                            break
            except Exception:
                return JSONResponse(
                    content={"success": False, "message": _EVENT_NOT_FOUND},
                    status_code=404,
                )
        elif not event.has_snapshot:
            return JSONResponse(
                content={"success": False, "message": "Snapshot not available"},
                status_code=404,
            )
    except DoesNotExist:
        return JSONResponse(
            content={"success": False, "message": _EVENT_NOT_FOUND}, status_code=404
        )
    if webp_bytes is None:
        try:
            image_path, is_clean_snapshot = get_event_snapshot_path(
                event, clean_only=True
            )
            if not is_clean_snapshot or image_path is None:
                return JSONResponse(
                    content={
                        "success": False,
                        "message": "Clean snapshot not available",
                    },
                    status_code=404,
                )

            if image_path.endswith(".webp"):
                webp_bytes = await asyncio.to_thread(FilePath(image_path).read_bytes)
            else:
                image = load_event_snapshot_image(event, clean_only=True)[0]
                if image is None:
                    return JSONResponse(
                        content={
                            "success": False,
                            "message": "Unable to load clean snapshot for event",
                        },
                        status_code=400,
                    )

                ret, webp_data = cv2.imencode(
                    ".webp", image, get_image_quality_params("webp", None)
                )
                if not ret:
                    return JSONResponse(
                        content={
                            "success": False,
                            "message": "Unable to convert snapshot to webp",
                        },
                        status_code=400,
                    )

                webp_bytes = webp_data.tobytes()
        except Exception:
            logger.error(f"Unable to load clean snapshot for event: {event.id}")
            return JSONResponse(
                content={
                    "success": False,
                    "message": "Unable to load clean snapshot for event",
                },
                status_code=400,
            )

    headers = {
        "Content-Type": _IMAGE_WEBP,
        "Cache-Control": _PRIVATE_YEAR_CACHE_CONTROL if event_complete else "no-cache",
    }

    if download:
        headers["Content-Disposition"] = (
            f"attachment; filename=snapshot-{event_id}-clean.webp"
        )

    return Response(
        webp_bytes,
        media_type=_IMAGE_WEBP,
        headers=headers,
    )


@router.get(
    "/events/{event_id}/clip.mp4",
    dependencies=[Depends(allow_any_authenticated())],
)
async def event_clip(
    request: Request,
    event_id: str,
    padding: int = Query(0, description="Padding to apply to clip."),
):
    try:
        event: Event = await asyncio.to_thread(Event.get, Event.id == event_id)
    except DoesNotExist:
        return JSONResponse(
            content={"success": False, "message": _EVENT_NOT_FOUND}, status_code=404
        )

    await require_camera_access(event.camera, request=request)

    if not event.has_clip:
        return JSONResponse(
            content={"success": False, "message": "Clip not available"}, status_code=404
        )

    end_ts = (
        datetime.now().timestamp()
        if event.end_time is None
        else event.end_time + padding
    )
    return await asyncio.to_thread(
        recording_clip, request, event.camera, event.start_time - padding, end_ts
    )


@router.get(
    "/review/{review_id}/clip.mp4",
    dependencies=[Depends(allow_any_authenticated())],
)
async def review_clip(
    request: Request,
    review_id: str,
    padding: int = Query(0, description="Padding to apply to clip."),
):
    try:
        review: ReviewSegment = await asyncio.to_thread(
            ReviewSegment.get, ReviewSegment.id == review_id
        )
    except DoesNotExist:
        return JSONResponse(
            content={"success": False, "message": "Review not found"}, status_code=404
        )

    await require_camera_access(review.camera, request=request)

    end_ts = (
        datetime.now().timestamp()
        if review.end_time is None
        else review.end_time + padding
    )
    return await asyncio.to_thread(
        recording_clip, request, review.camera, review.start_time - padding, end_ts
    )


@router.get(
    "/events/{event_id}/preview.gif",
    dependencies=[Depends(allow_any_authenticated())],
)
async def event_preview(request: Request, event_id: str):
    try:
        event: Event = await asyncio.to_thread(Event.get, Event.id == event_id)
    except DoesNotExist:
        return JSONResponse(
            content={"success": False, "message": _EVENT_NOT_FOUND}, status_code=404
        )

    await require_camera_access(event.camera, request=request)

    start_ts = event.start_time
    end_ts = start_ts + (
        min(event.end_time - event.start_time, 20) if event.end_time else 20
    )
    return await preview_gif(request, event.camera, start_ts, end_ts)


@router.get(
    "/{camera_name}/start/{start_ts}/end/{end_ts}/preview.gif",
    dependencies=[Depends(require_camera_access)],
)
async def preview_gif(
    request: Request,
    camera_name: str,
    start_ts: float,
    end_ts: float,
    max_cache_age: int = Query(
        2592000, description="Max cache age in seconds. Default 30 days in seconds."
    ),
):
    if datetime.fromtimestamp(start_ts) < datetime.now().replace(minute=0, second=0):
        # has preview mp4
        preview_query = (
            Previews.select(
                Previews.camera,
                Previews.path,
                Previews.duration,
                Previews.start_time,
                Previews.end_time,
            )
            .where(
                Previews.start_time.between(start_ts, end_ts)
                | Previews.end_time.between(start_ts, end_ts)
                | ((start_ts > Previews.start_time) & (end_ts < Previews.end_time))
            )
            .where(Previews.camera == camera_name)
            # the earliest overlapping preview, the one that holds start_ts
            .order_by(Previews.start_time.asc())
            .limit(1)
        )
        try:
            preview: Previews = await asyncio.to_thread(preview_query.get)
        except DoesNotExist:
            return JSONResponse(
                content={"success": False, "message": _PREVIEW_NOT_FOUND},
                status_code=404,
            )

        # a preview that starts after start_ts is read from its beginning; a
        # negative diff wrapped to the wrong second (-30 % 60 is 30)
        clip_start = max(start_ts, preview.start_time)
        diff = clip_start - preview.start_time
        minutes = int(diff / 60)
        seconds = int(diff % 60)
        config: FrigateConfig = request.app.frigate_config
        ffmpeg_cmd = [
            config.ffmpeg.ffmpeg_path,
            "-hide_banner",
            "-loglevel",
            "warning",
            "-ss",
            f"00:{minutes}:{seconds}",
            "-t",
            f"{end_ts - clip_start}",
            "-i",
            preview.path,
            "-r",
            "8",
            "-vf",
            "setpts=0.12*PTS",
            "-loop",
            "0",
            "-c:v",
            "gif",
            "-f",
            "gif",
            "-",
        ]

        process = await asyncio.to_thread(
            sp.run,
            ffmpeg_cmd,
            capture_output=True,
        )

        if process.returncode != 0:
            logger.error(process.stderr)
            return JSONResponse(
                content={"success": False, "message": _UNABLE_TO_CREATE_PREVIEW_GIF},
                status_code=500,
            )

        gif_bytes = process.stdout
    else:
        # need to generate from existing images
        preview_dir = os.path.join(CACHE_DIR, "preview_frames")

        # the directory holds every camera's frames, so it is scanned in a
        # thread; a missing directory selects nothing
        camera_files = await asyncio.to_thread(
            select_preview_frames, preview_dir, camera_name, start_ts, end_ts
        )

        selected_previews = []

        for file in camera_files:
            selected_previews.append(f"file '{os.path.join(preview_dir, file)}'")
            selected_previews.append("duration 0.12")

        if not selected_previews:
            return JSONResponse(
                content={"success": False, "message": _PREVIEW_NOT_FOUND},
                status_code=404,
            )

        last_file = selected_previews[-2]
        selected_previews.append(last_file)
        config: FrigateConfig = request.app.frigate_config

        ffmpeg_cmd = [
            config.ffmpeg.ffmpeg_path,
            "-hide_banner",
            "-loglevel",
            "warning",
            "-f",
            "concat",
            "-y",
            "-protocol_whitelist",
            _PIPE_FILE,
            "-safe",
            "0",
            "-i",
            _STDIN,
            "-loop",
            "0",
            "-c:v",
            "gif",
            "-f",
            "gif",
            "-",
        ]

        process = await asyncio.to_thread(
            sp.run,
            ffmpeg_cmd,
            input=str.encode("\n".join(selected_previews)),
            capture_output=True,
        )

        if process.returncode != 0:
            logger.error(process.stderr)
            return JSONResponse(
                content={"success": False, "message": _UNABLE_TO_CREATE_PREVIEW_GIF},
                status_code=500,
            )

        gif_bytes = process.stdout

    return Response(
        gif_bytes,
        media_type="image/gif",
        headers={
            "Cache-Control": f"private, max-age={_resolve_cache_age(max_cache_age)}",
            "Content-Type": "image/gif",
        },
    )


@router.get(
    "/{camera_name}/start/{start_ts}/end/{end_ts}/preview.mp4",
    dependencies=[Depends(require_camera_access)],
)
async def preview_mp4(
    request: Request,
    camera_name: str,
    start_ts: float,
    end_ts: float,
    max_cache_age: int = Query(
        604800, description="Max cache age in seconds. Default 7 days in seconds."
    ),
):
    file_name = sanitize_filename(f"preview_{camera_name}_{start_ts}-{end_ts}.mp4")

    if len(file_name) > 1000:
        return JSONResponse(
            content=(
                {
                    "success": False,
                    "message": "Filename exceeded max length of 1000 characters.",
                }
            ),
            status_code=403,
        )

    path = os.path.join(CACHE_DIR, file_name)

    if datetime.fromtimestamp(start_ts) < datetime.now().replace(minute=0, second=0):
        # has preview mp4
        preview_query = (
            Previews.select(
                Previews.camera,
                Previews.path,
                Previews.duration,
                Previews.start_time,
                Previews.end_time,
            )
            .where(
                Previews.start_time.between(start_ts, end_ts)
                | Previews.end_time.between(start_ts, end_ts)
                | ((start_ts > Previews.start_time) & (end_ts < Previews.end_time))
            )
            .where(Previews.camera == camera_name)
            # the earliest overlapping preview, the one that holds start_ts
            .order_by(Previews.start_time.asc())
            .limit(1)
        )
        try:
            preview: Previews = await asyncio.to_thread(preview_query.get)
        except DoesNotExist:
            preview = None

        if not preview:
            return JSONResponse(
                content={"success": False, "message": _PREVIEW_NOT_FOUND},
                status_code=404,
            )

        # a preview that starts after start_ts is read from its beginning; a
        # negative diff wrapped to the wrong second (-30 % 60 is 30)
        clip_start = max(start_ts, preview.start_time)
        diff = clip_start - preview.start_time
        minutes = int(diff / 60)
        seconds = int(diff % 60)
        config: FrigateConfig = request.app.frigate_config
        ffmpeg_cmd = [
            config.ffmpeg.ffmpeg_path,
            "-hide_banner",
            "-loglevel",
            "warning",
            "-y",
            "-ss",
            f"00:{minutes}:{seconds}",
            "-t",
            f"{end_ts - clip_start}",
            "-i",
            preview.path,
            "-r",
            "8",
            "-vf",
            "setpts=0.12*PTS",
            "-c:v",
            "libx264",
            "-movflags",
            "+faststart",
            path,
        ]

        process = await asyncio.to_thread(
            sp.run,
            ffmpeg_cmd,
            capture_output=True,
        )

        if process.returncode != 0:
            logger.error(process.stderr)
            return JSONResponse(
                content={"success": False, "message": _UNABLE_TO_CREATE_PREVIEW_GIF},
                status_code=500,
            )

    else:
        # need to generate from existing images
        preview_dir = os.path.join(CACHE_DIR, "preview_frames")

        # the directory holds every camera's frames, so it is scanned in a
        # thread; a missing directory selects nothing
        camera_files = await asyncio.to_thread(
            select_preview_frames, preview_dir, camera_name, start_ts, end_ts
        )

        selected_previews = []

        for file in camera_files:
            selected_previews.append(f"file '{os.path.join(preview_dir, file)}'")
            selected_previews.append("duration 0.12")

        if not selected_previews:
            return JSONResponse(
                content={"success": False, "message": _PREVIEW_NOT_FOUND},
                status_code=404,
            )

        last_file = selected_previews[-2]
        selected_previews.append(last_file)
        config: FrigateConfig = request.app.frigate_config

        ffmpeg_cmd = [
            config.ffmpeg.ffmpeg_path,
            "-hide_banner",
            "-loglevel",
            "warning",
            "-f",
            "concat",
            "-y",
            "-protocol_whitelist",
            _PIPE_FILE,
            "-safe",
            "0",
            "-i",
            _STDIN,
            "-c:v",
            "libx264",
            "-movflags",
            "+faststart",
            path,
        ]

        process = await asyncio.to_thread(
            sp.run,
            ffmpeg_cmd,
            input=str.encode("\n".join(selected_previews)),
            capture_output=True,
        )

        if process.returncode != 0:
            logger.error(process.stderr)
            return JSONResponse(
                content={"success": False, "message": _UNABLE_TO_CREATE_PREVIEW_GIF},
                status_code=500,
            )

    headers = {
        "Content-Description": "File Transfer",
        "Cache-Control": f"private, max-age={_resolve_cache_age(max_cache_age)}",
        "Content-Type": _VIDEO_MP4,
        "Content-Length": str(os.path.getsize(path)),
        # nginx: https://nginx.org/en/docs/http/ngx_http_proxy_module.html#proxy_ignore_headers
        "X-Accel-Redirect": f"/cache/{file_name}",
    }

    return FileResponse(
        path,
        media_type=_VIDEO_MP4,
        filename=file_name,
        headers=headers,
    )


@router.get(
    "/review/{event_id}/preview",
    dependencies=[Depends(allow_any_authenticated())],
)
async def review_preview(
    request: Request,
    event_id: str,
    format: str = Query(default="gif", json_schema_extra={"enum": ["gif", "mp4"]}),
):
    try:
        review: ReviewSegment = await asyncio.to_thread(
            ReviewSegment.get, ReviewSegment.id == event_id
        )
    except DoesNotExist:
        return JSONResponse(
            content=({"success": False, "message": "Review segment not found"}),
            status_code=404,
        )

    await require_camera_access(review.camera, request=request)

    padding = 8
    start_ts = review.start_time - padding
    end_ts = (
        review.end_time + padding if review.end_time else datetime.now().timestamp()
    )

    if format == "gif":
        return await preview_gif(request, review.camera, start_ts, end_ts)
    else:
        return await preview_mp4(request, review.camera, start_ts, end_ts)


@router.get(
    "/preview/{file_name}/thumbnail.jpg",
    dependencies=[Depends(allow_any_authenticated())],
)
@router.get(
    "/preview/{file_name}/thumbnail.webp",
    dependencies=[Depends(allow_any_authenticated())],
)
async def preview_thumbnail(request: Request, file_name: str):
    """Get a thumbnail from the cached preview frames."""
    if len(file_name) > 1000:
        return JSONResponse(
            content=(
                {"success": False, "message": "Filename exceeded max length of 1000"}
            ),
            status_code=403,
        )

    # Extract camera name from preview filename (format: preview_{camera}-{timestamp}.ext)
    if not file_name.startswith("preview_"):
        return JSONResponse(
            content={"success": False, "message": "Invalid preview filename"},
            status_code=400,
        )
    # Use rsplit to handle camera names containing dashes (e.g. front-door)
    name_part = file_name[len("preview_") :].rsplit(".", 1)[0]  # strip extension
    camera_name = name_part.rsplit("-", 1)[0]  # split off timestamp
    await require_camera_access(camera_name, request=request)

    preview_path = safe_join(CACHE_DIR, "preview_frames", file_name)

    if preview_path is None:
        return JSONResponse(
            content={"success": False, "message": "Invalid preview filename"},
            status_code=400,
        )

    try:
        jpg_bytes = await asyncio.to_thread(FilePath(preview_path).read_bytes)
    except FileNotFoundError:
        return JSONResponse(
            content=({"success": False, "message": "Image file not found"}),
            status_code=404,
        )

    return Response(
        jpg_bytes,
        media_type=_IMAGE_WEBP,
        headers={
            "Content-Type": _IMAGE_WEBP,
            "Cache-Control": _PRIVATE_YEAR_CACHE_CONTROL,
        },
    )


####################### dynamic routes ###########################


@router.get(
    "/{camera_name}/{label}/best.jpg", dependencies=[Depends(require_camera_access)]
)
@router.get(
    "/{camera_name}/{label}/thumbnail.jpg",
    dependencies=[Depends(require_camera_access)],
)
async def label_thumbnail(request: Request, camera_name: str, label: str):
    label = unquote(label)
    event_query = Event.select(fn.MAX(Event.id)).where(Event.camera == camera_name)
    if label != "any":
        event_query = event_query.where(Event.label == label)

    try:
        event_id = await asyncio.to_thread(event_query.scalar)
        # MAX() over no rows returns None rather than raising DoesNotExist
        if event_id is None:
            raise DoesNotExist

        return await event_thumbnail(request, event_id, Extension.jpg, 60)
    except DoesNotExist:
        frame = np.zeros((175, 175, 3), np.uint8)
        _, jpg = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), 70])

        return Response(
            jpg.tobytes(),
            media_type=_IMAGE_JPEG,
            headers={"Cache-Control": "no-store"},
        )


@router.get(
    "/{camera_name}/{label}/clip.mp4", dependencies=[Depends(require_camera_access)]
)
async def label_clip(request: Request, camera_name: str, label: str):
    label = unquote(label)
    event_query = Event.select(fn.MAX(Event.id)).where(
        Event.camera == camera_name, Event.has_clip == True
    )
    if label != "any":
        event_query = event_query.where(Event.label == label)

    try:
        event = await asyncio.to_thread(event_query.get)

        return await event_clip(request, event.id, 0)
    except DoesNotExist:
        return JSONResponse(
            content={"success": False, "message": _EVENT_NOT_FOUND}, status_code=404
        )


@router.get(
    "/{camera_name}/{label}/snapshot.jpg", dependencies=[Depends(require_camera_access)]
)
async def label_snapshot(request: Request, camera_name: str, label: str):
    """Returns the snapshot image from the latest event for the given camera and label combo"""
    label = unquote(label)
    if label == "any":
        event_query = (
            Event.select(Event.id)
            .where(Event.camera == camera_name)
            .where(Event.has_snapshot == True)
            .order_by(Event.start_time.desc())
        )
    else:
        event_query = (
            Event.select(Event.id)
            .where(Event.camera == camera_name)
            .where(Event.label == label)
            .where(Event.has_snapshot == True)
            .order_by(Event.start_time.desc())
        )

    try:
        event: Event = await asyncio.to_thread(event_query.get)
        return await event_snapshot(request, event.id, MediaEventsSnapshotQueryParams())
    except DoesNotExist:
        frame = np.zeros((720, 1280, 3), np.uint8)
        _, jpg = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), 70])

        return Response(
            jpg.tobytes(),
            media_type=_IMAGE_JPEG,
        )
