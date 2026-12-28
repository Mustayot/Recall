"""Synthetic controls for the Robolectric SDK cache; no network access."""

import hashlib
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import prepare_robolectric_sdks as sdks


class RuntimeCacheTest(unittest.TestCase):
    content = b"synthetic runtime fixture"
    artifact = sdks.Artifact("test-i7", hashlib.sha256(content).hexdigest(), len(content))

    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)
        self.target = self.directory / self.artifact.filename

    def write_verified_fixture(self, url, destination):
        self.assertEqual(
            url, f"{sdks.MAVEN_CENTRAL}/{sdks.ARTIFACT_PATH}/{self.artifact.version}/{self.target.name}"
        )
        self.assertNotEqual(self.target, destination)
        destination.write_bytes(self.content)

    def test_missing_cache_downloads_and_installs_verified_bytes(self):
        with patch.object(sdks, "download", side_effect=self.write_verified_fixture) as download:
            sdks.prepare(self.artifact, self.directory)
            download.assert_called_once()
        self.assertEqual(self.target.read_bytes(), self.content)
        self.assertEqual(list(self.directory.iterdir()), [self.target])

    def test_valid_cache_is_verified_without_download(self):
        self.target.write_bytes(self.content)
        with patch.object(sdks, "download") as download:
            sdks.prepare(self.artifact, self.directory)
            download.assert_not_called()

    def test_corrupt_cache_is_replaced_with_verified_bytes(self):
        self.target.write_bytes(b"bad cache data")
        with patch.object(sdks, "download", side_effect=self.write_verified_fixture):
            sdks.prepare(self.artifact, self.directory)
        self.assertEqual(self.target.read_bytes(), self.content)

    def test_wrong_download_checksum_never_replaces_cache(self):
        self.target.write_bytes(b"bad cache data")
        with patch.object(sdks, "download", side_effect=lambda _, p: p.write_bytes(b"x" * len(self.content))):
            with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                sdks.prepare(self.artifact, self.directory)
        self.assertEqual(self.target.read_bytes(), b"bad cache data")
        self.assertEqual(list(self.directory.iterdir()), [self.target])

    def test_short_download_rejected_before_install(self):
        with patch.object(sdks, "download", side_effect=lambda _, p: p.write_bytes(b"short")):
            with self.assertRaisesRegex(ValueError, "Incomplete SDK jar"):
                sdks.prepare(self.artifact, self.directory)
        self.assertEqual(list(self.directory.iterdir()), [])

    def test_http_partial_response_is_not_admitted(self):
        response = subprocess.CompletedProcess(
            ["curl"], 0, stdout="206\n5\napplication/java-archive\n5\nbytes 0-4/350\n"
        )
        with patch.object(sdks.subprocess, "run", return_value=response):
            with self.assertRaisesRegex(ValueError, "complete HTTP 200"):
                sdks.download("https://repo.maven.apache.org/example", self.target)

    def test_failed_download_does_not_leave_a_partial_jar(self):
        def fail_after_partial(_, path):
            path.write_bytes(b"partial")
            raise subprocess.CalledProcessError(22, "curl")

        with patch.object(sdks, "download", side_effect=fail_after_partial):
            with self.assertRaises(subprocess.CalledProcessError):
                sdks.prepare(self.artifact, self.directory)
        self.assertEqual(list(self.directory.iterdir()), [])

    def test_selected_source_does_not_fall_back_after_http_failure(self):
        with patch.object(sdks, "download", side_effect=subprocess.CalledProcessError(22, "curl")) as download:
            with self.assertRaises(subprocess.CalledProcessError):
                sdks.prepare(self.artifact, self.directory, source="google-mirror")
            download.assert_called_once()
        url, _ = download.call_args.args
        self.assertEqual(
            url, f"{sdks.GOOGLE_CENTRAL_MIRROR}/{sdks.ARTIFACT_PATH}/{self.artifact.version}/{self.target.name}"
        )
        self.assertEqual(list(self.directory.iterdir()), [])

    def test_verify_only_reports_missing_and_corrupt_without_download(self):
        with patch.object(sdks, "download") as download:
            with self.assertRaisesRegex(ValueError, "Missing or invalid SDK jar"):
                sdks.prepare(self.artifact, self.directory, verify_only=True)
            self.target.write_bytes(b"bad cache data")
            with self.assertRaisesRegex(ValueError, "Missing or invalid SDK jar"):
                sdks.prepare(self.artifact, self.directory, verify_only=True)
            download.assert_not_called()


if __name__ == "__main__":
    unittest.main()
