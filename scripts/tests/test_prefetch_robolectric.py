"""Offline tests for the release CI runtime cache."""

import hashlib
import importlib.util
from pathlib import Path
import re
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location(
    "prefetch_robolectric", Path(__file__).resolve().parents[1] / "ci/prefetch_robolectric.py"
)
prefetch = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prefetch)


class PrefetchTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.repository = Path(temporary.name)
        self.target = (
            self.repository / prefetch.ARTIFACT_PATH / "example-version"
            / "android-all-instrumented-example-version.jar"
        )
        self.target.parent.mkdir(parents=True)
        self.payload = b"verified runtime fixture"

    def write_verified(self, path, payload):
        path.write_bytes(payload)
        prefetch.checksum_path(path).write_text(hashlib.sha512(payload).hexdigest(), encoding="ascii")

    def serve(self, url, destination):
        if url.endswith(".sha512"):
            destination.write_text(hashlib.sha512(self.payload).hexdigest(), encoding="ascii")
        else:
            destination.write_bytes(self.payload)

    def test_valid_cache_needs_no_download(self):
        self.write_verified(self.target, self.payload)
        with patch.object(prefetch, "download") as download:
            prefetch.ensure_artifact(self.target)
            download.assert_not_called()

    def test_cache_requires_a_nonempty_file_and_valid_checksum(self):
        self.assertFalse(prefetch.verified(self.target))
        self.write_verified(self.target, b"")
        self.assertFalse(prefetch.verified(self.target))
        self.write_verified(self.target, self.payload)
        prefetch.checksum_path(self.target).write_text("invalid", encoding="ascii")
        self.assertFalse(prefetch.verified(self.target))
        self.write_verified(self.target, self.payload)
        self.target.write_bytes(b"corrupt")
        self.assertFalse(prefetch.verified(self.target))

    def test_corrupt_cache_is_repaired_by_verified_download(self):
        self.write_verified(self.target, self.payload)
        self.target.write_bytes(b"corrupt")
        with patch.object(prefetch, "download", side_effect=self.serve) as download:
            prefetch.ensure_artifact(self.target)
            self.assertEqual(download.call_count, 2)
            self.assertTrue(download.call_args_list[0].args[0].startswith(prefetch.REPOSITORIES[0]))
        self.assertTrue(prefetch.verified(self.target))
        self.assertEqual(self.target.read_bytes(), self.payload)
        self.assertFalse(list(self.target.parent.glob(".prefetch-*")))

    def test_mirror_checksum_mismatch_falls_back_to_maven_central(self):
        self.target.write_bytes(b"old corrupt cache")

        def serve(url, destination):
            # A bad mirror response must not replace the existing cache file.
            self.assertEqual(self.target.read_bytes(), b"old corrupt cache")
            if url.startswith(prefetch.REPOSITORIES[0]) and not url.endswith(".sha512"):
                destination.write_bytes(b"bad mirror")
            else:
                self.serve(url, destination)

        with patch.object(prefetch, "download", side_effect=serve) as download, patch.object(
            prefetch.time, "sleep"
        ) as sleep:
            prefetch.ensure_artifact(self.target)
            self.assertEqual(download.call_count, 4)
            self.assertTrue(download.call_args_list[2].args[0].startswith(prefetch.REPOSITORIES[1]))
            sleep.assert_not_called()
        self.assertTrue(prefetch.verified(self.target))
        self.assertFalse(list(self.target.parent.glob(".prefetch-*")))

    def test_network_failures_are_bounded_and_do_not_publish_partial_files(self):
        self.target.write_bytes(b"old invalid file")
        with patch.object(prefetch, "download", side_effect=OSError("offline")) as download, patch.object(
            prefetch.time, "sleep"
        ) as sleep:
            with self.assertRaisesRegex(prefetch.PrefetchError, "Unable to prepare"):
                prefetch.ensure_artifact(self.target)
            self.assertEqual(
                download.call_count, len(prefetch.REPOSITORIES) * (len(prefetch.RETRY_DELAYS) + 1)
            )
            self.assertEqual([call.args[0] for call in sleep.call_args_list], list(prefetch.RETRY_DELAYS))
        self.assertEqual(self.target.read_bytes(), b"old invalid file")
        self.assertFalse(prefetch.verified(self.target))
        self.assertFalse(list(self.target.parent.glob(".prefetch-*")))

    def test_prefetch_verifies_poms_and_jars_for_every_runtime(self):
        with patch.object(prefetch, "ensure_artifact") as ensure:
            prefetch.prefetch(self.repository)
            expected = [
                self.repository / prefetch.ARTIFACT_PATH / version
                / f"android-all-instrumented-{version}.{extension}"
                for version in prefetch.RUNTIME_VERSIONS.values()
                for extension in ("pom", "jar")
            ]
            self.assertEqual([call.args[0] for call in ensure.call_args_list], expected)

    def test_robolectric_version_changes_require_updating_runtime_table(self):
        project = self.repository / "project"
        catalog = project / "gradle/libs.versions.toml"
        catalog.parent.mkdir(parents=True)
        catalog.write_text('[versions]\nrobolectric = "0.0.0"\n', encoding="utf-8")
        with self.assertRaisesRegex(prefetch.PrefetchError, "Update the runtime versions"):
            prefetch.prefetch(self.repository, project)

    def test_runtime_table_matches_the_explicit_test_sdk_levels(self):
        # Keep the prefetch set in sync with the literal Kotlin SDK annotations.
        sdk_levels = set()
        for source in (prefetch.PROJECT_ROOT / "app/src/test").rglob("*.kt"):
            for match in re.finditer(r"\bsdk\s*=\s*\[([0-9,\s]+)\]", source.read_text(encoding="utf-8")):
                sdk_levels.update(int(level) for level in re.findall(r"\d+", match[1]))
        self.assertEqual(sdk_levels, set(prefetch.RUNTIME_VERSIONS))


if __name__ == "__main__":
    unittest.main()
