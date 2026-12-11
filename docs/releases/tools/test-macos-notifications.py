#!/usr/bin/env python3
"""Approve Pingly's synthetic notification test through the normal Mac prompt."""

from pathlib import Path
import importlib.util
import os
import signal
import subprocess
import sys
import tempfile
import time


ALLOW = '''
tell application "System Events"
  repeat with processName in {"UserNotificationCenter", "UserNotificationCenterAgent", "NotificationCenter", "CoreServicesUIAgent", "Pingly", "pingora-desktop"}
    if exists application process (processName as text) then
      tell application process (processName as text)
        repeat with candidate in windows
          try
            set elements to entire contents of candidate
            set pinglyPrompt to false
            repeat with element in elements
              if role of element is "AXStaticText" then
                if (value of element as text) contains "Pingly" then set pinglyPrompt to true
              end if
            end repeat
            if pinglyPrompt then
              repeat with element in elements
                if role of element is "AXButton" and name of element is "Allow" then
                  click element
                  return "Allowed the Pingly notification prompt"
                end if
              end repeat
            end if
          end try
        end repeat
      end tell
    end if
  end repeat
end tell
'''

ACCESSIBILITY = '''
import AppKit
import ApplicationServices
print("Native accessibility access: \(AXIsProcessTrusted())")
exit(AXIsProcessTrusted() ? 0 : 2)
'''


def probe_delivery(binary):
    last_error = ""
    with subprocess.Popen([str(binary), "--probe-notification-delivery"],
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as probe:
        try:
            deadline = time.monotonic() + 90
            while probe.poll() is None and time.monotonic() < deadline:
                try:
                    result = subprocess.run(["/usr/bin/osascript", "-e", ALLOW],
                                            capture_output=True, text=True, timeout=10)
                    if result.returncode:
                        last_error = result.stderr.strip()
                except subprocess.TimeoutExpired:
                    last_error = "The runner's notification prompt automation did not respond."
                time.sleep(.5)
            if probe.poll() is None:
                probe.kill()
                raise RuntimeError("The Mac notification probe timed out. " + last_error)
            _, errors = probe.communicate(timeout=5)
            if probe.returncode:
                raise RuntimeError("The Mac notification probe failed. " + errors[-2048:])
        finally:
            if probe.poll() is None:
                probe.kill()
                probe.wait(timeout=5)
    print("Pingly's native notification reached Mac Notification Center and was removed.")


def main():
    binary = Path(sys.argv[1]).resolve(strict=True)
    spec = importlib.util.spec_from_file_location("window_probe", Path(__file__).with_name("test-desktop-window.py"))
    window = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(window)
    # Keep a real, foreground Pingly application registered while its second
    # process exercises the same bundle's notification API.
    with tempfile.TemporaryDirectory(prefix="pingly-notification-") as temporary, subprocess.Popen(
        [str(binary)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True,
    ) as gui:
        try:
            subprocess.run([
                "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister",
                "-f", str(binary.parents[2]),
            ], check=True, timeout=20)
            access = Path(temporary) / "accessibility.swift"
            access.write_text(ACCESSIBILITY)
            # Report the runner's automation permission independently of the
            # application's notification permission. Do not change TCC grants.
            subprocess.run(["/usr/bin/swift", str(access)], check=False, timeout=60)
            source = Path(temporary) / "foreground.swift"
            source.write_text(window.MAC_PROBE.replace("{ exit(0) }", "{ NSRunningApplication(processIdentifier: pid)?.activate(options: [.activateIgnoringOtherApps]); exit(0) }"))
            subprocess.run(["/usr/bin/swift", str(source), str(gui.pid)], check=True, timeout=60)
            probe_delivery(binary)
        except Exception as failure:
            destination = Path(os.environ.get("RUNNER_TEMP", temporary))
            subprocess.run(["/usr/sbin/screencapture", "-x", str(destination / "pingly-mac-notification.png")],
                           capture_output=True, timeout=10)
            (destination / "pingly-mac-notification.txt").write_text(str(failure))
            events = subprocess.run([
                "/usr/bin/log", "show", "--last", "3m", "--style", "compact",
                "--predicate", 'process == "usernoted" OR process == "tccd"',
            ], capture_output=True, timeout=20)
            (destination / "pingly-mac-permission.log").write_bytes(events.stdout[-24576:])
            raise
        finally:
            try:
                os.killpg(gui.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                gui.wait(timeout=10)
            except subprocess.TimeoutExpired:
                gui.kill()
                gui.wait(timeout=5)


if __name__ == "__main__":
    main()
