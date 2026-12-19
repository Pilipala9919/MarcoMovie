#!/usr/bin/env python3
"""Run host JVM tests for shared API 14+ RemoteNoticePolicy against bundled AOSP org.json."""

from __future__ import annotations

import pathlib
import shutil
import subprocess
import sys
import tempfile


ROOT = pathlib.Path(__file__).resolve().parents[2]
AOSP_JSON_DIR = ROOT / "android-tv" / "tests" / "lib" / "aosp-json"
POLICY_SRC = ROOT / "shared" / "java" / "com" / "pilipala" / "source" / "RemoteNoticePolicy.java"
TEST_SRC = ROOT / "android-tv" / "tests" / "RemoteNoticePolicyChecks.java"


def main() -> int:
    javac = shutil.which("javac")
    java = shutil.which("java")
    if not javac or not java:
        print("javac/java not found", file=sys.stderr)
        return 1

    aosp_sources = sorted(
        str(p) for p in AOSP_JSON_DIR.rglob("*.java") if p.is_file()
    )
    if not aosp_sources:
        print(f"Missing AOSP org.json sources under {AOSP_JSON_DIR}", file=sys.stderr)
        return 1

    with tempfile.TemporaryDirectory(prefix="remote-notice-checks-") as tmp:
        out_dir = pathlib.Path(tmp)
        subprocess.run(
            [
                javac,
                "-encoding",
                "UTF-8",
                "-source",
                "8",
                "-target",
                "8",
                "-Xlint:-options",
                "-d",
                str(out_dir),
                *aosp_sources,
                str(POLICY_SRC),
                str(TEST_SRC),
            ],
            check=True,
        )
        subprocess.run(
            [
                java,
                "-cp",
                str(out_dir),
                "RemoteNoticePolicyChecks",
            ],
            check=True,
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
