#!/usr/bin/env python3
"""Prepare the verified Android SDK jars used by Recall's Robolectric host tests."""

import argparse
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile
from typing import NamedTuple


MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2"
GOOGLE_CENTRAL_MIRROR = "https://maven-central.storage-download.googleapis.com/maven2"
SOURCES = {"central": MAVEN_CENTRAL, "google-mirror": GOOGLE_CENTRAL_MIRROR}
ARTIFACT_PATH = "org/robolectric/android-all-instrumented"


class Artifact(NamedTuple):
    version: str
    sha256: str
    bytes: int

    @property
    def filename(self) -> str:
        return f"android-all-instrumented-{self.version}.jar"


# Robolectric 4.14.1 selects i7. API 34 is explicit in tests; API 35 is the
# manifest-target default and the highest SDK used for compile-time resources.
ARTIFACTS = (
    Artifact("14-robolectric-10818077-i7", "3fdac2d463f431c6b8d83b9d0ca739e795de75fffedee648c6761bd4bd864701", 151142227),
    Artifact("15-robolectric-12650502-i7", "33c2d7cc4186d4605269d5d411fa1818972c5b30a9f70bfbbd3d430b076af52f", 199527464),
)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as file:
        for block in iter(lambda: file.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def download(url: str, target: Path) -> None:
    # Retry only transient transfer errors handled by curl, not integrity failures.
    response = subprocess.run(
        ["curl", "--fail", "--silent", "--show-error", "--proto", "=https",
         "--connect-timeout", "15", "--max-time", "180", "--retry", "4",
         "--retry-max-time", "180", "--output", str(target), "--write-out",
         "%{http_code}\\n%{size_download}\\n%{content_type}\\n"
         "%header{content-length}\\n%header{content-range}\\n", url],
        stdout=subprocess.PIPE,
        text=True,
    )
    fields = response.stdout.splitlines()
    if len(fields) < 5:
        response.check_returncode()
        raise ValueError("curl did not return transfer diagnostics")
    status, byte_count, mime, length, content_range = fields[-5:]
    # Only these public transfer fields are exposed; never output the body or raw headers.
    print(
        f"SDK source HTTP {status}, download={byte_count} bytes, "
        f"type={mime}, content-length={length or '-'}, range={content_range or '-'}",
        flush=True,
    )
    response.check_returncode()
    if status != "200":
        raise ValueError(f"SDK source did not return a complete HTTP 200 response for {target.name}")


def prepare(
    artifact: Artifact, directory: Path, verify_only: bool = False, source: str = "central"
) -> None:
    target = directory / artifact.filename
    if (not target.is_symlink() and target.is_file() and target.stat().st_size == artifact.bytes
            and sha256(target) == artifact.sha256):
        print(f"Verified cached {target.name}", flush=True)
        return
    if verify_only:
        raise ValueError(f"Missing or invalid SDK jar: {target.name}")

    reason = "invalid cache entry" if target.exists() or target.is_symlink() else "missing jar"
    print(f"Fetching {target.name} from {source} ({reason})", flush=True)
    # Same filesystem so a partial or invalid download never replaces the cache entry.
    with tempfile.TemporaryDirectory(prefix=".download-", dir=directory) as temporary:
        staged = Path(temporary) / target.name
        download(f"{SOURCES[source]}/{ARTIFACT_PATH}/{artifact.version}/{target.name}", staged)
        size = staged.stat().st_size
        if size != artifact.bytes:
            raise ValueError(f"Incomplete SDK jar {target.name}: expected {artifact.bytes} bytes, got {size}")
        actual = sha256(staged)
        if actual != artifact.sha256:
            raise ValueError(
                f"SHA-256 mismatch for {target.name}: expected {artifact.sha256}, got {actual}"
            )
        staged.replace(target)
    print(f"Verified downloaded {target.name}", flush=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="Private local SDK cache directory")
    parser.add_argument("--verify-only", action="store_true", help="Do not download missing or invalid jars")
    parser.add_argument("--source", choices=SOURCES, default="central", help="Choose one Maven Central endpoint")
    args = parser.parse_args()
    try:
        if not args.verify_only:
            args.directory.mkdir(parents=True, exist_ok=True)
        for artifact in ARTIFACTS:
            prepare(artifact, args.directory, args.verify_only, args.source)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"Robolectric SDK preparation failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
