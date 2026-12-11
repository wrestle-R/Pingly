#!/usr/bin/env python3
"""Boot an isolated CI emulator, run the interop test, then stop it."""

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--daemon", type=Path, required=True)
    parser.add_argument("--fixture", type=Path, required=True)
    parser.add_argument("--apk-directory", type=Path, required=True)
    parser.add_argument("--ui-driver", type=Path)
    parser.add_argument("--api", type=int, choices=[28, 35], default=35)
    args = parser.parse_args()
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"])
    windows = os.name == "nt"
    extension = ".exe" if windows else ""
    adb = sdk / "platform-tools" / ("adb" + extension)
    emulator = sdk / "emulator" / ("emulator" + extension)
    manager = shutil.which("sdkmanager.bat" if windows else "sdkmanager")
    avds = shutil.which("avdmanager.bat" if windows else "avdmanager")
    if not manager or not avds:
        raise RuntimeError("The runner did not install the Android command line tools")
    # Pingly does not require Play services. AOSP avoids unrelated Google
    # startup work competing with UiAutomator on the hosted Intel Mac.
    image = f"system-images;android-{args.api};default;x86_64"
    subprocess.run([manager, "emulator", "platform-tools", image], input=b"y\n" * 100, check=True, timeout=900)
    subprocess.run([avds, "create", "avd", "--force", "--name", "PinglyInterop", "--package", image, "--device", "pixel_2"],
                   input=b"no\n", check=True, timeout=120)
    avd_home = Path(os.environ.get("ANDROID_AVD_HOME") or (Path.home() / ".android" / "avd"))
    configuration = avd_home / "PinglyInterop.avd" / "config.ini"
    lines = [line for line in configuration.read_text().splitlines()
             if line.partition("=")[0].strip() not in {"hw.lcd.width", "hw.lcd.height", "hw.lcd.density"}]
    configuration.write_text("\n".join(lines) + "\nhw.lcd.width=480\nhw.lcd.height=800\nhw.lcd.density=160\n")
    acceleration = subprocess.run([str(emulator), "-accel-check"], capture_output=True, timeout=30)
    mode = "on" if acceleration.returncode == 0 else "off"
    print(f"Runner emulator VM acceleration: {mode}", flush=True)
    env = dict(os.environ, ANDROID_SERIAL="emulator-5554")
    env["PATH"] = str(adb.parent) + os.pathsep + env["PATH"]
    log = Path(os.environ["RUNNER_TEMP"]) / "pingly-emulator.log"
    with log.open("wb") as output, subprocess.Popen([
        str(emulator), "-avd", "PinglyInterop", "-skin", "480x800", "-no-window", "-gpu", "swiftshader", "-accel", mode,
        "-noaudio", "-no-boot-anim", "-no-snapshot", "-camera-back", "none", "-memory", "4096", "-cores", "2",
        "-feature", "-Vulkan",
    ], stdout=output, stderr=output, env=env) as device:
        try:
            deadline = time.monotonic() + 900
            while time.monotonic() < deadline:
                if device.poll() is not None:
                    raise RuntimeError(f"The runner emulator exited with status {device.returncode}. See pingly-emulator.log.")
                try:
                    result = subprocess.run([str(adb), "shell", "getprop", "sys.boot_completed"],
                                            env=env, capture_output=True, text=True, timeout=10)
                    if result.returncode == 0 and result.stdout.strip() == "1":
                        break
                except subprocess.TimeoutExpired:
                    pass
                time.sleep(2)
            else:
                raise RuntimeError("The runner emulator did not boot within 15 minutes")
            subprocess.run([str(adb), "shell", "wm", "dismiss-keyguard"], env=env, check=True, timeout=20)
            for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
                subprocess.run([str(adb), "shell", "settings", "put", "global", key, "0"], env=env, check=True, timeout=20)
            try:
                command = [sys.executable, str(Path(__file__).with_name("test-android-native.py")),
                           "--daemon", str(args.daemon), "--fixture", str(args.fixture),
                           "--apk-directory", str(args.apk_directory)]
                if args.ui_driver:
                    command += ["--ui-driver", str(args.ui_driver)]
                subprocess.run(command, env=env, check=True, timeout=720)
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
                crash = subprocess.run([str(adb), "logcat", "-d", "-s", "AndroidRuntime:E", "ActivityManager:E"],
                                       env=env, capture_output=True, timeout=20)
                (log.parent / "pingly-android-crash.log").write_bytes(crash.stdout[-32768:])
                raise
        finally:
            try:
                subprocess.run([str(adb), "emu", "kill"], env=env, capture_output=True, timeout=15)
            except (OSError, subprocess.TimeoutExpired):
                pass
            try:
                device.wait(timeout=15)
            except subprocess.TimeoutExpired:
                device.kill()
                device.wait(timeout=10)


if __name__ == "__main__":
    main()
