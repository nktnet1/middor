"""Offline regression tests for the dependency export orchestration."""

import importlib.util
import os
import subprocess
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest import mock


spec = importlib.util.spec_from_file_location(
    "export_middor_deps", Path(__file__).with_name("export-middor-deps.py")
)
exporter = importlib.util.module_from_spec(spec)
spec.loader.exec_module(exporter)


class ExporterTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()

    def write_file(self, path: Path, text: str = "fixture") -> Path:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return path

    def test_verification_is_opt_in(self):
        for flags, verify in (([], False), (["--verify"], True)):
            with self.subTest(verify=verify), mock.patch.object(
                sys, "argv", ["export.py", "--accept-android-licenses", *flags]
            ), mock.patch.object(exporter, "run_export", return_value=0) as run:
                self.assertEqual(exporter.main(), 0)
                self.assertEqual(run.call_args.args[0].verify, verify)

    def test_android_cli_and_legacy_sdkmanager_metrics(self):
        sdk = self.root / "sdk"
        bin_dir = sdk / "cmdline-tools/latest/bin"
        android = self.write_file(bin_dir / "android")
        android.chmod(0o755)
        self.assertEqual(
            exporter.sdk_installer(sdk, {}),
            ([android, "--no-metrics", f"--sdk={sdk}"], True),
        )
        android.unlink()
        sdkmanager = self.write_file(bin_dir / "sdkmanager")
        sdkmanager.chmod(0o755)
        env = {"DO_NOT_TRACK": "1"}
        for help_text, status, flags in (
            ("Options:\n  --no-metrics Disable metrics\n", 0, ["--no-metrics"]),
            ("Unknown argument --no-metrics\n", 0, []),
            ("Options:\n  --channel=3\n", 1, []),
        ):
            with self.subTest(help_text=help_text), mock.patch.object(
                exporter.subprocess, "run",
                return_value=subprocess.CompletedProcess([], status, help_text),
            ) as run:
                self.assertEqual(
                    exporter.sdk_installer(sdk, env),
                    ([sdkmanager, *flags, f"--sdk_root={sdk}"], False),
                )
                self.assertEqual(run.call_args.args[0], [sdkmanager, "--no-metrics", "--help"])
                self.assertEqual(run.call_args.kwargs["env"], env)

    def test_sdk_install_requires_the_expected_package_file(self):
        marker = self.root / "sdk/platforms/android-37.1/android.jar"
        calls = []

        def logged(command, *args, **kwargs):
            calls.append(command)
            if "--canary" in command:
                self.write_file(marker)
            return 0

        with mock.patch.object(exporter, "logged", side_effect=logged), mock.patch.object(
            exporter.subprocess, "Popen"
        ):
            exporter.install_sdk_package(
                (["android", "--no-metrics"], True),
                [("platforms;android-37.1", marker)], {}, self.root,
            )
        self.assertEqual(len(calls), 3)
        self.assertNotIn("--beta", calls[0])
        self.assertIn("--beta", calls[1])
        self.assertIn("--canary", calls[2])
        self.assertTrue(all("--no-metrics" in command for command in calls))

    def test_sdk_requirements_use_discovered_versions(self):
        log = self.write_file(
            self.root / "gradle-tasks.log", "EXPORT_BUILD_TOOLS 37.0.0 rc1\nEXPORT_MIN_SDK 34\n"
        )
        self.assertEqual(exporter.export_sdk_requirements(log), ("37.0.0-rc1", 34))
        log.write_text("EXPORT_MIN_SDK 34\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "SDK requirements"):
            exporter.export_sdk_requirements(log)

    def test_robolectric_prefetch_uses_the_worker_cache_and_offline_resolver(self):
        jar = self.write_file(self.root / "gradle-home/robolectric.jar")
        classpath = self.write_file(self.root / "classpath.txt", str(jar))
        env = {
            "EXPORT_ROBO_CLASSPATH": str(classpath),
            "EXPORT_ROBO_MAVEN": str(self.root / "robolectric-maven"),
            "EXPORT_ROBO_FLAT": str(self.root / "robolectric-flat"),
        }
        for phase in ("online", "offline"):
            with self.subTest(phase=phase), mock.patch.object(
                exporter, "logged", return_value=0
            ) as logged:
                self.assertEqual(exporter.prefetch_robolectric(self.root, env, self.root, 34, phase), 0)
                command = logged.call_args.args[0]
                self.assertEqual(command[2], str(jar))
                self.assertIn(f'-Dmaven.repo.local={env["EXPORT_ROBO_MAVEN"]}', command)
                self.assertEqual("-Drobolectric.offline=true" in command, phase == "offline")
                self.assertEqual(
                    f'-Drobolectric.dependency.dir={env["EXPORT_ROBO_FLAT"]}' in command,
                    phase == "offline",
                )
                self.assertEqual(command[-1], "34")
                self.assertTrue(command[-2].is_file())

    def test_dependency_resolution_does_not_invoke_build_tasks(self):
        for gradle_status, robolectric_status, expected in ((0, 0, 0), (2, 0, 2), (0, 3, 3)):
            with self.subTest(gradle=gradle_status, robolectric=robolectric_status), mock.patch.object(
                exporter, "gradle", return_value=gradle_status
            ) as gradle, mock.patch.object(
                exporter, "prefetch_robolectric", return_value=robolectric_status
            ) as robolectric:
                self.assertEqual(
                    exporter.resolve_dependencies(self.root, {}, 2, self.root, "offline", 34),
                    expected,
                )
                self.assertEqual(
                    gradle.call_args.args[4:],
                    ("--continue", "-Pandroid.builder.sdkDownload=false", "--offline",
                     "resolveExportDependencies"),
                )
                self.assertEqual(robolectric.call_count, 0 if gradle_status else 1)
                self.assertEqual(
                    (self.root / "offline-resolve-exit-code.txt").read_text(encoding="utf-8"),
                    f"{expected}\n",
                )

    def test_worker_processes_only_run_verification_when_requested(self):
        for verify in (False, True):
            with self.subTest(worker="docker", verify=verify), mock.patch.object(
                exporter.subprocess, "check_output", side_effect=["image\n", "volume\n"]
            ), mock.patch.object(
                exporter.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)
            ) as run:
                self.assertEqual(exporter.docker_workers(self.root, 2, verify), 0)
                workers = [call.args[0] for call in run.call_args_list if "--worker" in call.args[0]]
                self.assertEqual(len(workers), 2 if verify else 1)
                self.assertIn("warm", workers[0])
                self.assertEqual("--verify" in workers[0], verify)
                if verify:
                    self.assertIn("verify", workers[1])
                    self.assertEqual(workers[1][workers[1].index("--network") + 1], "none")

            with self.subTest(worker="native", verify=verify), mock.patch.object(
                exporter.tempfile, "gettempdir", return_value=str(self.root)
            ), mock.patch.object(
                exporter.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)
            ) as run:
                self.assertEqual(exporter.native_workers(self.root, 2, verify), 0)
                workers = [call.args[0] for call in run.call_args_list]
                self.assertEqual(len(workers), 2 if verify else 1)
                self.assertEqual("--verify" in workers[0], verify)
                if verify:
                    self.assertIn("verify", workers[1])

    def test_export_status_does_not_require_build_reports_unless_verifying(self):
        project = self.root / "project"
        for name in ("gradlew", "app/build.gradle.kts", "gradle/gradle-daemon-jvm.properties"):
            self.write_file(project / name)
        for verify in (False, True):
            args = exporter.argparse.Namespace(
                project=project, output=self.root / f"export-{verify}", native=True,
                jdk_archive=None, jobs=2, part_bytes=1000, verify=verify,
            )

            def worker(exchange, jobs, verify):
                output = exchange / "out"
                self.write_file(output / "online-resolve-exit-code.txt", "0\n")
                if verify:
                    self.write_file(output / "online-exit-code.txt", "3\n")
                return 0

            with self.subTest(verify=verify), mock.patch.object(
                exporter.subprocess, "check_output",
                side_effect=[os.fsencode(project) + b"\n", "fixture\n", b""],
            ), mock.patch.object(
                exporter, "linux_x64", return_value=True
            ), mock.patch.object(
                exporter.shutil, "which", return_value="fixture"
            ), mock.patch.object(
                exporter, "snapshot_sources"
            ), mock.patch.object(exporter, "native_workers", side_effect=worker) as native:
                self.assertEqual(exporter.run_export(args), int(verify))
                self.assertEqual(native.call_args.args[-1], verify)
                info = (args.output / "export-info.txt").read_text(encoding="utf-8")
                self.assertIn(f"verification={'online-and-offline' if verify else 'not-requested'}", info)
                self.assertEqual((args.output / "online-exit-code.txt").exists(), verify)
                self.assertTrue((args.output / "SHA256SUMS").is_file())

    def test_gradle_export_disables_the_native_watcher_and_reports_warnings(self):
        with mock.patch.object(exporter, "logged", return_value=0) as logged:
            self.assertEqual(exporter.gradle(self.root, {}, 2, self.root / "gradle.log", "help"), 0)
            command = logged.call_args.args[0]
            self.assertIn("--no-watch-fs", command)
            self.assertIn("--warning-mode=all", command)

    def test_warm_worker_archives_dependencies_before_optional_builds(self):
        for verify in (False, True):
            with self.subTest(verify=verify):
                exchange = self.root / f"exchange-{verify}"
                workspace = self.root / f"workspace-{verify}"
                output = exchange / "out"
                output.mkdir(parents=True)
                self.write_file(exchange / "source/app/build.gradle.kts", "compileSdk = 37\n")
                self.write_file(exchange / "source/gradle/wrapper/gradle-wrapper.properties")

                def install_jdk(root, *args):
                    self.write_file(root / "jdk/bin/java")

                def install_sdk(root, *args):
                    self.write_file(root / "sdk/platforms/android-37/android.jar")
                    self.write_file(root / "sdk/platform-tools/adb")
                    return ["android", "--no-metrics"], True

                def install_package(installer, candidates, *args):
                    self.assertEqual(candidates[0][0], "build-tools;37.0.0")
                    self.write_file(candidates[0][1])

                def gradle(root, env, jobs, log, *tasks):
                    self.assertEqual(tasks, ("listExportTasks",))
                    log.write_text(
                        "\n".join(f"EXPORT_TASK {task}" for task in exporter.REQUIRED_TASKS)
                        + "\nEXPORT_BUILD_TOOLS 37.0.0\nEXPORT_MIN_SDK 34\n",
                        encoding="utf-8",
                    )
                    return 0

                def resolve(root, env, jobs, out, phase, min_sdk):
                    self.assertEqual((phase, min_sdk), ("online", 34))
                    self.write_file(root / "gradle-home/caches/modules-2/early.jar")
                    self.write_file(root / "gradle-home/wrapper/dists/gradle.zip")
                    self.write_file(root / "robolectric-maven/sdk/android-all-instrumented-test.jar")
                    return 0

                def build(root, *args):
                    self.assertEqual(len(list(output.glob("*.tar.gz"))), 5)
                    self.write_file(root / "gradle-home/caches/modules-2/late.jar")
                    return 0

                with mock.patch.object(exporter, "install_jdk", side_effect=install_jdk), mock.patch.object(
                    exporter, "install_sdk", side_effect=install_sdk
                ), mock.patch.object(
                    exporter, "install_sdk_package", side_effect=install_package
                ), mock.patch.object(exporter, "gradle", side_effect=gradle), mock.patch.object(
                    exporter, "resolve_dependencies", side_effect=resolve
                ) as resolve_mock, mock.patch.object(exporter, "run_checks", side_effect=build) as build_mock:
                    exporter.warm_worker(exchange, workspace, 2, verify)
                self.assertEqual(resolve_mock.call_count, 1)
                self.assertEqual(build_mock.call_count, int(verify))
                self.assertEqual(len(list(output.glob("*.tar.gz"))), 5)
                with tarfile.open(output / "gradle-deps.tar.gz") as archive:
                    self.assertIn("caches/modules-2/early.jar", archive.getnames())
                    self.assertNotIn("caches/modules-2/late.jar", archive.getnames())

                def offline_resolve(root, env, jobs, out, phase, min_sdk):
                    self.assertEqual((phase, min_sdk, env["EXPORT_OFFLINE"]), ("offline", 34, "1"))
                    jar = root / "robolectric-maven/sdk/android-all-instrumented-test.jar"
                    self.assertEqual((root / "robolectric-flat" / jar.name).resolve(), jar.resolve())
                    self.assertTrue((root / "sdk/platform-tools/adb").is_file())
                    self.assertTrue((root / "sdk/build-tools/37.0.0/aidl").is_file())
                    return 0

                with mock.patch.object(exporter, "resolve_dependencies", side_effect=offline_resolve), mock.patch.object(
                    exporter, "run_checks", return_value=7
                ) as checks:
                    self.assertEqual(exporter.verify_worker(exchange, workspace, 2), 7)
                    self.assertEqual(checks.call_args.args[-1], "offline")


if __name__ == "__main__":
    unittest.main()
