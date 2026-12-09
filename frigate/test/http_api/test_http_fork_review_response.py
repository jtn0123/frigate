"""Review responses use epoch seconds and carry per-user review status."""

from frigate.api.defs.response.review_response import UserReviewSegmentResponse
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
                review = UserReviewSegmentResponse.model_validate(response.json())
                self.assertEqual(review.start_time, 100.25)
                self.assertIsNone(review.end_time)
                self.assertEqual(review.data, {"detections": ["ev"]})
                self.assertFalse(review.has_been_reviewed)

    def test_single_review_routes_report_per_user_reviewed_status(self):
        self.insert_mock_review_segment(
            "rev-1",
            start_time=200.0,
            end_time=220.0,
            data={"detections": ["ev-1"]},
        )
        UserReviewStatus.create(
            user_id="alice", review_segment="rev-1", has_been_reviewed=True
        )
        UserReviewStatus.create(
            user_id="carol", review_segment="rev-1", has_been_reviewed=False
        )
        with AuthTestClient(self.create_app()) as client:
            for path in ("/review/rev-1", "/review/event/ev-1"):
                for user, expected in (
                    ("alice", True),
                    ("bob", False),
                    ("carol", False),
                ):
                    with self.subTest(path=path, user=user):
                        response = client.get(
                            path,
                            headers={"remote-user": user, "remote-role": "admin"},
                        )
                        self.assertEqual(response.status_code, 200)
                        review = UserReviewSegmentResponse.model_validate(
                            response.json()
                        )
                        self.assertEqual(review.has_been_reviewed, expected)
