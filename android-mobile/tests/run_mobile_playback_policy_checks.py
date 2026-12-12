"""Build real mobile Java and run offline playback policy checks."""
from pathlib import Path
from tempfile import TemporaryDirectory
import os
import subprocess
from android_compile_support import SUFFIX, compile_real_android_sources, resolve_jdk_bin

if __name__ == "__main__":
    with TemporaryDirectory() as tmp:
        folder = Path(tmp)
        tests = Path(__file__).parent
        cp = compile_real_android_sources(folder / "classes", folder, [
            tests / "MobilePlaybackPolicyChecks.java",
        ])
        subprocess.run([str(resolve_jdk_bin() / ("java" + SUFFIX)), "-cp",
                        os.pathsep.join(map(str, cp)),
                        "com.pilipala.marcomovie.MobilePlaybackPolicyChecks"], check=True)
