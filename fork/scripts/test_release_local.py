"""The local release builds, tags and publishes what the workflow would (I164)."""

import io
import json
import os
import subprocess
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import MagicMock, patch

import release_local
from local_ci import Refused
from release_local import Plan, ReleaseError

SHA = "0c76d56b3d3371374b9932450f7ed9f0e878d964"
IMAGE = "ghcr.io/jtn0123/frigate"


PIN = IMAGE + "@sha256:" + "a" * 64
QEMU = release_local.EMULATORS["qemu"]
ROSETTA = release_local.EMULATORS["rosetta"]
VM = ["docker", "--context", "lima-frigate-release"]
COLIMA = ["docker", "--context", "colima"]
# What glibc's loader prints under QEMU 10.2.3 or Rosetta.
CURRENT = "  x86-64-v3 (supported, searched)\n  x86-64-v2 (supported, searched)"


def a_plan(released: bool = False, previous: str | None = "fork/0.18.2-1.57") -> Plan:
    version = "0.18.2-20261113.local1"
    return Plan(
        SHA,
        version,
        released,
        IMAGE,
        release_local.image_tags(IMAGE, SHA, version),
        previous,
    )


class TestVersions(unittest.TestCase):
    def test_the_first_local_release_of_a_day_is_local1(self):
        tags = ["fork/0.18.2-20261104.57", "android-v0.2.3"]
        self.assertEqual(
            release_local.next_version("0.18.2", "20261113", tags),
            "0.18.2-20261113.local1",
        )

    def test_a_later_release_that_day_counts_on_from_the_highest(self):
        tags = [
            "fork/0.18.2-20261113.local1",
            "fork/0.18.2-20261113.local3",
            "fork/0.18.2-20261112.local9",
            "fork/0.18.2-20261113.58",
            "fork/0.18.1-20261113.local7",
        ]
        self.assertEqual(
            release_local.next_version("0.18.2", "20261113", tags),
            "0.18.2-20261113.local4",
        )

    def test_a_commit_with_a_release_keeps_its_version(self):
        releases = [
            {
                "tag_name": "android-v0.2.3",
                "draft": False,
                "body": f"fork-build: {SHA} -->",
            },
            {
                "tag_name": "fork/0.18.2-x.1",
                "draft": True,
                "body": f"fork-build: {SHA} -->",
            },
            {
                "tag_name": "fork/0.18.2-x.2",
                "draft": False,
                "body": f"<!-- fork-build: {SHA} -->",
            },
        ]
        self.assertEqual(release_local.released_version(releases, SHA), "0.18.2-x.2")
        self.assertIsNone(release_local.released_version(releases, "f" * 40))

    def test_tags_are_the_workflows_for_main_without_rocm(self):
        self.assertEqual(
            release_local.image_tags(IMAGE, SHA, "v1"),
            [f"{IMAGE}:0c76d56-amd64", f"{IMAGE}:v1", f"{IMAGE}:main"],
        )


