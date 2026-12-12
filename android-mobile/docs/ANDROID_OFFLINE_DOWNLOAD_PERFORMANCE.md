# Android 移动端离线缓存：性能验证

同一台共享 Linux 主机、Zulu OpenJDK 17.0.17、`-Xmx192m -XX:ActiveProcessorCount=2`、本机回环 HTTP 与临时目录（实测为 tmpfs）。使用同一个有固定随机种子的 HLS 样本：24 个 4 MiB 分片，共 96 MiB；两版均使用 3 个分片下载工人。每个 JVM 先预热 1 次，再测 5 次，从入队计时到状态变为 `DONE`（含合并落盘），SHA-256 校验在计时之外，所有输出一致。交错运行 3 组，每版取 15 次耗时的中位数；吞吐 = `96 × 10⁹ / 中位耗时(ns)` MiB/s。

基线：`39ab7538c80d69b34f86c90df4ad7c741d70806a`；改版：`2c087248dd68ff308ade78ddd556a7d5740131cc`。

| 批次（每版各 15 次） | 基线 MiB/s | 改版 MiB/s | 吞吐比 |
| --- | ---: | ---: | ---: |
| 初测 | 303.1 | 366.7 | 1.21× |
| 独立工作树复测 1 | 338.3 | 298.1 | 0.88× |
| 独立工作树复测 2 | 351.3 | 428.3 | 1.22× |
| 独立工作树复测 3 | 304.3 | 382.5 | 1.26× |
| 复测 4（开启 GC 日志） | 353.5 | 519.5 | 1.47× |

结果有波动，未证实稳定提速，也不代表真机、真实网络、直链或特定服务的速度。**没有验证「100 倍提速」。** 没有提高并发或绕过源站限速。常规上限仍为同时 2 个任务、每 HLS 任务 3 个工人、单分片 64 MiB；流式分片使用固定缓冲，分片待处理窗口有界。直链只在强 ETag、最终下载 URL、HTTP 206 和精确 Content-Range 一致时追加；否则按完整响应重新下载。已有文件不会因剧集收纳而被移动。

开启 GC 日志的独立批次中，每版各 3 个 JVM（每个含预热和 5 次测量），峰值 RSS 的中位数从 **214.9 MiB 降至 126.2 MiB**，年轻代 GC 次数的中位数从 **104 次降至 3 次**。这验证了夹具下的主机内存开销下降，不等于 Android 真机可获得相同幅度。

## 本地复测

在仓库根目录使用 Bash 和 JDK 17（设置 `JAVA_HOME` 或 `MARCOMOVIE_JDK`）。只访问回环地址；临时工作树和夹具由脚本清理。可选 `export MM_DOWNLOAD_PROFILE=1`（Linux），另测每组 JVM 的峰值 RSS 和年轻代 GC 次数；这是主机进程指标，不是 Android 真机内存。编译基线与新版时使用同一份夹具，仅跳过基线不具备的新回归断言。要单独验证新版断点、鉴权与 HLS 边界，用 `python -X utf8 android-mobile/tests/run_download_security_checks.py`。

```bash
python -X utf8 - <<'PY'
import json, os, re, statistics, subprocess, tempfile
from pathlib import Path

base, new = "39ab7538c80d69b34f86c90df4ad7c741d70806a", "2c087248dd68ff308ade78ddd556a7d5740131cc"
test = "android-mobile/tests/"
runner = test + "run_download_security_checks.py"
probe = test + "DownloadTransferChecks.java"
jdk = Path(os.environ.get("MARCOMOVIE_JDK") or os.environ["JAVA_HOME"]).resolve()
env = dict(os.environ, MARCOMOVIE_JDK=str(jdk))
profile = env.get("MM_DOWNLOAD_PROFILE") == "1"
for key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
    env.pop(key, None)

def git_show(ref, path):
    return subprocess.check_output(["git", "show", f"{ref}:{path}"], text=True, encoding="utf-8")

with tempfile.TemporaryDirectory(prefix="mm-download-bench-") as tmp:
    worktrees = {}
    samples = {base: [], new: []}
    try:
        for ref in (base, new):
            tree = Path(tmp) / ref[:7]
            subprocess.run(["git", "worktree", "add", "--detach", tree, ref], check=True)
            worktrees[ref] = tree
            build = git_show(new, runner).split("with tempfile.TemporaryDirectory(", 1)[0]
            (tree / runner).write_text(build, encoding="utf-8")
            fixture = git_show(new, probe).replace(
                "if (args.length > 1) benchmark(server);",
                "if (args.length > 1) { benchmark(server); return; }",
            )
            (tree / probe).write_text(fixture, encoding="utf-8")
            subprocess.run(["python", "-X", "utf8", runner], cwd=tree, env=env, check=True)
        for ref in (base, new, new, base, base, new):
            classes = worktrees[ref] / "android-mobile/build/download-security-check/classes"
            with tempfile.TemporaryDirectory(dir=tmp) as data:
                java = [str(jdk / "bin/java"), "-Xmx192m", "-XX:ActiveProcessorCount=2"]
                gc = Path(data) / "gc"
                if profile:
                    java += [f"-Xlog:gc:file={gc}"]
                cmd = [*java, "-cp", str(classes),
                       "com.pilipala.marcomovie.DownloadTransferChecks", data, "bench"]
                with subprocess.Popen(cmd, env=env, stdout=subprocess.PIPE, text=True) as proc:
                    output = proc.stdout.read()
                    _, status, usage = os.wait4(proc.pid, 0)
                    proc.returncode = os.waitstatus_to_exitcode(status)
                    if proc.returncode != 0:
                        raise subprocess.CalledProcessError(proc.returncode, cmd, output)
                if profile:
                    print(ref[:7], "peak RSS (KiB)", usage.ru_maxrss,
                          "young GC", gc.read_text().count("Pause Young"))
            samples[ref] += json.loads(re.search(r"duration ns: (\[.*?\])", output)[1])
        for ref in (base, new):
            assert len(samples[ref]) == 15
            print(f"{ref[:7]}: {96e9 / statistics.median(samples[ref]):.1f} MiB/s")
        print(f"Ratio: {statistics.median(samples[base]) / statistics.median(samples[new]):.2f}x")
    finally:
        for tree in worktrees.values():
            subprocess.run(["git", "worktree", "remove", "--force", tree], check=True)
PY
```

## 真机验收（待做）

- 在低内存手机和一台平板，用同一自有服务器、同一文件和 Wi-Fi 条件交错测基线与新版。分别记直链、普通 HLS、分轨 HLS 的总耗时、卡顿/失败率、峰值内存和占盘；另用限速或高延迟条件检查行为，不把本地数字写成网络保证。
- 中途暂停、杀进程后重开、切网或遇到存储不足；在源站正确返回、忽略 Range 或更换 ETag 时，验证完成后的 SHA-256、音视频和跳转都正确，未完成文件不当作完成。
- 倒序缓存 `第 10 集 → 第 2 集 → 第 1 集`，另加第 2 季第 1 集、花絮和其他来源的同名剧。确认自动收纳，断网后点击「正序播放」按正确顺序连播；旧缓存仍可播，进度不串剧，失效文件不入播放队列。
