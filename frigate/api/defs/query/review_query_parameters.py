from typing import Annotated

from pydantic import BaseModel, Field
from pydantic.json_schema import SkipJsonSchema

from frigate.review.types import SeverityEnum

# The largest page a client asks for. The Android day pager reads at most 8
# pages; each asks for 1000 rows plus the rows tied at the previous page's
# oldest start time, so even when every row ties it asks for at most 8 x 1000.
REVIEW_LIMIT_MAX = 8000
ReviewLimit = Annotated[int, Field(ge=0, le=REVIEW_LIMIT_MAX)]


class ReviewQueryParams(BaseModel):
    cameras: str = "all"
    labels: str = "all"
    zones: str = "all"
    reviewed: int | SkipJsonSchema[None] = None
    limit: ReviewLimit | SkipJsonSchema[None] = None
    severity: SeverityEnum | SkipJsonSchema[None] = None
    before: float | SkipJsonSchema[None] = None
    after: float | SkipJsonSchema[None] = None
    sort: str | SkipJsonSchema[None] = None


class ReviewSummaryQueryParams(BaseModel):
    cameras: str = "all"
    labels: str = "all"
    zones: str = "all"
    timezone: str = "utc"


class ReviewActivityMotionQueryParams(BaseModel):
    cameras: str = "all"
    before: float | SkipJsonSchema[None] = None
    after: float | SkipJsonSchema[None] = None
    # seconds per bucket: 0 divides by zero and over 3600 makes a zero chunk
    scale: int = Field(30, ge=1, le=3600)
