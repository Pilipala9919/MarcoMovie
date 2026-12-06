#!/usr/bin/env python3
"""Package the Flutter Linux release as an Arch package and an AppImage.

The script builds (or reuses) ``flutter/build/linux/x64/release/bundle`` and
stages a self-contained tree that keeps the engine binary, ``data/`` and
``lib/`` together.  Arch packaging needs ``makepkg`` (from pacman), AppImage
packaging needs ``appimagetool`` (``APPIMAGETOOL`` env var or ``--appimagetool``).
"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import tarfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
INSTALLER_DIR = ROOT / "flutter" / "installer" / "linux"
DEFAULT_ICON = ROOT / "docs" / "images" / "app-icon-512.png"


def run(cmd: list[object], *, cwd: Path | None = None, env: dict | None = None) -> None:
    printable = " ".join(str(part) for part in cmd)
    print(f"+ {printable}", flush=True)
    subprocess.run([str(part) for part in cmd], cwd=cwd, env=env, check=True)


def desktop_version(flutter_dir: Path) -> tuple[str, str]:
    data = json.loads((flutter_dir / "edition-versions.json").read_text(encoding="utf-8"))
    desktop = data.get("linux") or data.get("windows") or {}
    version = str(desktop.get("versionName") or "")
    build = str(desktop.get("buildNumber") or "")
    if not version or not build:
        raise SystemExit(
            "No desktop versionName/buildNumber found in "
            f"{flutter_dir / 'edition-versions.json'}; pass --version/--build-number."
        )
    return version, build


def reset(path: Path) -> Path:
    if path.exists():
        shutil.rmtree(path)
    path.mkdir(parents=True)
    return path


def make_tarball(source: Path, arcname: str, destination: Path) -> None:
    def normalize(info: tarfile.TarInfo) -> tarfile.TarInfo:
        info.uid = info.gid = 0
        info.uname = info.gname = "root"
        return info

    with tarfile.open(destination, "w:gz") as archive:
        archive.add(source, arcname=arcname, filter=normalize)


def stage_app_tree(bundle: Path, stage: Path, launcher: Path, icon: Path) -> None:
    shutil.copytree(bundle, stage / "bundle", symlinks=True)
    shutil.copy2(launcher, stage / "marco-movie")
    (stage / "marco-movie").chmod(0o755)
    shutil.copy2(INSTALLER_DIR / "marco-movie.desktop", stage / "marco-movie.desktop")
    shutil.copy2(icon, stage / "marco-movie.png")


def build_appimage(
    bundle: Path,
    launcher: Path,
    icon: Path,
    work_dir: Path,
    out_dir: Path,
    version: str,
    appimagetool: str,
    runtime_file: Path | None = None,
) -> Path:
    appdir = reset(work_dir / "AppDir")
    shutil.copytree(bundle, appdir / "usr" / "lib" / "marco-movie", symlinks=True)

    app_run = appdir / "AppRun"
    shutil.copy2(launcher, app_run)
    app_run.chmod(0o755)

    applications = appdir / "usr" / "share" / "applications"
    applications.mkdir(parents=True, exist_ok=True)
    shutil.copy2(INSTALLER_DIR / "marco-movie.desktop", appdir / "marco-movie.desktop")
    shutil.copy2(INSTALLER_DIR / "marco-movie.desktop", applications / "marco-movie.desktop")

    icon_dir = appdir / "usr" / "share" / "icons" / "hicolor" / "512x512" / "apps"
    icon_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(icon, appdir / "marco-movie.png")
    shutil.copy2(icon, icon_dir / "marco-movie.png")

    out_path = out_dir / f"MarcoMovie-{version}-x86_64.AppImage"
    if out_path.exists():
        out_path.unlink()
    env = os.environ.copy()
    env["ARCH"] = "x86_64"
    command = [appimagetool, "--no-appstream"]
    if runtime_file is not None:
        command += ["--runtime-file", runtime_file]
    command += [appdir, out_path]
    run(command, env=env)
    return out_path


def nfpm_config(stage: Path, version: str) -> str:
    """Shared nfpm config; per-packager dependency names live in overrides."""
    return f"""name: marco-movie
