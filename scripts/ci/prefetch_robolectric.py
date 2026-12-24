#!/usr/bin/env python3
"""Verify and populate Robolectric's Maven runtime cache before Android tests."""

from __future__ import annotations

import argparse
import hashlib
import re
import subprocess
import sys
import tempfile
import time
import tomllib
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parents[2]
ROBOLECTRIC_VERSION = "4.18.1"
# Match the explicit SDKs in app/src/test for the pinned Robolectric version.
RUNTIME_VERSIONS = {
    34: "14-robolectric-10818077-i7",
    36: "16-robolectric-13921718-2-i7",
}
ARTIFACT_PATH = Path("org/robolectric/android-all-instrumented")
REPOSITORIES = (
    f"https://maven-central.storage-download.googleapis.com/maven2/{ARTIFACT_PATH.as_posix()}",
    f"https://repo.maven.apache.org/maven2/{ARTIFACT_PATH.as_posix()}",
)
RETRY_DELAYS = (15, 30)


class PrefetchError(RuntimeError):
    pass


def checksum_path(path: Path) -> Path:
    return path.with_name(path.name + ".sha512")


def verified(path: Path) -> bool:
    try:
        if not path.is_file() or path.stat().st_size == 0:
            return False
        expected = checksum_path(path).read_text(encoding="ascii").strip()
        if not re.fullmatch(r"[0-9a-fA-F]{128}", expected):
            return False
        with path.open("rb") as source:
            return hashlib.file_digest(source, "sha512").hexdigest() == expected.lower()
    except (OSError, UnicodeError):
        return False


def download(url: str, destination: Path) -> None:
    subprocess.run(
        ["curl", "-q", "--fail", "--location", "--silent", "--show-error",
         "--proto", "=https", "--proto-redir", "=https", "--connect-timeout", "30",
         "--max-time", "300", "--output", str(destination), url],
        check=True,
    )


def fetch_from(target: Path, repository_url: str) -> None:
    url = f"{repository_url}/{target.parent.name}/{target.name}"
    # Keep unverified data away from the Maven cache until both downloads pass.
    with tempfile.TemporaryDirectory(prefix=".prefetch-", dir=target.parent) as temporary:
        candidate = Path(temporary) / target.name
        download(url, candidate)
        download(url + ".sha512", checksum_path(candidate))
        if not verified(candidate):
            raise PrefetchError(f"Checksum verification failed for {url}")
        candidate.replace(target)
        checksum_path(candidate).replace(checksum_path(target))


def ensure_artifact(target: Path) -> None:
    if verified(target):
        print(f"Verified cached {target.name}", flush=True)
        return

    target.parent.mkdir(parents=True, exist_ok=True)
    for delay in (*RETRY_DELAYS, None):
        errors = []
        for repository_url in REPOSITORIES:
            try:
                fetch_from(target, repository_url)
                print(f"Verified downloaded {target.name}", flush=True)
                return
            except (PrefetchError, subprocess.CalledProcessError, OSError) as error:
                errors.append(f"{repository_url}: {error}")

        detail = " | ".join(errors)
        if delay is None:
            raise PrefetchError(f"Unable to prepare {target.name}: {detail}")
        print(f"{detail}. Retrying in {delay}s", file=sys.stderr, flush=True)
        time.sleep(delay)


def check_catalog(project: Path) -> None:
    with (project / "gradle/libs.versions.toml").open("rb") as catalog:
        version = tomllib.load(catalog)["versions"]["robolectric"]
    if version != ROBOLECTRIC_VERSION:
        raise PrefetchError(
            f"Robolectric changed to {version}. Update the runtime versions in {Path(__file__).name}."
        )


def prefetch(repository: Path, project: Path = PROJECT_ROOT) -> None:
    check_catalog(project)
    for api, version in RUNTIME_VERSIONS.items():
        print(f"Preparing Robolectric API {api}", flush=True)
        directory = repository / ARTIFACT_PATH / version
        for extension in ("pom", "jar"):
            ensure_artifact(directory / f"android-all-instrumented-{version}.{extension}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--repository", type=Path, default=Path.home() / ".m2/repository",
        help="Robolectric's local Maven repository",
    )
    args = parser.parse_args(argv)
    try:
        prefetch(args.repository.expanduser())
    except (PrefetchError, OSError, ValueError, KeyError) as error:
        print(f"Could not prepare Robolectric runtimes: {error}", file=sys.stderr)
        return 1
    print("All required Robolectric runtimes are verified and cached", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
