"""Test the Android catalog reporter without a network or SDK."""

import io
import tomllib
import unittest
from contextlib import redirect_stderr, redirect_stdout
from unittest.mock import mock_open, patch
from urllib.error import HTTPError, URLError

import android_outdated as outdated


class TestMavenVersions(unittest.TestCase):
    def test_stable_pin_filters_preview_builds(self):
        versions = [
            "1.9",
            "1.10.0",
            "1.11-alpha01",
            "1.11-Beta2",
            "1.11.0-rc1",
            "2.0-dev",
            "2.0-M1",
        ]
        self.assertEqual(outdated.newest(versions, "1.9"), ("1.10.0", "update"))

    def test_preview_numbers_and_final_release_order(self):
        versions = ["2.0-alpha.9", "2.0-alpha.10", "2.0-alpha.2"]
        self.assertEqual(
            outdated.newest(versions, "2.0-alpha.6"), ("2.0-alpha.10", "update")
        )
        self.assertEqual(
            outdated.newest([*versions, "2.0-rc1", "2.0.0"], "2.0-beta1"),
            ("2.0.0", "update"),
        )

    def test_equivalent_dates_and_unpublished_pins(self):
        self.assertEqual(
            outdated.newest(["2026.09.00"], "2026.9"), ("2026.09.00", "current")
        )
        self.assertEqual(
            outdated.newest(["1.9", "1.11-beta1"], "1.10"), ("1.9", "pin ahead")
        )
        with self.assertRaisesRegex(ValueError, "no eligible"):
            outdated.newest(["2.0-dev"], "1.0")
        with self.assertRaisesRegex(ValueError, "unsupported pinned"):
            outdated.newest(["1.0"], "latest")

    def test_guava_flavor_suffixes_compare_only_same_flavor(self):
        versions = [
            "23.0",
            "33.7.2-android",
            "33.7.2-jre",
            "33.8.0-rc1-android",
            "33.8.0-android",
            "33.9.0-jre",
        ]
        self.assertEqual(
            outdated.newest(versions, "33.7.2-android"),
            ("33.8.0-android", "update"),
        )
        self.assertEqual(
            outdated.newest(versions, "33.7.2-jre"),
            ("33.9.0-jre", "update"),
        )
        self.assertEqual(
            outdated.newest(versions, "33.8.0-rc1-android"),
            ("33.8.0-android", "update"),
        )
        # Unflavored pins ignore flavored publications.
        self.assertEqual(
            outdated.newest(versions, "23.0"),
            ("23.0", "current"),
        )
        # Stable flavored pin skips flavored prereleases.
        self.assertEqual(
            outdated.newest(["33.7.2-android", "33.8.0-rc1-android"], "33.7.2-android"),
            ("33.7.2-android", "current"),
        )

    def test_settings_constraints_and_flavored_catalog_pins(self):
        catalog = tomllib.loads("""
            [versions]
            ktlint = "1.8.0"
            [libraries]
            guava-android = { module = "com.google.guava:guava", version = "33.7.2-android" }
            guava-jre = { module = "com.google.guava:guava", version = "33.7.2-jre" }
            [plugins]
        """)
        settings_text = """
            dependencyResolutionManagement {
                components.withModule("com.pinterest.ktlint:ktlint-cli") {
                    allVariants {
                        withDependencyConstraints {
                            add("ch.qos.logback:logback-classic:1.5.34")
                        }
                    }
                }
            }
        """
        entries = list(outdated.pins(catalog, settings_text))
        aliases = {alias: (module, pin) for alias, module, pin in entries}
        self.assertEqual(
            aliases["guava-android"], ("com.google.guava:guava", "33.7.2-android")
        )
        self.assertEqual(aliases["guava-jre"], ("com.google.guava:guava", "33.7.2-jre"))
        self.assertEqual(
            aliases["settings logback-classic"],
            ("ch.qos.logback:logback-classic", "1.5.34"),
        )
        for alias, module, pin in entries:
            with self.subTest(alias=alias, module=module, pin=pin):
                self.assertIsNotNone(outdated.version_key(pin))

    def test_main_caches_publications_across_flavors_of_same_module(self):
        entries = [
            ("guava-android", "com.google.guava:guava", "33.7.2-android"),
            ("guava-jre", "com.google.guava:guava", "33.7.2-jre"),
        ]
        output = io.StringIO()
        with (
            patch("pathlib.Path.open", mock_open(read_data=b"")),
            patch.object(outdated, "pins", return_value=entries),
            patch.object(
                outdated,
                "publications",
                return_value={"33.7.2-android", "33.7.2-jre"},
            ) as fetch,
            redirect_stdout(output),
            redirect_stderr(io.StringIO()),
        ):
            self.assertEqual(outdated.main(), 0)
        self.assertEqual(fetch.call_count, 1)
        self.assertIn("0 updates, 2 current, 0 ahead, 0 unknown", output.getvalue())

    def test_catalog_coordinates(self):
        catalog = tomllib.loads("""
            [versions]
            agp = "9.5.0"
            ktlint = "1.8.0"
            [libraries]
            compose-bom = { module = "androidx.compose:compose-bom", version = "2026.09.00" }
            compose-ui = { group = "androidx.compose.ui", name = "ui" }
            [plugins]
            android-application = { id = "com.android.application", version.ref = "agp" }
        """)
        entries = list(outdated.pins(catalog))
        coords = {alias: coord for alias, coord, _ in entries}
        self.assertEqual(coords["ktlint"], "com.pinterest.ktlint:ktlint-cli")
        self.assertEqual(
            coords["plugin android-application"],
            "com.android.application:com.android.application.gradle.plugin",
        )
        self.assertIn("compose-bom", coords)
        self.assertNotIn("compose-ui", coords)

    def test_read_versions_and_maven_failures(self):
        def metadata(version):
            return io.BytesIO(
                f"<metadata><versioning><versions><version>{version}</version></versions></versioning></metadata>".encode()
            )

        missing = HTTPError("test", 404, "not found", {}, None)
        for responses, expected in [
            ([missing, metadata("1.1")], {"1.1"}),
            ([metadata("1.0"), metadata("2.0")], {"1.0", "2.0"}),
        ]:
            with patch.object(outdated, "urlopen", side_effect=responses) as fetch:
                self.assertEqual(outdated.publications("com.example:app"), expected)
            self.assertEqual(fetch.call_count, 2)
            self.assertIn(
                "/com/example/app/maven-metadata.xml", fetch.call_args.args[0]
            )
        with (
            patch.object(
                outdated,
                "urlopen",
                side_effect=HTTPError("test", 503, "unavailable", {}, None),
            ),
            self.assertRaises(HTTPError),
        ):
            outdated.publications("com.example:app")

    def test_report_continues_after_unavailable_artifact(self):
        entries = [("a", "group:a", "1.0"), ("b", "group:b", "1.0")]
        output = io.StringIO()
        with (
            patch("pathlib.Path.open", mock_open(read_data=b"")),
            patch.object(outdated, "pins", return_value=entries),
            patch.object(
                outdated, "publications", side_effect=[URLError("offline"), {"1.1"}]
            ),
            redirect_stdout(output),
            redirect_stderr(io.StringIO()),
        ):
            self.assertEqual(outdated.main(), 2)
        self.assertIn("1 updates, 0 current, 0 ahead, 1 unknown", output.getvalue())
