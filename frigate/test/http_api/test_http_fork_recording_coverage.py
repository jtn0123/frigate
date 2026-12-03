"""Validate real recordings/coverage replies against RecordingCoverageResponse (fork B68)."""

import json
from copy import deepcopy
from pathlib import Path

from pydantic import MISSING, ValidationError

from frigate.api.defs.response.record_response import (
    RecordingCoverageResponse,
    RecordingCoverageTimelinesResponse,
)
from frigate.models import Recordings
from frigate.test.http_api.base_http_test import AuthTestClient, BaseTestHttp

GOLDEN_COVERAGE = (
    Path(__file__).resolve().parents[3]
    / "fork/android/app/src/test/resources/contract/coverage.json"
)


class TestRecordingCoverageResponseModel(BaseTestHttp):
    def setUp(self):
        super().setUp([Recordings])
        self.app = super().create_app()

    def tearDown(self):
        self.app.dependency_overrides.clear()
        super().tearDown()

    def _insert_recording(
        self,
        rec_id: str,
        start_time: float,
        end_time: float,
        stream_type: str = "main",
        *,
        video_codec: str | None = "h264",
        audio_codec: str | None = "aac",
        audio_rate: int | None = 16000,
        has_audio: bool | None = True,
        segment_size: float = 1.5,
    ) -> None:
        Recordings.create(
            id=rec_id,
            camera="front_door",
            path=f"/media/frigate/recordings/{rec_id}.mp4",
            start_time=start_time,
            end_time=end_time,
            duration=end_time - start_time,
            motion=0,
            objects=0,
            dBFS=0,
            segment_size=segment_size,
            stream_type=stream_type,
            video_codec=video_codec,
            audio_codec=audio_codec,
            audio_rate=audio_rate,
            has_audio=has_audio,
        )

    def test_coverage_replies_validate_with_and_without_timelines(self):
        self._insert_recording("main_1", 1000, 1010, "main")
        self._insert_recording(
            "sub_1",
            1005,
            1020,
            "sub",
            video_codec="h264",
            audio_codec=None,
            audio_rate=None,
            has_audio=None,
            segment_size=0,
        )

        with AuthTestClient(self.app) as client:
            without = client.get(
                "/front_door/recordings/coverage",
                params={"after": 1000, "before": 1020},
            )
            with_timelines = client.get(
                "/front_door/recordings/coverage",
                params={"after": 1000, "before": 1020, "timelines": "true"},
            )
            empty = client.get(
                "/front_door/recordings/coverage",
                params={"after": 2000, "before": 2010},
            )

        self.assertEqual(without.status_code, 200)
        without_body = without.json()
        self.assertNotIn("timelines", without_body)
        parsed_without = RecordingCoverageResponse.model_validate(without_body)
        self.assertIs(parsed_without.timelines, MISSING)
        self.assertTrue(parsed_without.codecs_compatible)
        self.assertEqual(len(parsed_without.spans), 3)
        self.assertEqual(set(parsed_without.streams), {"main", "sub"})
        self.assertIsNotNone(parsed_without.streams["main"].bitrate)
        self.assertIsNone(parsed_without.streams["sub"].bitrate)

        self.assertEqual(with_timelines.status_code, 200)
        with_body = with_timelines.json()
        self.assertIn("timelines", with_body)
        parsed_with = RecordingCoverageResponse.model_validate(with_body)
        self.assertIsInstance(parsed_with.timelines, RecordingCoverageTimelinesResponse)
        assert isinstance(parsed_with.timelines, RecordingCoverageTimelinesResponse)
        self.assertEqual(len(parsed_with.timelines.main), 1)
        self.assertEqual(len(parsed_with.timelines.sub), 1)
        self.assertEqual(len(parsed_with.timelines.auto), 2)

        self.assertEqual(empty.status_code, 200)
        parsed_empty = RecordingCoverageResponse.model_validate(empty.json())
        self.assertEqual(parsed_empty.spans, [])
        self.assertEqual(parsed_empty.streams, {})
        self.assertIs(parsed_empty.timelines, MISSING)

    def test_golden_coverage_fixture_validates(self):
        payload = json.loads(GOLDEN_COVERAGE.read_text())
        parsed = RecordingCoverageResponse.model_validate(payload)
        self.assertIsInstance(parsed.timelines, RecordingCoverageTimelinesResponse)
        self.assertGreater(len(parsed.spans), 0)

    def test_model_rejects_null_timelines_and_unknown_keys(self):
        base = json.loads(GOLDEN_COVERAGE.read_text())

        with self.subTest("null timelines"):
            payload = deepcopy(base)
            payload["timelines"] = None
            with self.assertRaises(ValidationError):
                RecordingCoverageResponse.model_validate(payload)

        with self.subTest("extra top-level key"):
            payload = deepcopy(base)
            payload["unexpected"] = True
            with self.assertRaises(ValidationError):
                RecordingCoverageResponse.model_validate(payload)

        with self.subTest("extra span key"):
            payload = deepcopy(base)
            payload["spans"][0]["unexpected"] = 1
            with self.assertRaises(ValidationError):
                RecordingCoverageResponse.model_validate(payload)

        with self.subTest("extra stream summary key"):
            payload = deepcopy(base)
            payload["streams"]["main"]["unexpected"] = "x"
            with self.assertRaises(ValidationError):
                RecordingCoverageResponse.model_validate(payload)

        with self.subTest("extra timelines variant key"):
            payload = deepcopy(base)
            payload["timelines"]["extra_variant"] = []
            with self.assertRaises(ValidationError):
                RecordingCoverageResponse.model_validate(payload)

        with self.subTest("extra timeline span key"):
            payload = deepcopy(base)
            payload["timelines"]["auto"][0]["unexpected"] = 0
            with self.assertRaises(ValidationError):
                RecordingCoverageResponse.model_validate(payload)

    def test_openapi_schema_marks_timelines_optional_not_nullable(self):
        schemas = self.app.openapi()["components"]["schemas"]
        coverage = schemas["RecordingCoverageResponse"]
        self.assertNotIn("timelines", coverage["required"])
        self.assertEqual(
            coverage["properties"]["timelines"],
            {"$ref": "#/components/schemas/RecordingCoverageTimelinesResponse"},
        )
        for name in (
            "RecordingCoverageResponse",
            "RecordingCoverageSpanResponse",
            "StreamMediaSummaryResponse",
            "RecordingCoverageTimelinesResponse",
            "PlaybackTimelineSpanResponse",
        ):
            with self.subTest(schema=name):
                self.assertIs(schemas[name]["additionalProperties"], False)
