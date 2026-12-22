"""Tests for opt-in serialized Ollama descriptions."""

import io
import threading
import unittest
from unittest.mock import patch

from PIL import Image

from frigate.fork.serial_vision import DescriptionQueue, contact_sheet


def frame(color: str) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (320, 180), color).save(buf, "JPEG")
    return buf.getvalue()


class TestContactSheet(unittest.TestCase):
    def test_frame_order_and_captions(self):
        prompt, frames, captions = contact_sheet(
            "test", [frame("red"), frame("blue")], ["first", "last"]
        )
        self.assertIsNone(captions)
        self.assertIn("Frame 1: first\nFrame 2: last", prompt)
        self.assertEqual(len(frames), 1)
        with Image.open(io.BytesIO(frames[0])) as sheet:
            self.assertEqual(sheet.size, (896, 896))
            self.assertGreater(sheet.getpixel((224, 448))[0], 240)
            self.assertGreater(sheet.getpixel((672, 448))[2], 240)

    def test_single_and_text_unchanged(self):
        for images in ([], [b"data"]):
            self.assertEqual(contact_sheet("x", images, None), ("x", images, None))


class TestQueue(unittest.TestCase):
    def test_reviews_pass_queued_objects_and_slots_released_after_failure(self):
        queue = DescriptionQueue(limit=2)
        observed = []

        def work(review):
            with queue.slot(review) as ok:
                observed.append((review, ok))

        with self.assertRaises(ValueError):
            with queue.slot(False) as ok:
                self.assertTrue(ok)
                threads = []
                for i in range(2):
                    t = threading.Thread(target=work, args=(bool(i),))
                    threads.append(t)
                    with queue._condition:
                        t.start()
                        self.assertTrue(
                            queue._condition.wait_for(
                                lambda: len(queue._pending) == i + 1, timeout=2
                            )
                        )
                    with queue.slot(False) as admitted:
                        self.assertFalse(admitted)
                raise ValueError
        for t in threads:
            t.join(2)
        self.assertEqual(observed, [(True, True), (False, True)])

    def test_queued_byte_budget_and_release(self):
        queue = DescriptionQueue(max_bytes=10)
        results = []

        def work():
            with queue.slot(False, 9) as acquired:
                results.append(acquired)

        with queue.slot(False, 11) as acquired:
            self.assertTrue(acquired)
            thread = threading.Thread(target=work)
            with queue._condition:
                thread.start()
                self.assertTrue(
                    queue._condition.wait_for(lambda: queue._pending_bytes == 9, 2)
                )
            with self.assertLogs("frigate.fork.serial_vision", "WARNING") as logs:
                with queue.slot(True, 2) as admitted:
                    self.assertFalse(admitted)
            self.assertIn("budget exhausted", logs.output[0])
            self.assertEqual(queue._pending_bytes, 9)
        thread.join(2)
        self.assertEqual(results, [True])
        self.assertEqual(queue._pending_bytes, 0)

    def test_burst_keeps_review_priority_until_object_ages(self):
        queue = DescriptionQueue()
        first, review = object(), object()
        queue._pending = [(False, 0, first), (True, 30, review)]
        self.assertIs(queue._next(479), review)
        self.assertIs(queue._next(480), first)

    def test_expiration_removes_ticket_and_aging_protects_objects(self):
        queue = DescriptionQueue(wait=0.01)
        with queue.slot(False):
            with queue.slot(True, 9) as ok:
                self.assertFalse(ok)
        self.assertFalse(queue._pending)
        self.assertEqual(queue._pending_bytes, 0)
        ticket = object()
        queue._pending = [(False, 0, ticket), (True, 0.005, object())]
        self.assertIs(queue._next(0.006), ticket)


class TestOllamaMode(unittest.TestCase):
    def test_text_summary_does_not_wait_for_the_image_queue(self):
        from frigate.config import GenAIConfig
        from frigate.genai.plugins import ollama

        with (
            patch.object(ollama, "ENABLE_FILE") as flag,
            patch.object(ollama, "ApiClient") as new,
            patch.object(ollama, "generation_request"),
            patch.object(ollama, "record_generation_metrics"),
        ):
            flag.is_file.return_value = True
            new.return_value.show.return_value = {"capabilities": ["vision"]}
            new.return_value.chat.return_value = {"message": {"content": "summary"}}
            client = ollama.OllamaClient(
                GenAIConfig(provider="ollama", model="offline")
            )
            with (
                client._serial.slot(review=True) as acquired,
                patch.object(
                    client._serial, "slot", side_effect=AssertionError("queued")
                ),
            ):
                self.assertTrue(acquired)
                self.assertEqual(
                    client.generate_review_summary(1, 2, [], None, False), "summary"
                )
            new.return_value.chat.assert_called_once()

    def test_live_client_composes_frames_and_releases_after_bad_image(self):
        from frigate.config import GenAIConfig
        from frigate.genai.plugins import ollama

        config = GenAIConfig(provider="ollama", model="offline")
        with (
            patch.object(ollama, "ENABLE_FILE") as flag,
            patch.object(ollama, "ApiClient") as new,
            patch.object(ollama, "generation_request"),
            patch.object(ollama, "record_generation_metrics"),
        ):
            flag.is_file.return_value = True
            server = new.return_value
            server.show.return_value = {"capabilities": ["vision"]}
            server.chat.return_value = {"message": {"content": "ok"}}
            client = ollama.OllamaClient(config)
            self.assertEqual(new.call_args.kwargs["timeout"], 240)
            self.assertEqual(client.estimate_image_tokens(300, 200), 1024)
            self.assertIsNone(client._send("p", [b"invalid", b"other"]))
            server.chat.assert_not_called()
            self.assertEqual(
                client._send(
                    "p", [frame("red"), frame("blue")], {"type": "json_schema"}
                ),
                "ok",
            )
            self.assertEqual(
                len(server.chat.call_args.kwargs["messages"][0]["images"]), 1
            )
            flag.is_file.return_value = False
            client = ollama.OllamaClient(config)
            self.assertEqual(new.call_args.kwargs["timeout"], 120)
            self.assertEqual(client._send("p", [frame("red"), frame("blue")]), "ok")
            self.assertEqual(
                len(server.chat.call_args.kwargs["messages"][0]["images"]), 2
            )
