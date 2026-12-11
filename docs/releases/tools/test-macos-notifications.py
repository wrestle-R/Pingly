#!/usr/bin/env python3
"""Approve Pingly's synthetic notification test through the normal Mac prompt."""

from pathlib import Path
import subprocess
import sys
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


def main():
    binary = Path(sys.argv[1]).resolve(strict=True)
    last_error = ""
    with subprocess.Popen([str(binary), "--probe-notification-delivery"],
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as probe:
        try:
            deadline = time.monotonic() + 60
            while probe.poll() is None and time.monotonic() < deadline:
                try:
                    result = subprocess.run(["/usr/bin/osascript", "-e", ALLOW],
                                            capture_output=True, text=True, timeout=5)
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


if __name__ == "__main__":
    main()