arch: amd64
platform: linux
version: "{version}"
release: "1"
section: video
priority: optional
maintainer: Marco Movie maintainers
vendor: Marco Movie
homepage: https://github.com/Pilipala9919/MarcoMovie
license: GPL-3.0-only
description: |
  Marco Movie cross-platform media player.
contents:
  - src: {stage / "bundle"}/
    dst: /opt/marco-movie
    type: tree
  - src: {stage / "marco-movie"}
    dst: /usr/bin/marco-movie
    file_info:
      mode: 0755
  - src: {stage / "marco-movie.desktop"}
    dst: /usr/share/applications/marco-movie.desktop
  - src: {stage / "marco-movie.png"}
    dst: /usr/share/icons/hicolor/512x512/apps/marco-movie.png
overrides:
  deb:
    depends:
      - libgtk-3-0
      - libmpv2 | libmpv1
      - libsecret-1-0
  rpm:
    depends:
      - gtk3
      - mpv-libs
      - libsecret
  archlinux:
    depends:
      - gtk3
      - mpv
      - libsecret
"""


def build_nfpm_package(
    stage: Path,
    work_dir: Path,
    out_dir: Path,
    version: str,
    nfpm: str,
    packager: str,
    target_name: str,
) -> Path:
    config_path = work_dir / f"nfpm-{packager}.yaml"
    config_path.write_text(nfpm_config(stage, version), encoding="utf-8")
    out_path = out_dir / target_name
    if out_path.exists():
        out_path.unlink()
    run(
        [
            nfpm,
            "package",
            "--config",
            config_path,
            "--packager",
            packager,
            "--target",
            out_path,
        ]
    )
    return out_path


def build_arch_package(
    stage: Path,
    work_dir: Path,
    out_dir: Path,
    version: str,
    tarball: Path,
    backend: str = "makepkg",
    nfpm: str = "nfpm",
) -> Path:
    if backend == "nfpm":
        return build_nfpm_package(
            stage,
            work_dir,
            out_dir,
            version,
            nfpm,
            "archlinux",
            f"marco-movie-{version}-1-x86_64.pkg.tar.zst",
        )
    arch_dir = reset(work_dir / "arch")
    shutil.copy2(tarball, arch_dir / tarball.name)
    pkgbuild = (INSTALLER_DIR / "PKGBUILD").read_text(encoding="utf-8")
    (arch_dir / "PKGBUILD").write_text(
        pkgbuild.replace("@PKGVER@", version), encoding="utf-8"
    )
    env = os.environ.copy()
    env["PKGDEST"] = str(out_dir)
    run(["makepkg", "--force", "--nodeps", "--noconfirm"], cwd=arch_dir, env=env)

    packages = sorted(out_dir.glob(f"marco-movie-{version}-*.pkg.tar.*"))
    if not packages:
        raise SystemExit("makepkg finished but no package was produced")
    return packages[-1]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--flutter", default=os.environ.get("FLUTTER", "flutter"))
    parser.add_argument("--flutter-dir", type=Path, default=ROOT / "flutter")
    parser.add_argument("--out", type=Path, default=ROOT / "dist" / "linux")
    parser.add_argument("--appimagetool", default=os.environ.get("APPIMAGETOOL", "appimagetool"))
    parser.add_argument("--nfpm", default=os.environ.get("NFPM", "nfpm"))
    parser.add_argument(
        "--runtime-file",
        type=Path,
        default=Path(os.environ["APPIMAGE_RUNTIME_FILE"]) if os.environ.get("APPIMAGE_RUNTIME_FILE") else None,
        help="pre-downloaded type2 runtime, avoids appimagetool's GitHub fetch",
    )
    parser.add_argument("--version", help="override versionName")
    parser.add_argument("--build-number", help="override buildNumber")
    parser.add_argument("--icon", type=Path, default=DEFAULT_ICON)
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--skip-appimage", action="store_true")
    parser.add_argument("--skip-arch", action="store_true")
    parser.add_argument("--skip-deb", action="store_true")
    parser.add_argument("--skip-rpm", action="store_true")
    parser.add_argument(
        "--skip-catpaw",
        action="store_true",
        help="do not bundle the pinned Node runtime for CatPaw",
    )
    parser.add_argument(
        "--skip-python",
        action="store_true",
        help="do not bundle the pinned CPython runtime for Python sources",
    )
    parser.add_argument(
        "--arch-backend",
        choices=("makepkg", "nfpm"),
        default="makepkg",
        help="build the Arch package with the local PKGBUILD or with nfpm",
    )
    args = parser.parse_args()

    flutter_dir = args.flutter_dir.resolve()
    out_dir = args.out.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    work_dir = out_dir / "work"

    version, build_number = desktop_version(flutter_dir)
    version = args.version or version
    build_number = args.build_number or build_number

    launcher = INSTALLER_DIR / "marco-movie-launcher.sh"
    icon = args.icon.resolve()
    for required in (launcher, icon, INSTALLER_DIR / "PKGBUILD",
                     INSTALLER_DIR / "marco-movie.desktop"):
        if not required.is_file():
            raise SystemExit(f"missing packaging input: {required}")

    if not args.skip_build:
        run([sys.executable, "-X", "utf8", "prepare_platform.py"], cwd=flutter_dir)
        run(
            [
                args.flutter,
                "build",
                "linux",
                "--release",
                f"--build-name={version}",
                f"--build-number={build_number}",
            ],
            cwd=flutter_dir,
        )

    bundle = flutter_dir / "build" / "linux" / "x64" / "release" / "bundle"
    if not (bundle / "marco_movie").is_file():
        raise SystemExit(f"Linux release bundle not found: {bundle}")

    # CatPaw sources need a Node runtime beside the engine; Flutter's asset
    # bundling does not carry it.
    if not args.skip_catpaw:
        run(
            [
                sys.executable,
                "-X",
                "utf8",
                ROOT / "scripts" / "prepare_catpaw_runtime.py",
                "--platform",
                "linux",
                "--destination",
                bundle / "data" / "node",
            ],
            cwd=ROOT,
        )

    # Python sources need a CPython runtime with the same pinned wheels as
    # Windows; Flutter's asset bundling does not carry it either.
    if not args.skip_python:
        run(
            [
                sys.executable,
                "-X",
                "utf8",
                ROOT / "scripts" / "prepare_linux_python_runtime.py",
                "--destination",
                bundle / "data" / "python",
            ],
            cwd=ROOT,
        )

    stage = reset(work_dir / f"marco-movie-{version}")
    stage_app_tree(bundle, stage, launcher, icon)
    tarball = work_dir / f"marco-movie-{version}.tar.gz"
    make_tarball(stage, f"marco-movie-{version}", tarball)

    produced: list[Path] = []
    if not args.skip_deb:
        produced.append(
            build_nfpm_package(
                stage,
                work_dir,
                out_dir,
                version,
                args.nfpm,
                "deb",
                f"marco-movie_{version}-1_amd64.deb",
            )
        )
    if not args.skip_rpm:
        produced.append(
            build_nfpm_package(
                stage,
                work_dir,
                out_dir,
                version,
                args.nfpm,
                "rpm",
                f"marco-movie-{version}-1.x86_64.rpm",
            )
        )
    if not args.skip_arch:
        produced.append(
            build_arch_package(
                stage,
                work_dir,
                out_dir,
                version,
                tarball,
                args.arch_backend,
                args.nfpm,
            )
        )
    if not args.skip_appimage:
        produced.append(
            build_appimage(
                bundle,
                launcher,
                icon,
                work_dir,
                out_dir,
                version,
                args.appimagetool,
                args.runtime_file,
            )
        )

    print("\nBuilt:")
    for artifact in produced:
        print(f"  {artifact}")


if __name__ == "__main__":
    main()
