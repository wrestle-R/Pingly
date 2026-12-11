#!/usr/bin/env python3
"""Open the packaged app on a disposable Windows or macOS runner."""

import ctypes
from pathlib import Path
import os
import signal
import subprocess
import sys
import tempfile
import time


def windows_window(pid):
    from ctypes import wintypes

    user = ctypes.WinDLL("user32", use_last_error=True)
    callback_type = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    user.EnumWindows.argtypes = [callback_type, wintypes.LPARAM]
    user.IsWindowVisible.argtypes = [wintypes.HWND]
    user.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
    user.GetClientRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
    found = False

    @callback_type
    def inspect(window, _):
        nonlocal found
        owner = wintypes.DWORD()
        user.GetWindowThreadProcessId(window, ctypes.byref(owner))
        if owner.value != pid or not user.IsWindowVisible(window):
            return True
        title = ctypes.create_unicode_buffer(256)
        bounds = wintypes.RECT()
        user.GetWindowTextW(window, title, len(title))
        if (title.value == "Pingly" and user.GetClientRect(window, ctypes.byref(bounds))
                and bounds.right >= 600 and bounds.bottom >= 480):
            found = True
        return True

    user.EnumWindows(inspect, 0)
    return found


MAC_PROBE = """
import AppKit
import CoreGraphics
let pid = pid_t(CommandLine.arguments[1])!
let deadline = Date().addingTimeInterval(30)
while Date() < deadline {
    let windows = CGWindowListCopyWindowInfo(.optionOnScreenOnly, kCGNullWindowID) as? [[String: Any]] ?? []
    if windows.contains(where: { window in
        guard (window[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value == pid,
              (window[kCGWindowLayer as String] as? NSNumber)?.intValue == 0,
              let bounds = window[kCGWindowBounds as String] as? [String: NSNumber] else { return false }
        return (bounds["Width"]?.doubleValue ?? 0) >= 600 && (bounds["Height"]?.doubleValue ?? 0) >= 480
    }) { exit(0) }
    Thread.sleep(forTimeInterval: 0.2)
}
exit(1)
"""


def main():
    if sys.platform not in {"darwin", "win32"}:
        raise SystemExit("Run this check on a Windows or macOS desktop runner.")
    binary = Path(sys.argv[1]).resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="pingly-window-") as directory:
        # This job runs on a disposable host, with no owner pairing or account data.
        with subprocess.Popen([str(binary)], start_new_session=True,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as app:
            try:
                if sys.platform == "win32":
                    deadline = time.monotonic() + 30
                    while not windows_window(app.pid):
                        if app.poll() is not None:
                            raise RuntimeError(f"The installed app exited with status {app.returncode} before opening its window.")
                        if time.monotonic() >= deadline:
                            raise RuntimeError("The installed app did not open a visible Pingly window.")
                        time.sleep(0.2)
                else:
                    source = Path(directory) / "window.swift"
                    source.write_text(MAC_PROBE)
                    result = subprocess.run(["/usr/bin/swift", str(source), str(app.pid)],
                                            capture_output=True, text=True, timeout=60)
                    if result.returncode:
                        raise RuntimeError(f"The installed app did not open a visible Mac window, probe status {result.returncode}.\n{result.stderr[-2048:]}")
                time.sleep(2)
                if app.poll() is not None:
                    raise RuntimeError(f"The installed app exited with status {app.returncode} after opening its window.")
            finally:
                if sys.platform == "win32":
                    try:
                        subprocess.run(["taskkill", "/PID", str(app.pid), "/T", "/F"],
                                       capture_output=True, timeout=10)
                    except (OSError, subprocess.TimeoutExpired):
                        app.kill()
                else:
                    try:
                        os.killpg(app.pid, signal.SIGTERM)
                    except ProcessLookupError:
                        pass
                try:
                    app.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    app.kill()
                    app.wait(timeout=5)
    print("The packaged app opened a visible window and stayed running.")


if __name__ == "__main__":
    main()
