"""Verification runner for all 20 Android Mobile v0.8.9 user items + <=0.8.8 force-upgrade gate."""

from pathlib import Path
import os
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from android_compile_support import SUFFIX, compile_real_android_sources, resolve_jdk_bin

ROOT = Path(__file__).resolve().parents[2]
MOBILE_SRC = ROOT / "android-mobile/src/main/java/com/pilipala/marcomovie"
JDK = resolve_jdk_bin()

RUNTIME_SHIMS = {
    "android/os/SystemClock.java": (
        "package android.os;\n"
        "public final class SystemClock {\n"
        "    public static long elapsedRealtime() { return System.nanoTime() / 1_000_000L; }\n"
        "    public static long uptimeMillis() { return System.nanoTime() / 1_000_000L; }\n"
        "}\n"
    ),
    "android/util/Log.java": (
        "package android.util;\n"
        "public final class Log {\n"
        "    public static int d(String t, String m) { return 0; }\n"
        "    public static int i(String t, String m) { return 0; }\n"
        "    public static int w(String t, String m) { return 0; }\n"
        "    public static int w(String t, String m, Throwable e) { return 0; }\n"
        "    public static int e(String t, String m) { return 0; }\n"
        "    public static int e(String t, String m, Throwable e) { return 0; }\n"
        "}\n"
    ),
}

with tempfile.TemporaryDirectory(prefix="mobile-v089-twenty-items-") as tmp:
    work_dir = Path(tmp)
    classes_dir = work_dir / "classes"
    runtime_cp = compile_real_android_sources(
        classes_dir=classes_dir,
        work_dir=work_dir,
        test_sources=[ROOT / "android-mobile/tests/MobileV089TwentyItemsChecks.java"],
    )
    shim_src_dir = work_dir / "shim-src"
    shim_cls_dir = work_dir / "shim-classes"
    shim_cls_dir.mkdir(parents=True, exist_ok=True)
    shim_files = []
    for rel, code in RUNTIME_SHIMS.items():
        fp = shim_src_dir / rel
        fp.parent.mkdir(parents=True, exist_ok=True)
        fp.write_text(code, encoding="utf-8")
        shim_files.append(str(fp))
    subprocess.run(
        [
            str(JDK / ("javac" + SUFFIX)),
            "-encoding",
            "UTF-8",
            "-d",
            str(shim_cls_dir),
            *shim_files,
        ],
        cwd=ROOT,
        check=True,
    )
    full_cp = [str(shim_cls_dir), *(str(p) for p in runtime_cp)]
    subprocess.run(
        [
            str(JDK / ("java" + SUFFIX)),
            "-Djava.awt.headless=true",
            "-Dfile.encoding=UTF-8",
            "-cp",
            os.pathsep.join(full_cp),
            "com.pilipala.marcomovie.MobileV089TwentyItemsChecks",
            str(MOBILE_SRC),
        ],
        cwd=ROOT,
        check=True,
    )
