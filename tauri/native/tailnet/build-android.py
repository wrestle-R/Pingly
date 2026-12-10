#!/usr/bin/env python3
"""Build the pinned Go Android library for Pingly's Gradle project."""

import argparse
import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parent
NDK_VERSION = "27.1.12297006"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--target", default="android")
    parser.add_argument("--emulator-fixture", action="store_true")
    args = parser.parse_args()

    ndk = args.sdk.resolve() / "ndk" / NDK_VERSION
    if not ndk.is_dir():
        parser.error(f"install Android NDK {NDK_VERSION} into the selected SDK")
    output = args.output.resolve()
    tools = output.parent / "tools"
    tools.mkdir(parents=True, exist_ok=True)
    gobind = tools / ("gobind.exe" if os.name == "nt" else "gobind")
    subprocess.run(["go", "build", "-mod=readonly", "-trimpath", "-o", str(gobind), "golang.org/x/mobile/cmd/gobind"], cwd=ROOT, check=True)
    env = os.environ.copy()
    env["PATH"] = str(tools) + os.pathsep + env["PATH"]
    env["ANDROID_HOME"] = str(args.sdk.resolve())
    env["ANDROID_NDK_HOME"] = str(ndk)
    env["CGO_LDFLAGS"] = "-Wl,-z,max-page-size=16384"
    linker_flags = "-s -w"
    if args.emulator_fixture:
        linker_flags += " -X github.com/wrestle-R/Pingly/tailnet/node.controlURL=http://127.0.0.1:39444"
    subprocess.run(
        ["go", "tool", "gomobile", "bind", "-target=" + args.target, "-androidapi=23", "-tags=ts_omit_logtail",
         "-trimpath", "-ldflags=" + linker_flags, "-javapkg=org.kde.kdeconnect.tailnet", "-o", str(output), "./mobile"],
        cwd=ROOT, env=env, check=True,
    )


if __name__ == "__main__":
    main()
