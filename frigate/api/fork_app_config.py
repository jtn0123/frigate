"""Compact configuration consumed by Frigate Viewer."""

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel

from frigate.api.auth import allow_any_authenticated
from frigate.api.defs.tags import Tags
from frigate.api.fork_config_scope import visible_config_names
from frigate.config import FrigateConfig
from frigate.util.live_streams import generated_transcode_streams

router = APIRouter(tags=[Tags.app])


class ViewerCameraUi(BaseModel):
    order: int
    dashboard: bool


class ViewerDetectSize(BaseModel):
    width: int | None
    height: int | None


class ViewerLiveStreams(BaseModel):
    streams: dict[str, str]


class ViewerCamera(BaseModel):
    friendly_name: str | None
    enabled: bool
    ui: ViewerCameraUi
    detect: ViewerDetectSize
    live: ViewerLiveStreams
    onvif_configured: bool


class ViewerModelAttributes(BaseModel):
    all_attributes: list[str]
    attributes_map: dict[str, list[str]]


class ViewerConfig(BaseModel):
    cameras: dict[str, ViewerCamera]
    stream_names: list[str] | None
    models: list[ViewerModelAttributes]
    refresh_time: int
    semantic_search_enabled: bool


@router.get("/fork/app/config", dependencies=[Depends(allow_any_authenticated())])
def viewer_config(request: Request) -> ViewerConfig:
    """Return camera presentation settings and server capabilities for the viewer."""
    config: FrigateConfig = request.app.frigate_config
    streams = getattr(config.go2rtc, "streams", None)
    generated = generated_transcode_streams(config)
    allowed, stream_names = visible_config_names(
        request, set(streams or ()) | set(generated)
    )
    return ViewerConfig(
        cameras={
            name: ViewerCamera(
                friendly_name=camera.friendly_name,
                enabled=camera.enabled,
                ui=ViewerCameraUi(order=camera.ui.order, dashboard=camera.ui.dashboard),
                detect=ViewerDetectSize(
                    width=camera.detect.width, height=camera.detect.height
                ),
                live=ViewerLiveStreams(streams=camera.live.streams),
                onvif_configured=bool(camera.onvif.host.strip()),
            )
            for name, camera in config.cameras.items()
            if name in allowed
        },
        stream_names=(
            sorted(stream_names) if streams is not None or generated else None
        ),
        models=[
            ViewerModelAttributes(
                all_attributes=sorted(model.all_attributes),
                attributes_map=model.attributes_map,
            )
            for model in config.models
        ],
        refresh_time=config.auth.refresh_time,
        semantic_search_enabled=config.semantic_search.enabled,
    )
