#!/usr/bin/env python3
"""Mount the intended QA image, retrying one transient DiskImages error."""

from pathlib import Path
import plistlib
import subprocess
import sys
import time


def mounted(image, destination):
    info = subprocess.run(["hdiutil", "info", "-plist"], check=True, capture_output=True, timeout=20)
    for item in plistlib.loads(info.stdout).get("images", []):
        for entity in item.get("system-entities", []):
            location = entity.get("mount-point")
            if location and Path(location).resolve() == destination:
                if Path(item.get("image-path", "")).resolve() != image:
                    raise RuntimeError("The QA mount point belongs to another disk image.")
                return True
    return False


def main():
    image = Path(sys.argv[1]).resolve(strict=True)
    destination = Path(sys.argv[2]).resolve()
    if mounted(image, destination):
        return
    for attempt in range(2):
        result = subprocess.run(["hdiutil", "attach", str(image), "-nobrowse", "-readonly", "-mountpoint", str(destination)],
                                capture_output=True, text=True, timeout=45)
        if mounted(image, destination):
            print("The expected QA image is mounted.")
            return
        transient = "Resource temporarily unavailable" in result.stderr
        if result.returncode == 0 or not transient or attempt:
            raise RuntimeError("Could not mount the QA disk image: " + result.stderr.strip())
        print("DiskImages is temporarily busy; retrying the same mount once.", flush=True)
        time.sleep(5)


if __name__ == "__main__":
    main()
