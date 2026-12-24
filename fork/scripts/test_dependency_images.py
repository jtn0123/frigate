"""Verify that dependency reuse cannot silently ignore changed build inputs."""

import importlib.util
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location(
    "dependency_images", Path(__file__).with_name("dependency_images.py")
)
dependencies = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(dependencies)


def dockerfile_stages(text: str) -> dict[str, tuple[str, list[str]]]:
    """Map each named stage to its base and instructions, joining continued lines."""
    stages: dict[str, tuple[str, list[str]]] = {}
    current = None
    for line in re.sub(r"\\\n", " ", text).splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        stage = re.match(
            r"FROM\s+(?:--platform=\S+\s+)?(\S+)\s+AS\s+(\S+)$", line, re.IGNORECASE
        )
        if stage:
            current = stage.group(2)
            stages[current] = (stage.group(1), [])
        elif current:
            stages[current][1].append(line)
    return stages


def stage_closure(
    stages: dict[str, tuple[str, list[str]]], targets: list[str], args: dict[str, str]
) -> tuple[set[str], set[str]]:
    """Find the stages the targets build on, and the names this file does not define."""

    def expand(name: str) -> str:
        for arg, value in args.items():
            name = name.replace("${" + arg + "}", value).replace("$" + arg, value)
        return name

    reached: set[str] = set()
    external: set[str] = set()
    pending = list(targets)
    while pending:
        name = expand(pending.pop())
        if name in reached:
            continue
        if name not in stages:
            external.add(name)
            continue
        reached.add(name)
        base, instructions = stages[name]
        pending.append(base)
        pending.extend(re.findall(r"\bfrom=([^\s,]+)", " ".join(instructions)))
    return reached, external


def repository_paths(instructions: list[str]) -> set[str]:
    """List the build-context paths that COPY, ADD and bind mounts read."""
    paths: set[str] = set()
    for line in instructions:
        for mount in re.findall(r"--mount=(\S+)", line):
            options = dict(o.split("=", 1) for o in mount.split(",") if "=" in o)
            if options.get("type", "bind") == "bind" and "from" not in options:
                paths.add(options["source"])
        words = line.split()
        if words[0].upper() in ("COPY", "ADD") and not any(
            word.startswith("--from=") for word in words
        ):
            sources = [word for word in words[1:] if not word.startswith("--")][:-1]
            paths.update(source for source in sources if "://" not in source)
    return {
        re.sub(r"\$\{?\w+\}?", "*", path.removeprefix("./")).rstrip("/")
        for path in paths
    }


