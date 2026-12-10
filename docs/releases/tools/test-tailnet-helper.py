#!/usr/bin/env python3
"""Exercise the desktop helper's JSON protocol as a subprocess."""

import json
from pathlib import Path
import subprocess
import sys
import tempfile


def run_helper(executable, directory, requests):
    process = subprocess.run(
        [executable, "-state", str(directory)],
        input="".join(json.dumps(request) + "\n" for request in requests),
        capture_output=True,
        text=True,
        check=True,
        timeout=15,
    )
    return [json.loads(line) for line in process.stdout.splitlines()]


def main():
    with tempfile.TemporaryDirectory(prefix="pingly-helper-") as directory:
        executable = str(Path(sys.argv[1]).resolve())
        initial = {"configured": False, "connected": False, "can_invite": False, "enabled": False}
        statuses = run_helper(executable, directory, [
            {"action": "status"},
            {"action": "connect", "code": "invalid-setup-fixture"},
            {"action": "invite"},
            {"action": "pause"},
        ])
        assert len(statuses) == 4
        status, invalid, invite, pause = statuses
        assert all(reply["status"] == initial for reply in statuses)
        assert not status.get("error") and not pause.get("error")
        assert invalid.get("error") and invite.get("error")
        assert all(not reply.get("invite") for reply in statuses)
        assert run_helper(executable, directory, [{"action": "resume"}]) == [{"status": initial}]
    print("Helper reported a fresh state, rejected an invalid code, and restarted disconnected.")


if __name__ == "__main__":
    main()
