import os
import sys
import tempfile
import unittest

import cv2
import numpy as np

from frigate.util.image import read_image, write_image


class TestImageFiles(unittest.TestCase):
    def setUp(self) -> None:
        self.dir = tempfile.TemporaryDirectory()
        self.image = np.full((20, 30, 3), 128, np.uint8)

    def tearDown(self) -> None:
        self.dir.cleanup()

    def test_round_trip(self):
        path = os.path.join(self.dir.name, "frame.png")

        self.assertTrue(write_image(path, self.image))
        np.testing.assert_array_equal(read_image(path), self.image)

    def test_encodes_by_extension_with_params(self):
        path = os.path.join(self.dir.name, "frame.webp")

        self.assertTrue(write_image(path, self.image, [cv2.IMWRITE_WEBP_QUALITY, 60]))
        with open(path, "rb") as f:
            self.assertEqual(f.read(12)[8:], b"WEBP")

    def test_failures_return_falsy(self):
        missing_dir = os.path.join(self.dir.name, "missing", "frame.png")
        empty = os.path.join(self.dir.name, "empty.png")
        open(empty, "wb").close()

        self.assertFalse(write_image(missing_dir, self.image))
        self.assertIsNone(read_image(missing_dir))
        self.assertIsNone(read_image(empty))

    def test_path_is_not_retained(self):
        path = os.path.join(self.dir.name, "frame.webp")
        before = sys.getrefcount(path)

        for _ in range(3):
            write_image(path, self.image)
            read_image(path)

        self.assertEqual(sys.getrefcount(path), before)