class TestDependencyImages(unittest.TestCase):
    def test_regular_application_stage_does_not_repeat_system_setup(self):
        source = (
            Path(__file__).resolve().parents[2] / "docker/main/Dockerfile"
        ).read_text()
        stage = re.search(
            r"^FROM [^\n]+ AS frigate\n(.*)", source, re.MULTILINE | re.DOTALL
        )
        self.assertIsNotNone(stage)
        self.assertNotRegex(stage.group(1), r"(?m)^RUN ")
        self.assertIn("COPY --link --from=rootfs / /", stage.group(1))
        self.assertLess(source.index("bash /tmp/prepare_rootless.sh"), stage.start())

    def test_frontend_only_change_does_not_rebuild_runtime_dependencies(self):
        digest = "example.invalid/image@sha256:" + "a" * 64
        with tempfile.TemporaryDirectory() as directory:
            argv = [
                "dependency_images.py",
                "--repository",
                "example.invalid/image",
                "--cache",
                "example.invalid/image:cache",
                "--amd64-tags",
                "example.invalid/image:app-amd64",
                "--rocm-tags",
                "example.invalid/image:app-rocm",
                "--output",
                directory,
            ]
            with (
                patch.object(sys, "argv", argv),
                patch.object(dependencies, "dependency_key", return_value="test-key"),
                patch.object(dependencies, "web_key", return_value="web-key"),
                patch.object(
                    dependencies,
                    "image_digest",
                    side_effect=[digest, digest, None, digest, digest, digest],
                ),
                patch.object(dependencies.subprocess, "run") as run,
            ):
                dependencies.main()
            self.assertEqual(run.call_count, 2)
            prepare = run.call_args_list[0].args[0]
            self.assertEqual(prepare[-1], "web")
            self.assertNotIn("dependencies", prepare)
            report = json.loads((Path(directory) / "results.json").read_text())
            self.assertTrue(report["dependencies_reused"])
            self.assertFalse(report["web_reused"])

    def test_frontend_sources_invalidate_artifact_but_backend_and_output_do_not(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name in (
                "web/src/App.tsx",
                "docker/main/Dockerfile",
                "docker/fork-dependencies.hcl",
                ".dockerignore",
                "fork/scripts/dependency_images.py",
            ):
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("fixture\n")
            key = dependencies.web_key(root, "generation")
            for name in (
                "frigate/app.py",
                "web/dist/index.html",
                "web/node_modules/package/index.js",
                "web/.npm/cache",
            ):
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("generated\n")
            self.assertEqual(key, dependencies.web_key(root, "generation"))
            (root / "web/src/App.tsx").write_text("changed source\n")
            self.assertNotEqual(key, dependencies.web_key(root, "generation"))

    def test_explicit_refresh_bypasses_cache_even_when_images_exist(self):
        digest = "example.invalid/image@sha256:" + "a" * 64
        with tempfile.TemporaryDirectory() as directory:
            argv = [
                "dependency_images.py",
                "--repository",
                "example.invalid/image",
                "--cache",
                "example.invalid/image:cache",
                "--amd64-tags",
                "example.invalid/image:app-amd64",
                "--rocm-tags",
                "example.invalid/image:app-rocm",
                "--output",
                directory,
                "--rebuild-dependencies",
            ]
            with (
                patch.object(sys, "argv", argv),
                patch.object(dependencies, "dependency_key", return_value="test-key"),
                patch.object(dependencies, "web_key", return_value="web-key"),
                patch.object(dependencies, "image_digest", return_value=digest),
                patch.object(dependencies.subprocess, "run") as run,
            ):
                dependencies.main()
            self.assertEqual(run.call_count, 2)
            dependency_command = run.call_args_list[0].args[0]
            self.assertIn("--no-cache", dependency_command)
            self.assertIn("--pull", dependency_command)
            self.assertNotIn("--no-cache", run.call_args_list[1].args[0])
            report = json.loads((Path(directory) / "results.json").read_text())
            self.assertFalse(report["dependencies_reused"])
            self.assertTrue(report["dependency_cache_bypassed"])

    def test_reused_images_skip_dependency_build_and_pin_runtime_inputs(self):
        digest = "example.invalid/image@sha256:" + "a" * 64
        with tempfile.TemporaryDirectory() as directory:
            argv = [
                "dependency_images.py",
                "--repository",
                "example.invalid/image",
                "--cache",
                "example.invalid/image:cache",
                "--amd64-tags",
                "example.invalid/image:app-amd64",
                "--rocm-tags",
                "example.invalid/image:app-rocm",
                "--output",
                directory,
            ]
            with (
                patch.object(sys, "argv", argv),
                patch.object(dependencies, "dependency_key", return_value="test-key"),
                patch.object(dependencies, "web_key", return_value="web-key"),
                patch.object(dependencies, "image_digest", return_value=digest),
                patch.object(dependencies.subprocess, "run") as run,
            ):
                dependencies.main()
            self.assertEqual(run.call_count, 1)
            self.assertIn("docker/fork-runtime.hcl", run.call_args.args[0])
            self.assertEqual(
                run.call_args.kwargs["env"]["DEPENDENCY_ROCM_IMAGE"], digest
            )
            report = json.loads((Path(directory) / "results.json").read_text())
            self.assertTrue(report["dependencies_reused"])
            self.assertEqual(report["dependency_seconds"], 0)

    def test_failed_dependency_build_never_starts_application_build(self):
        with tempfile.TemporaryDirectory() as directory:
            argv = [
                "dependency_images.py",
                "--repository",
                "example.invalid/image",
                "--cache",
                "example.invalid/image:cache",
                "--amd64-tags",
                "example.invalid/image:app-amd64",
                "--rocm-tags",
                "example.invalid/image:app-rocm",
                "--output",
                directory,
            ]
            with (
                patch.object(sys, "argv", argv),
                patch.object(dependencies, "dependency_key", return_value="test-key"),
                patch.object(dependencies, "web_key", return_value="web-key"),
                patch.object(dependencies, "image_digest", return_value=None),
                patch.object(
                    dependencies.subprocess,
                    "run",
                    side_effect=subprocess.CalledProcessError(1, "build"),
                ) as run,
            ):
                with self.assertRaises(subprocess.CalledProcessError):
                    dependencies.main()
            self.assertEqual(run.call_count, 1)
            self.assertIn("docker/fork-dependencies.hcl", run.call_args.args[0])
            self.assertFalse((Path(directory) / "results.json").exists())

    def amd64_only(self, directory, digests, attest=False):
        """Run main without --rocm-tags; returns the inspected tags and bakes."""
        argv = [
            "dependency_images.py",
            "--repository",
            "example.invalid/image",
            "--cache",
            "example.invalid/image:cache",
            "--amd64-tags",
            "example.invalid/image:app-amd64",
            "--output",
            directory,
        ]
        if attest:
            argv.append("--attest")
        with (
            patch.object(sys, "argv", argv),
            patch.object(dependencies, "dependency_key", return_value="test-key"),
            patch.object(dependencies, "web_key", return_value="web-key"),
            patch.object(
                dependencies, "image_digest", side_effect=digests
            ) as image_digest,
            patch.object(dependencies.subprocess, "run") as run,
        ):
            dependencies.main()
        inspected = [call.args[1] for call in image_digest.call_args_list]
        return inspected, run.call_args_list

    def test_amd64_only_build_never_builds_or_requires_rocm(self):
        digest = "example.invalid/image@sha256:" + "a" * 64
        with tempfile.TemporaryDirectory() as directory:
            inspected, bakes = self.amd64_only(
                directory, [None, None, digest, digest], attest=True
            )
        self.assertEqual(
            inspected,
            [
                "example.invalid/image:deps-test-key-amd64",
                "example.invalid/image:web-web-key",
            ]
            * 2,
        )
        self.assertEqual(len(bakes), 2)
        prepare, application = (bake.args[0] for bake in bakes)
        for command in (prepare, application):
            self.assertIn("--provenance=mode=max", command)
            self.assertIn("--sbom=true", command)
        self.assertEqual(prepare[-2:], ["amd64-runtime", "web"])
        self.assertEqual(application[-1], "amd64")
        env = bakes[1].kwargs["env"]
        for name in ("ROCM_TAGS", "DEPENDENCY_ROCM_TAG", "DEPENDENCY_ROCM_IMAGE"):
            self.assertNotIn(name, env)
        self.assertEqual(env["DEPENDENCY_AMD64_IMAGE"], digest)
        for name in ("DEPENDENCY_CACHE_FROM", "RUNTIME_CACHE_FROM"):
            self.assertNotIn("rocm", env[name])
            self.assertNotIn("ghcr.io/blakeblackshear/frigate:cache-amd64", env[name])
            self.assertIn("example.invalid/image:cache-amd64", env[name])

    def test_explicit_seed_caches_still_reach_bake_env(self):
        digest = "example.invalid/image@sha256:" + "a" * 64
        upstream_cache = "ghcr.io/blakeblackshear/frigate:cache-amd64"
        with tempfile.TemporaryDirectory() as directory:
            seeds = Path(directory) / "seeds.json"
            seeds.write_text(json.dumps([upstream_cache]))
            argv = [
                "dependency_images.py",
                "--repository",
                "example.invalid/image",
                "--cache",
                "example.invalid/image:cache",
                "--amd64-tags",
                "example.invalid/image:app-amd64",
                "--output",
                directory,
                "--seed-caches",
                str(seeds),
            ]
            with (
                patch.object(sys, "argv", argv),
                patch.object(dependencies, "dependency_key", return_value="test-key"),
                patch.object(dependencies, "web_key", return_value="web-key"),
                patch.object(dependencies, "image_digest", return_value=digest),
                patch.object(dependencies.subprocess, "run") as run,
            ):
                dependencies.main()
            env = run.call_args.kwargs["env"]
            for name in ("DEPENDENCY_CACHE_FROM", "RUNTIME_CACHE_FROM"):
                self.assertIn(upstream_cache, env[name])

    def test_release_local_invocation_never_pulls_upstream_caches(self):
        scripts_dir = str(Path(__file__).resolve().parent)
        if scripts_dir not in sys.path:
            sys.path.insert(0, scripts_dir)
        import release_local

        digest = "ghcr.io/jtn0123/frigate@sha256:" + "a" * 64
        plan = release_local.Plan(
            "0" * 40,
            "0.18.3-20261208.local1",
            False,
            "ghcr.io/jtn0123/frigate",
            ["ghcr.io/jtn0123/frigate:main"],
            None,
        )
        with tempfile.TemporaryDirectory() as directory:
            with patch.object(release_local.subprocess, "run") as run_release:
                release_local.build(
                    plan,
                    Path(directory),
                    Path(directory),
                    False,
                    release_local.EMULATORS["rosetta"],
                )
            command = run_release.call_args.args[0]
            self.assertNotIn("--seed-caches", command)
            script_index = next(
                i
                for i, arg in enumerate(command)
                if arg.endswith("dependency_images.py")
            )
            dep_argv = command[script_index:]
            with (
                patch.object(sys, "argv", dep_argv),
                patch.object(dependencies, "dependency_key", return_value="test-key"),
                patch.object(dependencies, "web_key", return_value="web-key"),
                patch.object(dependencies, "image_digest", return_value=digest),
                patch.object(dependencies.subprocess, "run") as run_bake,
            ):
                dependencies.main()
            env = run_bake.call_args.kwargs["env"]
            for name in ("DEPENDENCY_CACHE_FROM", "RUNTIME_CACHE_FROM"):
                refs = [ref for ref in env[name].split(",") if ref]
                self.assertTrue(refs)
                for ref in refs:
                    self.assertNotIn("blakeblackshear", ref)
                    self.assertTrue(ref.startswith("ghcr.io/jtn0123/frigate:cache"))

    def test_no_fork_bake_file_defaults_to_upstream_cache(self):
        root = Path(__file__).resolve().parents[2]
        bake_files = sorted((root / "docker").glob("fork*.hcl"))
        self.assertGreaterEqual(len(bake_files), 3)
        for path in bake_files:
            with self.subTest(path=path.name):
                self.assertNotIn("blakeblackshear", path.read_text())

    def test_amd64_only_reuses_its_dependencies_without_a_rocm_image(self):
        digest = "example.invalid/image@sha256:" + "a" * 64
        with tempfile.TemporaryDirectory() as directory:
            inspected, bakes = self.amd64_only(directory, [digest, digest])
            report = json.loads((Path(directory) / "results.json").read_text())
        self.assertEqual(len(inspected), 2)
        self.assertEqual(len(bakes), 1)
        self.assertIn("docker/fork-runtime.hcl", bakes[0].args[0])
        self.assertEqual(bakes[0].args[0][-1], "amd64")
        self.assertTrue(report["dependencies_reused"])
        self.assertEqual(set(report["images"]), {"amd64", "web"})

    def test_application_rootfs_copies_match_main_image(self):
        root = Path(__file__).resolve().parents[2]
        main = (root / "docker/main/Dockerfile").read_text()
        stage = main.split("FROM scratch AS rootfs", 1)[1].split(
            "FROM deps AS frigate-runtime", 1
        )[0]
        isolated = (root / "docker/fork-rootfs.Dockerfile").read_text()

        def instructions(text):
            return [
                line
                for line in text.splitlines()
                if line.startswith(("WORKDIR ", "COPY "))
            ]

        self.assertEqual(instructions(stage), instructions(isolated))

    def test_application_graph_has_only_pinned_dependencies_and_application(self):
        digest = "ghcr.io/example/frigate@sha256:" + "a" * 64
        env = os.environ | {
            "DEPENDENCY_AMD64_IMAGE": digest,
            "DEPENDENCY_ROCM_IMAGE": digest,
            "WEB_ASSETS_IMAGE": digest,
            "CACHE": "example.invalid/frigate:cache",
            "AMD64_TAGS": "example.invalid/frigate:amd64",
            "ROCM_TAGS": "example.invalid/frigate:rocm",
            "RUNTIME_CACHE_FROM": "example.invalid/frigate:cache-app",
        }
        result = subprocess.run(
            [
                "docker",
                "buildx",
                "bake",
                "-f",
                "docker/fork-runtime.hcl",
                "--print",
                "fork",
            ],
            cwd=Path(__file__).resolve().parents[2],
            env=env,
            capture_output=True,
            text=True,
            check=True,
        )
        targets = json.loads(result.stdout)["target"]
        self.assertEqual(set(targets), {"amd64", "rocm", "rootfs"})
        self.assertEqual(
            targets["rootfs"]["dockerfile"], "docker/fork-rootfs.Dockerfile"
        )
        for name in ("amd64", "rocm"):
            self.assertEqual(
                targets[name]["dockerfile"], "docker/fork-runtime.Dockerfile"
            )
        self.assertEqual(
            targets["rootfs"]["contexts"], {"web-build": "docker-image://" + digest}
        )
        original = subprocess.run(
            [
                "docker",
                "buildx",
                "bake",
                "-f",
                "docker/rocm/rocm.hcl",
                "--print",
                "rocm",
            ],
            cwd=Path(__file__).resolve().parents[2],
            env=env | {"HSA_OVERRIDE": "0"},
            capture_output=True,
            text=True,
            check=True,
        )
        # The application image also takes ROCM, which keeps that variant root.
        self.assertEqual(targets["rocm"]["args"].pop("ROCM"), "1")
        self.assertEqual(
            targets["rocm"]["args"],
            json.loads(original.stdout)["target"]["rocm"]["args"],
        )
        for name, base in (("amd64", "runtime"), ("rocm", "runtime")):
            self.assertEqual(
                targets[name]["contexts"][base], "docker-image://" + digest
            )
            self.assertEqual(targets[name]["contexts"]["rootfs"], "target:rootfs")
            self.assertEqual(targets[name]["platforms"], ["linux/amd64"])
            # The deps stage labels upstream's repository; the published
            # images must name the fork's instead.
            self.assertEqual(
                targets[name]["labels"]["org.opencontainers.image.source"],
                "https://github.com/jtn0123/frigate",
            )

    def test_registry_error_is_not_treated_as_missing_dependencies(self):
        for error in (b"unauthorized", b"connection refused", b"429 Too Many Requests"):
            with patch.object(
                dependencies.subprocess,
                "run",
                return_value=subprocess.CompletedProcess([], 1, b"", error),
            ):
                with self.assertRaises(RuntimeError):
                    dependencies.image_digest(["docker"], "example.invalid/image:tag")

    def test_registry_digest_is_used_without_rehashing_formatted_output(self):
        digest = "sha256:" + "a" * 64
        result = subprocess.CompletedProcess(
            [], 0, json.dumps({"digest": digest}).encode(), b""
        )
        with patch.object(dependencies.subprocess, "run", return_value=result):
            self.assertEqual(
                dependencies.image_digest(["docker"], "localhost:5007/image:tag"),
                "localhost:5007/image@" + digest,
            )

    def dependency_fixture(self, root):
        """Create every dependency input, with a file inside each directory."""
        for name in (
            dependencies.INPUT_PATHS
            + dependencies.ROCM_INPUT_PATHS
            + (
                "fork/requirements-runtime-amd64.lock",
                "fork/requirements-runtime-arm64.lock",
            )
        ):
            path = root / name
            if name in ("docker/main", "docker/rocm"):
                path.mkdir(parents=True)
                (path / "Dockerfile").write_text("FROM debian:12\n")
            else:
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("fixture\n")

    def test_application_change_reuses_key_but_dependency_change_invalidates_it(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.dependency_fixture(root)
            key = dependencies.dependency_key(root, "2026-09")
            (root / "frigate").mkdir()
            (root / "frigate/app.py").write_text("changed application\n")
            self.assertEqual(key, dependencies.dependency_key(root, "2026-09"))
            dependency = root / "docker/main/new-install-script.sh"
            dependency.write_text("dependency\n")
            changed = dependencies.dependency_key(root, "2026-09")
            self.assertNotEqual(key, changed)
            dependency.chmod(0o755)
            self.assertNotEqual(changed, dependencies.dependency_key(root, "2026-09"))
            self.assertNotEqual(key, dependencies.dependency_key(root, "2026-10"))

    def test_runtime_lock_change_invalidates_dependencies(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.dependency_fixture(root)
            key = dependencies.dependency_key(root, "2026-09")
            # The wheels stage copies every architecture's lock, not only amd64's.
            (root / "fork/requirements-runtime-arm64.lock").write_text("bumped\n")
            changed = dependencies.dependency_key(root, "2026-09")
            self.assertNotEqual(key, changed)
            (root / "fork/requirements-runtime-riscv64.lock").write_text("new\n")
            self.assertNotEqual(changed, dependencies.dependency_key(root, "2026-09"))

    def test_unrelated_docker_files_do_not_invalidate_amd64_dependencies(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.dependency_fixture(root)
            amd64 = dependencies.dependency_key(root, "2026-09", "amd64")
            rocm = dependencies.dependency_key(root, "2026-09", "rocm")
            self.assertNotEqual(amd64, rocm)
            for name in (
                "docker/fork-runtime.Dockerfile",
                "docker/tensorrt/Dockerfile",
                "fork/requirements-dev.lock",
            ):
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("application or other variant\n")
            self.assertEqual(amd64, dependencies.dependency_key(root, "2026-09"))
            self.assertEqual(rocm, dependencies.dependency_key(root, "2026-09", "rocm"))
            (root / "docker/rocm/rocm.hcl").write_text("ROCm only\n")
            self.assertEqual(amd64, dependencies.dependency_key(root, "2026-09"))
            self.assertNotEqual(
                rocm, dependencies.dependency_key(root, "2026-09", "rocm")
            )

    def test_missing_runtime_locks_fail_instead_of_reusing_incomplete_key(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.dependency_fixture(root)
            for lock in (root / "fork").glob("requirements-runtime-*.lock"):
                lock.unlink()
            with self.assertRaises(FileNotFoundError):
                dependencies.dependency_key(root, "2026-09")

    def test_each_architecture_reuses_its_own_dependency_image(self):
        digest = "example.invalid/image@sha256:" + "a" * 64
        with tempfile.TemporaryDirectory() as directory:
            argv = [
                "dependency_images.py",
                "--repository",
                "example.invalid/image",
                "--cache",
                "example.invalid/image:cache",
                "--amd64-tags",
                "example.invalid/image:app-amd64",
                "--rocm-tags",
                "example.invalid/image:app-rocm",
                "--output",
                directory,
            ]
            with (
                patch.object(sys, "argv", argv),
                patch.object(
                    dependencies,
                    "dependency_key",
                    side_effect=lambda _source, _refresh, arch: f"{arch}-key",
                ),
                patch.object(dependencies, "web_key", return_value="web-key"),
                patch.object(
                    dependencies, "image_digest", return_value=digest
                ) as image_digest,
                patch.object(dependencies.subprocess, "run"),
            ):
                dependencies.main()
            inspected = [call.args[1] for call in image_digest.call_args_list]
            report = json.loads((Path(directory) / "results.json").read_text())
        self.assertEqual(
            inspected,
            [
                "example.invalid/image:deps-amd64-key-amd64",
                "example.invalid/image:deps-rocm-key-rocm",
                "example.invalid/image:web-web-key",
            ],
        )
        self.assertEqual(report["key"], "amd64-key")
        self.assertEqual(report["keys"], {"amd64": "amd64-key", "rocm": "rocm-key"})

    def assert_inputs_cover(self, root, dockerfile, targets, arch):
        """Every file the targets' stages read must be in that image's key."""
        stages = dockerfile_stages((root / dockerfile).read_text())
        reached, external = stage_closure(stages, targets, {"HSA_OVERRIDE": "0"})
        inputs = dependencies.dependency_inputs(root, arch)
        referenced = {dockerfile, "docker/fork-dependencies.hcl", ".dockerignore"}
        for name in reached:
            referenced |= repository_paths(stages[name][1])
        for pattern in sorted(referenced):
            matches = [path.relative_to(root).as_posix() for path in root.glob(pattern)]
            self.assertTrue(matches, f"{dockerfile} reads missing {pattern}")
            for match in matches:
                self.assertTrue(
                    any(match == i or match.startswith(i + "/") for i in inputs),
                    f"{match} is read by the {arch} dependencies but not in their key",
                )
        return reached, external

    def test_dependency_key_covers_every_file_the_dependency_stages_read(self):
        root = Path(__file__).resolve().parents[2]
        reached, external = self.assert_inputs_cover(
            root, "docker/main/Dockerfile", ["frigate-runtime"], "amd64"
        )
        self.assertTrue({"deps", "wheels", "nginx", "models"} <= reached)
        # Only the application build reads these, so they stay out of the key.
        self.assertFalse(reached & {"devcontainer", "web-build", "rootfs", "frigate"})
        self.assertNotIn("fork/requirements-dev.lock", dependencies.INPUT_PATHS)
        reached, external = self.assert_inputs_cover(
            root, "docker/rocm/Dockerfile", ["rocm-runtime"], "rocm"
        )
        self.assertIn("deps-prelim", reached)
        # The ROCm stages build on these regular stages, already covered above.
        self.assertEqual(external - {"scratch"}, {"deps"})

    def test_missing_input_fails_instead_of_reusing_incomplete_key(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaises(FileNotFoundError):
                dependencies.dependency_key(Path(directory), "2026-09")

    def test_runtime_references_require_exact_digest(self):
        valid = "ghcr.io/example/frigate@sha256:" + "a" * 64
        self.assertEqual(dependencies.validate_digest(valid), valid)
        for invalid in ("ghcr.io/example/frigate:latest", "", valid + "\n"):
            with self.assertRaises(ValueError):
                dependencies.validate_digest(invalid)


if __name__ == "__main__":
    unittest.main()
