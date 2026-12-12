"""Measure one Android search module on synthetic sources, not network or UI latency.

Use the same test file in both checkouts, e.g.:
    python scripts/benchmark_android_search.py tv
    python scripts/benchmark_android_search.py mobile
Needs the respective Android JVM test toolchain. No production endpoints are contacted.
"""
import argparse
import math
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("edition", choices=("tv", "mobile"))
    parser.add_argument("--samples", type=int, default=40)
    args = parser.parse_args()
    if args.samples < 1:
        parser.error("samples must be positive")
    tests = Path(__file__).resolve().parents[1] / ("android-" + args.edition) / "tests"
    sys.path.insert(0, str(tests))
    from android_compile_support import SUFFIX, compile_real_android_sources, resolve_jdk_bin

    with tempfile.TemporaryDirectory(prefix="search-probe-") as tmp:
        work = Path(tmp)
        classpath = compile_real_android_sources(
            classes_dir=work / "classes", work_dir=work,
            test_sources=[tests / "SearchLatencyProbe.java"],
        )
        output = subprocess.check_output(
            [str(resolve_jdk_bin() / ("java" + SUFFIX)), "-cp", os.pathsep.join(map(str, classpath)),
             "com.pilipala.marcomovie.SearchLatencyProbe", str(args.samples)],
            text=True,
        )

    groups = {}
    for line in output.splitlines():
        if line.startswith("sample "):
            _, scenario, first, total, peak = line.split()
            groups.setdefault(scenario, []).append((int(first), int(total), int(peak)))
    if not groups:
        raise RuntimeError("no timing samples")
    for scenario, samples in groups.items():
        if len(samples) != args.samples:
            raise RuntimeError("incomplete timings")
        print(args.edition, scenario, "n=", len(samples), "peak=", max(s[2] for s in samples))
        for index, label in enumerate(("first valid callback", "all callbacks")):
            values = sorted(s[index] / 1e6 for s in samples)
            p50, p95 = (values[math.ceil(p * len(values)) - 1] for p in (0.5, 0.95))
            print(f"  {label} ms: p50={p50:.2f} p95={p95:.2f}")


if __name__ == "__main__":
    main()
