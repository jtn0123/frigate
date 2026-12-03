"""Request body for discovery of a configured Reolink camera."""

from pydantic import BaseModel, SecretStr


class ReolinkDetectBody(BaseModel):
    """Camera login, sent in the body so request lines and access logs omit it."""

    host: str
    username: str
    password: SecretStr
