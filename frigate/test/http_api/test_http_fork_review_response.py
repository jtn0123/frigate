"""Review responses use epoch seconds and only list entries carry user status."""

from frigate.api.defs.response.review_response import (
    ReviewSegmentResponse,
    UserReviewSegmentResponse,
)
from frigate.models import ReviewSegment, UserReviewStatus
from frigate.test.http_api.base_http_test import AuthTestClient, BaseTestHttp


class TestReviewResponse(BaseTestHttp):
    def setUp(self):
        super().setUp([ReviewSegment, UserReviewStatus])

    def test_ongoing_review(self):
        self.insert_mock_review_segment(
            "ongoing", start_time=100.25, data={"detections": ["ev"]}
        )
        ReviewSegment.update(end_time=None).where(
            ReviewSegment.id == "ongoing"
        ).execute()
        with AuthTestClient(self.create_app()) as client:
            listing = client.get("/review?before=110&after=90").json()
            item = UserReviewSegmentResponse.model_validate(listing[0])
            self.assertFalse(item.has_been_reviewed)
            for path in ("/review/ongoing", "/review/event/ev"):
                response = client.get(path)
                self.assertEqual(response.status_code, 200)
                review = ReviewSegmentResponse.model_validate(response.json())
                self.assertEqual(review.start_time, 100.25)
                self.assertIsNone(review.end_time)
                self.assertEqual(review.data, {"detections": ["ev"]})
                self.assertNotIn("has_been_reviewed", response.json())
