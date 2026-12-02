"""Select the camera and stream configuration visible to a caller."""

from collections.abc import Iterable

from fastapi import Request

from frigate.api.auth import _get_stream_owner_cameras
from frigate.api.media_auth import role_has_full_access
from frigate.models import User


def visible_config_names(
    request: Request, stream_names: Iterable[str]
) -> tuple[set[str], set[str]]:
    """Return configured cameras and streams this role can access."""
    config = request.app.frigate_config
    role = request.headers.get("remote-role", "")
    cameras = set(config.cameras)
    if role_has_full_access(role, config.auth.roles):
        return cameras, set(stream_names)

    allowed = set(User.get_allowed_cameras(role, config.auth.roles, cameras))
    return allowed, {
        name
        for name in stream_names
        if _get_stream_owner_cameras(request, name) & allowed
    }
