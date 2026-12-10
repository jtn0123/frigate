"""Every fork API router and fork config module stays opted into mypy (I3)."""

import configparser
import fnmatch
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MYPY_INI = ROOT / "frigate" / "mypy.ini"
FORK_API_DIR = ROOT / "frigate" / "api"
FORK_CONFIG_DIR = ROOT / "frigate" / "config" / "fork"


def parse_optin_patterns(config_text: str) -> list[str]:
    """Return module patterns in mypy.ini that explicitly set ignore_errors = false."""
    parser = configparser.ConfigParser()
    parser.read_string(config_text)
    patterns: list[str] = []
    for section in parser.sections():
        if not section.startswith("mypy-"):
            continue
        if parser.get(section, "ignore_errors", fallback="").strip().lower() == "false":
            patterns.append(section.removeprefix("mypy-"))
    return patterns


def missing_optins(config_text: str, modules: list[str]) -> list[str]:
    """Return modules not explicitly opted into mypy (excluding the root wildcard).

    Args:
        config_text: Contents of frigate/mypy.ini.
        modules: Fully qualified module names inside ignored packages.

    Returns:
        Sorted list of module names lacking an ignore_errors = false opt-in.
    """
    # frigate.* is overridden by [mypy-frigate.api.*] and [mypy-frigate.config.*],
    # so a module inside those packages needs a more specific opt-in.
    patterns = [p for p in parse_optin_patterns(config_text) if p != "frigate.*"]
    missing = [
        module
        for module in modules
        if not any(fnmatch.fnmatchcase(module, pattern) for pattern in patterns)
    ]
    return sorted(missing)


def fork_router_modules(api_dir: Path = FORK_API_DIR) -> list[str]:
    """Return dotted module names for every frigate/api/fork_*.py file."""
    return sorted(
        f"frigate.api.{path.stem}"
        for path in api_dir.glob("fork_*.py")
        if path.is_file()
    )


def fork_config_modules(config_dir: Path = FORK_CONFIG_DIR) -> list[str]:
    """Return dotted module names for every non-init frigate/config/fork/*.py file."""
    return sorted(
        f"frigate.config.fork.{path.stem}"
        for path in config_dir.glob("*.py")
        if path.is_file() and path.name != "__init__.py"
    )


class TestMypyOptinsUnit(unittest.TestCase):
    def test_accepts_exact_and_wildcard_optins(self):
        ini = (
            "[mypy-frigate.*]\nignore_errors = false\n"
            "[mypy-frigate.api.*]\nignore_errors = true\n"
            "[mypy-frigate.api.fork_sessions]\nignore_errors = false\n"
            "[mypy-frigate.config.fork.*]\nignore_errors = false\n"
        )
        self.assertEqual(
            missing_optins(
                ini,
                [
                    "frigate.api.fork_sessions",
                    "frigate.config.fork.zone_shape",
                ],
            ),
            [],
        )

    def test_rejects_missing_or_ignored_modules(self):
        ini = (
            "[mypy-frigate.*]\nignore_errors = false\n"
            "[mypy-frigate.api.*]\nignore_errors = true\n"
            "[mypy-frigate.api.fork_sessions]\nignore_errors = true\n"
        )
        self.assertEqual(
            missing_optins(
                ini,
                [
                    "frigate.api.fork_app_config",
                    "frigate.api.fork_sessions",
                ],
            ),
            ["frigate.api.fork_app_config", "frigate.api.fork_sessions"],
        )


class TestRepositoryMypyOptins(unittest.TestCase):
    def test_every_fork_router_is_opted_into_mypy(self):
        routers = fork_router_modules()
        self.assertTrue(routers)
        self.assertEqual(
            missing_optins(MYPY_INI.read_text(encoding="utf-8"), routers),
            [],
        )

    def test_every_fork_config_module_is_opted_into_mypy(self):
        configs = fork_config_modules()
        self.assertTrue(configs)
        self.assertEqual(
            missing_optins(MYPY_INI.read_text(encoding="utf-8"), configs),
            [],
        )


if __name__ == "__main__":
    unittest.main()
