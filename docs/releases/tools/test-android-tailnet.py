#!/usr/bin/env python3
"""Check fresh in-app setup using the APK built by the validation job."""

from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


PACKAGE = "io.github.wrestle_r.pingora.debug"
ACTIVITY = "org.kde.kdeconnect.ui.MainActivity"
DUMP = "/sdcard/pingly-qa-window.xml"


def adb(*args):
    return subprocess.run(
        ["adb", *args], capture_output=True, text=True, check=True, timeout=30,
    ).stdout


def find_node(*, text=None, widget=None):
    for _ in range(12):
        dump = adb("shell", "uiautomator", "dump", DUMP)
        if "dumped to" in dump:
            for node in ET.fromstring(adb("exec-out", "cat", DUMP)).iter("node"):
                if node.get("package") != PACKAGE:
                    continue
                if text is not None and node.get("text", "").casefold() != text.casefold():
                    continue
                if widget is None or node.get("class") == widget:
                    return node
        time.sleep(0.5)
    raise RuntimeError(f"Pingly did not show {text or widget}")


def tap(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.attrib["bounds"]))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def main():
    apk, = Path(sys.argv[1]).rglob("*.apk")
    if adb("shell", "pm", "path", "com.tailscale.ipn").strip():
        raise RuntimeError("Expected an emulator without the Tailscale client")
    adb("install", "-g", str(apk))
    launch = adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/{ACTIVITY}")
    if "Status: ok" not in launch:
        raise RuntimeError("Pingly did not launch")
    tap(find_node(text="Tailscale setup"))
    tap(find_node(widget="android.widget.EditText"))
    adb("shell", "input", "text", "invalid-pingly-qa-code")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap(find_node(text="Connect"))
    find_node(text="Could not connect. Try again, or ask for a new setup code.")
    print("Fresh APK opened Pingly's Tailscale setup and rejected an invalid code inside Pingly.")


if __name__ == "__main__":
    main()