class TestPlan(unittest.TestCase):
    def test_a_new_release_takes_the_upstream_base_and_todays_date(self):
        releases = [
            {"tag_name": "fork/0.18.2-20261113.local1", "draft": False, "body": ""}
        ]
        with (
            patch.object(release_local, "fetch_releases", return_value=releases),
            patch.object(release_local, "run", return_value="v0.18.2") as run,
            patch.object(release_local.time, "strftime", return_value="20261113"),
            patch.object(release_local, "list_releases", return_value=[]),
            patch.object(
                release_local, "newest_server_release", return_value="fork/prev"
            ),
        ):
            plan = release_local.plan("jtn0123/Frigate", Path("/repo"), SHA)
        self.assertEqual(plan.version, "0.18.2-20261113.local2")
        self.assertFalse(plan.released)
        self.assertEqual(plan.image, "ghcr.io/jtn0123/frigate")
        self.assertEqual(plan.previous, "fork/prev")
        command = run.call_args.args[0]
        self.assertTrue(command[1].endswith("upstream_base.py"))
        self.assertEqual(command[2:4], ["--ref", SHA])

    def test_a_released_commit_reuses_its_version(self):
        releases = [
            {
                "tag_name": "fork/0.18.2-x.5",
                "draft": False,
                "body": f"fork-build: {SHA} -->",
            }
        ]
        with (
            patch.object(release_local, "fetch_releases", return_value=releases),
            patch.object(release_local, "run") as run,
            patch.object(release_local, "list_releases", return_value=[]),
            patch.object(release_local, "newest_server_release", return_value=None),
        ):
            plan = release_local.plan("jtn0123/frigate", Path("/repo"), SHA)
        run.assert_not_called()
        self.assertTrue(plan.released)
        self.assertEqual(plan.version, "0.18.2-x.5")
        self.assertIn(f"{IMAGE}:0.18.2-x.5", plan.tags)

    def test_releases_are_read_one_json_object_per_line(self):
        lines = '{"tag_name": "a"}\n\n{"tag_name": "b"}\n'
        with patch.object(release_local, "run", return_value=lines) as run:
            releases = release_local.fetch_releases("jtn0123/frigate")
        self.assertEqual([r["tag_name"] for r in releases], ["a", "b"])
        self.assertIn("--paginate", run.call_args.args[0])


class TestRegistryLogin(unittest.TestCase):
    def check(self, content: str | None) -> bool:
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "config.json"
            if content is not None:
                config.write_text(content)
            return release_local.has_registry_login(config)

    def test_a_ghcr_entry_counts_however_it_is_written(self):
        for data in (
            {"auths": {"ghcr.io": {}}},
            {"auths": {"https://ghcr.io/": {}}},
            {"credHelpers": {"ghcr.io": "desktop"}},
        ):
            self.assertTrue(self.check(json.dumps(data)), data)

    def test_no_ghcr_entry_or_no_readable_config_is_no_login(self):
        self.assertFalse(self.check(json.dumps({"auths": {"docker.io": {}}})))
        self.assertFalse(self.check("{not json"))
        self.assertFalse(self.check(None))


class TestCheckedMain(unittest.TestCase):
    def test_an_actions_check_run_needs_no_local_record(self):
        with (
            patch.object(release_local, "run", return_value="true") as run,
            patch.object(release_local, "verify") as verify,
        ):
            self.assertTrue(release_local.checks_passed("owner/repo", SHA))
        command = run.call_args.args[0]
        self.assertIn("check-runs?check_name=Checks+passed", command[2])
        self.assertIn('.app.slug == "github-actions"', command[-1])
        verify.assert_not_called()

    def test_a_status_counts_only_when_a_full_local_run_backs_it(self):
        for problem in (None, Refused("no run record"), OSError("unreadable")):
            with (
                patch.object(release_local, "run", return_value="false"),
                patch.object(release_local, "verify", side_effect=problem) as verify,
                patch.object(release_local, "ci_home", return_value=Path("/ci")),
                redirect_stderr(io.StringIO()) as err,
            ):
                self.assertIs(
                    release_local.checks_passed("owner/repo", SHA), problem is None
                )
            verify.assert_called_once_with("owner/repo", SHA, True, Path("/ci/logs"))
            if problem is not None:
                self.assertIn(f"{SHA[:9]} not verified: {problem}", err.getvalue())

    def test_direct_success_needs_no_tree_search(self):
        with (
            patch.object(release_local, "checks_passed", return_value=True),
            patch.object(release_local, "run") as git,
        ):
            release_local.require_checked_main("repo", Path("."), SHA)
            git.assert_not_called()

    def test_only_identical_checked_tree_qualifies(self):
        for green in (True, False):
            with (
                patch.object(
                    release_local, "checks_passed", side_effect=[False, green]
                ) as status,
                patch.object(
                    release_local,
                    "run",
                    side_effect=["tree", f"{SHA} tree\na other\nb tree"],
                ) as git,
            ):
                if green:
                    release_local.require_checked_main("repo", Path("."), SHA)
                else:
                    with self.assertRaisesRegex(ReleaseError, "no verified"):
                        release_local.require_checked_main("repo", Path("."), SHA)
                self.assertEqual(status.call_args.args, ("repo", "b"))
                self.assertIn("origin/next", git.call_args.args[0])


