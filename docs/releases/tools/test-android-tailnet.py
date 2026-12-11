#!/usr/bin/env python3
"""Check fresh in-app setup using the APK built by the validation job."""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET


PACKAGE = "io.github.wrestle_r.pingora.debug"
ACTIVITY = "org.kde.kdeconnect.ui.MainActivity"
DUMP = "/sdcard/pingly-qa-window.xml"
CONNECTED = "Pingly has joined your tailnet. Enter a pairing invite to find a new computer."


def adb(*args, timeout=30):
    return subprocess.run(
        ["adb", *args], capture_output=True, text=True, check=True, timeout=timeout,
    ).stdout


def nodes():
    for _ in range(3):
        dump = adb("shell", "uiautomator", "dump", DUMP)
        if "dumped to" in dump:
            try:
                return list(ET.fromstring(adb("exec-out", "cat", DUMP)).iter("node"))
            except ET.ParseError:
                # A cold hosted emulator can return an incomplete first dump.
                # Retry the snapshot without logging private field contents.
                pass
        time.sleep(.5)
    raise RuntimeError("The emulator did not return valid UI XML after three snapshots")


def find_node(*, text=None, widget=None, permission_button=False):
    for _ in range(12):
        for node in nodes():
            if permission_button:
                if node.get("resource-id", "").endswith(":id/permission_allow_button"):
                    return node
                continue
            if node.get("package") != PACKAGE:
                continue
            if text is not None and node.get("text", "").casefold() != text.casefold():
                continue
            if widget is None or node.get("class") == widget:
                return node
        time.sleep(0.5)
    raise RuntimeError(f"Pingly did not show {text or widget or 'the permission prompt'}")


def tap(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.attrib["bounds"]))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def start():
    launch = adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/{ACTIVITY}")
    if "Status: ok" in launch:
        return
    if "Status: timeout" in launch:
        # Activity Manager's wait can expire on a cold hosted emulator before
        # the first frame. Require real Pingly UI instead of treating it as a crash.
        find_node()
        return
    raise RuntimeError("Pingly did not launch: " + launch.strip())


def submit_code(code, ui_driver=None):
    tap(find_node(text="Tailscale setup"))
    tap(find_node(widget="android.widget.EditText"))
    try:
        if ui_driver:
            adb("install", "-t", "-r", str(ui_driver), timeout=180)
            result = adb("shell", "am", "instrument", "-w", "-r", "-e", "setupCode", code,
                         "io.github.wrestle_r.pingly.qa/.InputInstrumentation", timeout=60)
            if "status=ok" not in result or "INSTRUMENTATION_CODE: -1" not in result:
                raise RuntimeError("The CI input driver could not set the Pingly setup field")
        else:
            for start in range(0, len(code), 96):
                adb("shell", "input", "text", code[start:start + 96])
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
        raise RuntimeError("The emulator could not enter the synthetic setup code") from None
    typed = find_node(widget="android.widget.EditText").get("text", "")
    if typed != code and (len(typed) != len(code) or set(typed) != {"•"}):
        raise RuntimeError(f"The Android setup field did not receive the complete code, expected {len(code)} characters and observed {len(typed)}")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap(find_node(text="Connect", widget="android.widget.Button"))


def verify_invalid_code(apk):
    adb("install", str(apk))
    start()
    tap(find_node(text="Enable notifications"))
    tap(find_node(permission_button=True))
    for _ in range(12):
        dump = adb("shell", "dumpsys", "notification")
        if re.search(rf"NotificationRecord\([^\n]*\bpkg={re.escape(PACKAGE)}\s+[^\n]*\bid=1\s", dump):
            break
        time.sleep(0.5)
    else:
        raise RuntimeError("Granting notification permission did not show the connection indicator")
    print("Granting notification permission showed the connection indicator without relaunching Pingly.")
    submit_code("invalid-pingly-qa-code")
    find_node(text="Could not connect. Try again, or ask for a new setup code.")
    print("Fresh APK opened Pingly's Tailscale setup and rejected an invalid code inside Pingly.")


def verify_enrollment(apk, fixture):
    adb("install", "-r", "-g", str(apk))
    with tempfile.TemporaryDirectory(prefix="pingly-android-fixture-") as directory:
        env = {**os.environ, "PINGLY_ANDROID_FIXTURE_DIR": directory}
        ready = Path(directory) / "ready.json"
        with subprocess.Popen(
            [str(fixture.resolve()), "-test.run=^TestAndroidEnrollmentFixture$", "-test.timeout=4m"],
            env=env, stdin=subprocess.PIPE,
        ) as control:
            ports = []
            try:
                deadline = time.monotonic() + 15
                while not ready.is_file():
                    if control.poll() is not None or time.monotonic() >= deadline:
                        raise RuntimeError("The isolated Tailscale and enrollment fixture did not start")
                    time.sleep(0.25)
                config = json.loads(ready.read_text())
                for port in config["ports"]:
                    adb("reverse", f"tcp:{port}", f"tcp:{port}")
                    ports.append(port)
                start()
                submit_code(config["code"])
                find_node(text=CONNECTED)
                adb("shell", "am", "force-stop", PACKAGE)
                start()
                tap(find_node(text="Tailscale setup"))
                find_node(text=CONNECTED)
                control.communicate(b"1", timeout=15)
                if control.returncode:
                    raise RuntimeError("The fixture did not observe exactly one enrollment")
            finally:
                if control.poll() is None:
                    try:
                        control.communicate(b"0", timeout=5)
                    except subprocess.TimeoutExpired:
                        control.terminate()
                for port in ports:
                    adb("reverse", "--remove", f"tcp:{port}")
    print("Pingly enrolled and reconnected after a process restart, using only one auth key.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk_directory", type=Path)
    parser.add_argument("--fixture-apk-directory", type=Path)
    parser.add_argument("--fixture", type=Path)
    args = parser.parse_args()
    if bool(args.fixture_apk_directory) != bool(args.fixture):
        parser.error("the fixture binary and its APK directory must be provided together")
    if "package:com.tailscale.ipn" in adb("shell", "pm", "list", "packages", "com.tailscale.ipn").splitlines():
        raise RuntimeError("Expected an emulator without the Tailscale client")
    apk, = args.apk_directory.rglob("*.apk")
    verify_invalid_code(apk)
    if args.fixture:
        fixture_apk, = args.fixture_apk_directory.rglob("*.apk")
        verify_enrollment(fixture_apk, args.fixture)


if __name__ == "__main__":
    main()
