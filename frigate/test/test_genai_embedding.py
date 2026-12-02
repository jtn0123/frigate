"""Verify empty responses are reported before embedding callers index them."""

import unittest
from unittest.mock import Mock

from frigate.embeddings.genai_embedding import GenAIEmbedding


class TestGenAIEmbedding(unittest.TestCase):
    def test_empty_response_from_provider_raises_for_each_input_type(self):
        for kind, argument, inputs in (
            ("text", "texts", ["cat"]),
            ("vision", "images", [b"image"]),
        ):
            with self.subTest(kind=kind):
                client = Mock()
                client.embed.return_value = []
                with self.assertRaisesRegex(
                    ValueError, f"Empty {kind} embedding response"
                ):
                    GenAIEmbedding(client)(inputs, kind)
                client.embed.assert_called_once_with(**{argument: inputs})

    def test_empty_input_skips_provider(self):
        client = Mock()
        self.assertEqual(GenAIEmbedding(client)([]), [])
        client.embed.assert_not_called()