class TestCurrentScripts(unittest.TestCase):
    """The checkout's fork/scripts must be the published commit's (I176)."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        env = patch.dict(
            os.environ,
            {
                "GIT_AUTHOR_NAME": "Test",
                "GIT_AUTHOR_EMAIL": "test@example.com",
                "GIT_COMMITTER_NAME": "Test",
                "GIT_COMMITTER_EMAIL": "test@example.com",
                "GIT_CONFIG_GLOBAL": os.devnull,
                "GIT_CONFIG_NOSYSTEM": "1",
            },
        )
        env.start()
        self.addCleanup(env.stop)
        self.git("init", "-q")
        self.main = self.commit("fork/scripts/notes.py", "notes\n")

    def git(self, *args: str) -> str:
        return subprocess.run(
            ["git", *args], cwd=self.root, check=True, capture_output=True, text=True
        ).stdout.strip()

    def commit(self, name: str, content: str) -> str:
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
        self.git("add", name)
        self.git("commit", "-q", "-m", f"add {name}")
        return self.git("rev-parse", "HEAD")

    def test_a_checkout_at_main_may_publish(self):
        release_local.require_current_scripts(self.root, self.main)

    def test_other_files_may_differ(self):
        self.commit("frigate/app.py", "newer app\n")
        release_local.require_current_scripts(self.root, self.main)

    def test_a_checkout_whose_scripts_differ_from_main_is_refused(self):
        newer = self.commit("fork/scripts/notes.py", "newer notes\n")
        for sha in (self.main, newer):
            with self.subTest(main=sha):
                if sha == newer:
                    # The checkout is at main, with the script edited locally.
                    (self.root / "fork/scripts/notes.py").write_text("edited\n")
                with self.assertRaises(ReleaseError) as refused:
                    release_local.require_current_scripts(self.root, sha)
                message = str(refused.exception)
                self.assertIn(f"differs from main {sha[:9]}", message)
                self.assertIn("  fork/scripts/notes.py", message)
                self.assertIn("git switch --detach origin/main", message)


class TestPreflightAndBuilder(unittest.TestCase):
    def test_docker_must_be_running(self):
        with patch.object(
            release_local.subprocess, "run", return_value=MagicMock(returncode=1)
        ) as run:
            with self.assertRaisesRegex(ReleaseError, "colima start"):
                release_local.preflight(Path("/nonexistent/config.json"), QEMU)
        self.assertEqual(run.call_args.args[0], COLIMA + ["info"])

    def test_a_stopped_release_vm_says_how_to_start_it_or_use_qemu(self):
        with patch.object(
            release_local.subprocess, "run", return_value=MagicMock(returncode=1)
        ) as run:
            with self.assertRaises(ReleaseError) as raised:
                release_local.preflight(Path("/nonexistent/config.json"), ROSETTA)
        self.assertEqual(run.call_args.args[0], VM + ["info"])
        self.assertIn("limactl start frigate-release", str(raised.exception))
        self.assertIn("--emulator qemu", str(raised.exception))

    def test_a_missing_login_names_the_owners_steps(self):
        with (
            patch.object(
                release_local.subprocess, "run", return_value=MagicMock(returncode=0)
            ),
            patch.object(release_local, "has_registry_login", return_value=False),
        ):
            with self.assertRaisesRegex(ReleaseError, "docker login ghcr.io"):
                release_local.preflight(Path("/nonexistent/config.json"), ROSETTA)

    def docker(self, missing_builder=False, probe=CURRENT, probe_fails=False):
        """A fake subprocess.run for the builder check and the test build."""

        def answer(command, **kwargs):
            if "build" in command:
                self.assertEqual(kwargs["input"], release_local.EMULATOR_PROBE)
                return MagicMock(
                    returncode=int(probe_fails), stdout="", stderr=f"#5 {probe}"
                )
            return MagicMock(returncode=int(missing_builder))

        return patch.object(release_local.subprocess, "run", side_effect=answer)

    def test_a_missing_builder_is_created_with_the_workflows_parallelism(self):
        with (
            tempfile.TemporaryDirectory() as directory,
            self.docker(missing_builder=True),
            patch.object(
                release_local, "run", return_value="Platforms: linux/arm64, linux/amd64"
            ) as run,
        ):
            release_local.ensure_builder(Path(directory), QEMU)
            config = (Path(directory) / "buildkitd.toml").read_text()
        self.assertIn("max-parallelism = 2", config)
        create = run.call_args_list[0].args[0]
        self.assertEqual(create[:5], COLIMA + ["buildx", "create"])
        self.assertIn("docker-container", create)

    def test_a_builder_without_amd64_says_how_to_register_it(self):
        with (
            self.docker(),
            patch.object(release_local, "run", return_value="Platforms: linux/arm64"),
        ):
            with self.assertRaises(ReleaseError) as raised:
                release_local.ensure_builder(Path("/unused"), QEMU)
        message = str(raised.exception)
        self.assertIn("tonistiigi/binfmt", message)
        self.assertIn("docker --context colima run --privileged --rm", message)

    def test_a_builder_started_before_the_emulator_is_restarted_once(self):
        with (
            self.docker(),
            patch.object(
                release_local,
                "run",
                side_effect=[
                    "Platforms: linux/arm64",
                    "",
                    "Platforms: linux/arm64, linux/amd64",
                ],
            ) as run,
        ):
            release_local.ensure_builder(Path("/unused"), QEMU)
        commands = [call.args[0] for call in run.call_args_list]
        self.assertEqual(commands[1], COLIMA + ["buildx", "stop", "frigate-release"])
        self.assertEqual(commands[2][:5], COLIMA + ["buildx", "inspect"])

    def test_an_emulator_without_avx2_is_refused_before_the_long_build(self):
        # What glibc's loader prints under QEMU 7.0.0, which crashes gcc.
        old_qemu = "  x86-64-v4\n  x86-64-v3\n  x86-64-v2 (supported, searched)"
        with (
            self.docker(probe=old_qemu) as docker,
            patch.object(
                release_local, "run", return_value="Platforms: linux/arm64, linux/amd64"
            ),
        ):
            with self.assertRaises(ReleaseError) as raised:
                release_local.ensure_builder(Path("/unused"), QEMU)
        self.assertIn("qemu-v10.2.3@sha256:", str(raised.exception))
        self.assertIn("docker --context colima run", str(raised.exception))
        probe = docker.call_args.args[0]
        self.assertEqual(probe[:5], COLIMA + ["buildx", "build"])
        self.assertEqual(probe[probe.index("--builder") + 1], "frigate-release")
        self.assertEqual(probe[probe.index("--platform") + 1], "linux/amd64")
        self.assertIn("--no-cache", probe)

    def test_a_current_emulator_passes_the_probe(self):
        with (
            self.docker(),
            patch.object(
                release_local, "run", return_value="Platforms: linux/arm64, linux/amd64"
            ) as run,
        ):
            release_local.ensure_builder(Path("/unused"), QEMU)
        self.assertEqual(run.call_count, 1)

    def test_a_failed_test_build_shows_why(self):
        with (
            self.docker(probe="exec format error", probe_fails=True),
            patch.object(
                release_local, "run", return_value="Platforms: linux/arm64, linux/amd64"
            ),
        ):
            with self.assertRaisesRegex(ReleaseError, "(?s)failed.*exec format error"):
                release_local.ensure_builder(Path("/unused"), QEMU)

    def test_the_release_vm_needs_only_the_test_build(self):
        # Its builder never lists amd64 (BuildKit's own check rejects Rosetta),
        # so nothing is created, inspected or restarted there.
        with self.docker() as docker, patch.object(release_local, "run") as run:
            release_local.ensure_builder(Path("/unused"), ROSETTA)
        run.assert_not_called()
        probe = docker.call_args.args[0]
        self.assertEqual(probe[:5], VM + ["buildx", "build"])
        self.assertEqual(probe[probe.index("--builder") + 1], "lima-frigate-release")

    def test_a_release_vm_without_rosetta_is_refused(self):
        for probe, fails in (("exec format error", True), ("x86-64-v2", False)):
            with self.subTest(probe=probe), self.docker(probe=probe, probe_fails=fails):
                with self.assertRaisesRegex(ReleaseError, "--emulator qemu"):
                    release_local.ensure_builder(Path("/unused"), ROSETTA)


class TestSteps(unittest.TestCase):
    def test_checkout_adds_the_worktree_once_then_resets_it_to_the_commit(self):
        with tempfile.TemporaryDirectory() as directory:
            worktree = Path(directory) / "release"
            with patch.object(release_local, "run") as run:
                release_local.checkout(Path("/repo"), worktree, SHA)
        commands = [c.args[0] for c in run.call_args_list]
        self.assertEqual(commands[0][:4], ["git", "worktree", "add", "--detach"])
        self.assertEqual(
            commands[1:],
            [
                ["git", "checkout", "--detach", "--force", SHA],
                ["git", "clean", "-ffdxq"],
                ["make", "version"],
            ],
        )

    def test_build_pushes_amd64_only_and_propagates_errors(self):
        failure = subprocess.CalledProcessError(1, "bake")
        with patch.object(release_local.subprocess, "run", side_effect=failure) as run:
            with self.assertRaises(subprocess.CalledProcessError):
                release_local.build(a_plan(), Path("/src"), Path("/out"), False, QEMU)
        command = run.call_args.args[0]
        self.assertIn("--attest", command)
        self.assertNotIn("--rocm-tags", command)
        self.assertNotIn("--rebuild-dependencies", command)
        self.assertEqual(
            command[command.index("--amd64-tags") + 1], ",".join(a_plan().tags)
        )
        self.assertEqual(command[command.index("--builder") + 1], "frigate-release")

    def test_both_emulators_pin_their_docker_context_and_drop_docker_host(self):
        environment = {
            "DOCKER_HOST": "unix:///elsewhere",
            "DOCKER_CONTEXT": "other-context",
        }
        with (
            patch.dict(os.environ, environment),
            patch.object(release_local.subprocess, "run") as run,
        ):
            release_local.build(a_plan(), Path("/src"), Path("/out"), False, ROSETTA)
            qemu_env = QEMU.build_env()
        command = run.call_args.args[0]
        env = run.call_args.kwargs["env"]
        self.assertEqual(
            command[command.index("--builder") + 1], "lima-frigate-release"
        )
        # dependency_images.py takes the context from the environment, and
        # DOCKER_HOST would win over it.
        self.assertNotIn("--context", command)
        self.assertEqual(env["DOCKER_CONTEXT"], "lima-frigate-release")
        self.assertNotIn("DOCKER_HOST", env)
        self.assertEqual(qemu_env["DOCKER_CONTEXT"], "colima")
        self.assertNotIn("DOCKER_HOST", qemu_env)

    def test_publish_writes_the_notes_and_creates_the_latest_release(self):
        with (
            tempfile.TemporaryDirectory() as directory,
            patch.object(release_local, "run", return_value="notes") as run,
        ):
            release_local.publish(
                "jtn0123/frigate", a_plan(), Path("/repo"), Path(directory), PIN
            )
            notes = (Path(directory) / "notes.md").read_text()
        self.assertEqual(notes, f"Published image digest: `{PIN}`\n\nnotes\n")
        notes_command, create = (c.args[0] for c in run.call_args_list)
        self.assertEqual(
            notes_command[notes_command.index("--previous") + 1], "fork/0.18.2-1.57"
        )
        self.assertIn(f"{IMAGE}:0.18.2-20261113.local1", notes_command)
        self.assertEqual(
            create[:4], ["gh", "release", "create", "fork/0.18.2-20261113.local1"]
        )
        self.assertEqual(create[create.index("--target") + 1], SHA)
        self.assertIn("--latest", create)


class TestSupplyChain(unittest.TestCase):
    def test_digest_must_be_from_final_amd64_manifest_metadata(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "application-metadata.json"
            for data in [{}, {"amd64": {"containerimage.digest": "mutable"}}]:
                path.write_text(json.dumps(data))
                with self.assertRaises(ReleaseError):
                    release_local.pushed_image(a_plan(), path.parent)
            path.write_text(
                json.dumps({"amd64": {"containerimage.digest": PIN.split("@")[1]}})
            )
            self.assertEqual(release_local.pushed_image(a_plan(), path.parent), PIN)

    def test_signing_requires_both_settings_and_reports_failures(self):
        for key, executable in [("", "cosign"), ("ref", None), ("ref", "cosign")]:
            out = io.StringIO()
            with (
                patch.dict(os.environ, FORK_COSIGN_KEY=key),
                patch.object(release_local.shutil, "which", return_value=executable),
                patch.object(release_local.subprocess, "run") as run,
                redirect_stdout(out),
            ):
                run.return_value.returncode = 0
                release_local.sign(PIN)
                if key and executable:
                    self.assertEqual(
                        run.call_args.args[0],
                        ["cosign", "sign", "--yes", "--key", key, PIN],
                    )
                    run.return_value.returncode = 1
                    run.return_value.stderr = ""
                    with self.assertRaisesRegex(ReleaseError, "failed to sign"):
                        release_local.sign(PIN)
                else:
                    run.assert_not_called()
                    self.assertIn("unsigned", out.getvalue())

    def test_cosign_failure_surfaces_stderr_without_leaking_secrets(self):
        cases = (
            ("Error: unauthorized", "", "Error: unauthorized", None),
            ("Error: unauthorized", "a", "Error: unauthorized", "<redacted>"),
            (
                "Error: wrong password supersecret-pass",
                "supersecret-pass",
                "Error: wrong password <redacted>",
                "supersecret-pass",
            ),
            (
                "-----BEGIN ENCRYPTED COSIGN PRIVATE KEY-----\nsecret",
                "",
                "Cosign failed to sign the pushed image",
                "PRIVATE KEY",
            ),
        )
        for stderr, password, expected, forbidden in cases:
            with (
                self.subTest(stderr=stderr),
                patch.dict(
                    os.environ,
                    {
                        "FORK_COSIGN_KEY": "/keys/cosign.key",
                        "COSIGN_PASSWORD": password,
                    },
                ),
                patch.object(release_local.shutil, "which", return_value="cosign"),
                patch.object(
                    release_local.subprocess,
                    "run",
                    return_value=MagicMock(returncode=1, stderr=stderr),
                ),
            ):
                with self.assertRaises(ReleaseError) as raised:
                    release_local.sign(PIN)
                message = str(raised.exception)
                self.assertIn(expected, message)
                if forbidden:
                    self.assertNotIn(forbidden, message)

    def test_rebuild_refreshes_one_digest_and_preserves_existing_notes(self):
        with (
            tempfile.TemporaryDirectory() as directory,
            patch.object(
                release_local,
                "run",
                return_value="Published image digest: old\n\nowner notes\n<!-- fork-build: abc -->",
            ) as run,
        ):
            root = Path(directory)
            release_local.publish("repo", a_plan(True), root, root, PIN)
            notes = (root / "notes.md").read_text()
            self.assertEqual(notes.count("Published image digest:"), 1)
            self.assertIn(PIN, notes)
            self.assertTrue(notes.endswith("owner notes\n<!-- fork-build: abc -->\n"))
            self.assertEqual(run.call_args.args[0][:3], ["gh", "release", "edit"])


class TestMain(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        env = patch.dict(
            os.environ,
            {
                "FORK_RELEASE_HOME": directory.name,
                "FORK_RELEASE_WORKTREE": str(Path(directory.name) / "release"),
            },
        )
        env.start()
        self.addCleanup(env.stop)
        self.steps = MagicMock()
        self.steps.pushed_image.return_value = PIN
        for name in (
            "require_checked_main",
            "preflight",
            "checkout",
            "take",
            "ensure_builder",
            "build",
            "release_lock",
            "pushed_image",
            "sign",
            "publish",
        ):
            patcher = patch.object(release_local, name, getattr(self.steps, name))
            patcher.start()
            self.addCleanup(patcher.stop)
        self.stale_scripts = ""
        git = patch.object(release_local, "run", side_effect=self.git)
        git.start()
        self.addCleanup(git.stop)

    def git(self, command, cwd=None):
        if command[:2] == ["git", "rev-parse"]:
            return (
                "/repo/.git"
                if "--git-common-dir" in command
                else (SHA if command[-1] == "origin/main" else "/repo")
            )
        if command[:2] == ["git", "diff"]:
            return self.stale_scripts
        return ""

    def main(self, plan: Plan, *argv: str) -> int:
        self.output = io.StringIO()
        with (
            patch.object(release_local, "plan", return_value=plan),
            redirect_stdout(self.output),
            redirect_stderr(self.output),
        ):
            return release_local.main(list(argv))

    def called(self) -> list[str]:
        return [name for name, _args, _kwargs in self.steps.mock_calls]

    def test_a_dry_run_only_prints_the_plan(self):
        self.assertEqual(self.main(a_plan(), "--dry-run"), 0)
        self.assertEqual(self.called(), [])
        self.assertIn(f"{IMAGE}:main", self.output.getvalue())
        self.assertIn("builder lima-frigate-release (rosetta)", self.output.getvalue())

    def test_the_release_vm_is_the_default_and_qemu_is_a_choice(self):
        home = Path(os.environ["FORK_RELEASE_HOME"])
        choices = (("rosetta", [], ROSETTA), ("qemu", ["--emulator", "qemu"], QEMU))
        for name, argv, emulator in choices:
            # A home each: both runs start within the same second.
            with (
                self.subTest(name),
                patch.dict(os.environ, {"FORK_RELEASE_HOME": str(home / name)}),
            ):
                self.steps.reset_mock()
                self.assertEqual(self.main(a_plan(), *argv), 0)
                self.assertIs(self.steps.preflight.call_args.args[1], emulator)
                self.assertIs(self.steps.ensure_builder.call_args.args[1], emulator)
                self.assertIs(self.steps.build.call_args.args[4], emulator)

    def test_a_release_checks_first_then_builds_then_publishes(self):
        self.assertEqual(self.main(a_plan()), 0)
        self.assertEqual(
            self.called(),
            [
                "require_checked_main",
                "preflight",
                "checkout",
                "take",
                "ensure_builder",
                "build",
                "release_lock",
                "pushed_image",
                "sign",
                "publish",
            ],
        )
        self.assertEqual(self.steps.checkout.call_args.args[2], SHA)
        self.steps.take.assert_called_once_with(
            release_local.DOCKER_LOCK, "release build"
        )
        self.steps.release_lock.assert_called_once_with(release_local.DOCKER_LOCK)

    def test_docker_lock_is_released_when_ensure_builder_or_build_fails(self):
        for step, error in (
            ("ensure_builder", ReleaseError("bad emulator")),
            ("build", subprocess.CalledProcessError(1, "bake")),
        ):
            with self.subTest(step=step):
                self.steps.reset_mock()
                self.steps.ensure_builder.side_effect = None
                self.steps.build.side_effect = None
                getattr(self.steps, step).side_effect = error
                self.assertEqual(self.main(a_plan()), 1)
                self.steps.take.assert_called_once_with(
                    release_local.DOCKER_LOCK, "release build"
                )
                self.steps.release_lock.assert_called_once_with(
                    release_local.DOCKER_LOCK
                )
                self.assertNotIn("publish", self.called())

    def test_a_released_commit_is_rebuilt_but_not_released_again(self):
        self.assertEqual(self.main(a_plan(released=True)), 0)
        self.assertTrue(self.steps.publish.call_args.args[1].released)
        self.assertIn("build", self.called())
        self.assertIn("not publishing it again", self.output.getvalue())

    def test_out_of_date_scripts_stop_before_the_plan(self):
        self.stale_scripts = "fork/scripts/release_notes.py"
        for argv in ([], ["--dry-run"]):
            with self.subTest(argv=argv):
                self.assertEqual(self.main(a_plan(), *argv), 1)
                self.assertEqual(self.called(), [])
                output = self.output.getvalue()
                self.assertIn("  fork/scripts/release_notes.py", output)
                # No plan is printed from the old scripts either.
                self.assertNotIn(f"main {SHA[:9]} as", output)

    def test_unchecked_main_stops_before_docker(self):
        self.steps.require_checked_main.side_effect = ReleaseError("unchecked main")
        self.assertEqual(self.main(a_plan()), 1)
        self.assertEqual(self.called(), ["require_checked_main"])

    def test_a_failed_check_stops_before_the_build(self):
        self.steps.preflight.side_effect = ReleaseError("not signed in")
        self.assertEqual(self.main(a_plan()), 1)
        self.assertEqual(self.called(), ["require_checked_main", "preflight"])
        self.assertIn("release-local: not signed in", self.output.getvalue())

    def test_a_failed_build_publishes_nothing_and_names_its_run_directory(self):
        self.steps.build.side_effect = subprocess.CalledProcessError(
            1, ["dependency_images.py"], stderr="bake error on stage deps\n"
        )
        self.assertEqual(self.main(a_plan()), 1)
        self.assertNotIn("publish", self.called())
        run_dir = self.steps.build.call_args.args[2]
        output = self.output.getvalue()
        self.assertIn(f"; logs: {run_dir}", output)
        self.assertIn("bake error on stage deps", output)

    def test_non_build_failures_show_stderr_or_stdout_without_build_logs_path(self):
        cases = (
            (
                "publish",
                subprocess.CalledProcessError(
                    1,
                    ["gh", "release", "create"],
                    output="",
                    stderr="HTTP 422: tag exists\n",
                ),
                "HTTP 422: tag exists",
            ),
            (
                "checkout",
                subprocess.CalledProcessError(
                    2,
                    ["make", "version"],
                    output="make: No rule to make target\n",
                    stderr="",
                ),
                "make: No rule to make target",
            ),
        )
        for step, error, expected in cases:
            with self.subTest(step=step):
                self.steps.reset_mock()
                self.steps.publish.side_effect = None
                self.steps.checkout.side_effect = None
                getattr(self.steps, step).side_effect = error
                self.assertEqual(self.main(a_plan()), 1)
                output = self.output.getvalue()
                self.assertIn(expected, output)
                self.assertNotIn("logs:", output)

    def test_long_command_failure_output_is_capped_to_tail(self):
        prefix = "EARLY-MARKER-" + ("x" * (release_local.MAX_ERROR_OUTPUT + 500))
        tail = "FINAL-REAL-ERROR"
        self.steps.publish.side_effect = subprocess.CalledProcessError(
            1, ["gh", "api"], output=f"{prefix}\n{tail}\n", stderr=""
        )
        self.assertEqual(self.main(a_plan()), 1)
        output = self.output.getvalue()
        self.assertIn("... (truncated)", output)
        self.assertIn(tail, output)
        self.assertNotIn("EARLY-MARKER-", output)

    def test_git_rev_parse_failure_is_caught_and_reports_stderr(self):
        error = subprocess.CalledProcessError(
            128,
            ["git", "rev-parse", "--show-toplevel"],
            stderr="fatal: not a git repository\n",
        )
        out = io.StringIO()
        with (
            patch.object(release_local, "run", side_effect=error),
            redirect_stdout(out),
            redirect_stderr(out),
        ):
            self.assertEqual(release_local.main([]), 1)
        text = out.getvalue()
        self.assertIn("release-local:", text)
        self.assertIn("fatal: not a git repository", text)
        self.assertNotIn("logs:", text)

    def test_rebuilding_dependencies_is_passed_to_the_build(self):
        self.main(a_plan(), "--rebuild-dependencies")
        self.assertTrue(self.steps.build.call_args.args[3])


if __name__ == "__main__":
    unittest.main()
