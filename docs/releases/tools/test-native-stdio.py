#!/usr/bin/env python3
"""Exercise the installed Qt service executable and its private request pipe."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def launch(binary, env, requests):
    process = subprocess.run(
        [binary, "--pingly-stdio"],
        input=b"".join(json.dumps(request).encode() + b"\n" for request in requests),
        env=env,
        capture_output=True,
        timeout=20,
    )
    if process.returncode != 0:
        raise RuntimeError(f"Native daemon exited with status {process.returncode}")
    return [json.loads(line) for line in process.stdout.splitlines()]


def main():
    binary = Path(sys.argv[1]).resolve(strict=True)
    with tempfile.TemporaryDirectory() as isolated:
        root = Path(isolated)
        env = dict(
            os.environ,
            HOME=isolated,
            XDG_CONFIG_HOME=str(root / "config"),
            XDG_DATA_HOME=str(root / "data"),
            DBUS_SESSION_BUS_ADDRESS=f"unix:path={root / 'missing-bus'}",
        )
        if sys.platform == "win32":
            env.update(USERPROFILE=isolated, APPDATA=isolated, LOCALAPPDATA=isolated)
        count, peers, identity, approval, drained = launch(
            binary,
            env,
            [
                {"action": "paired_count"},
                {"action": "peers"},
                {"action": "identity"},
                {"action": "pairing", "operation": "accept", "id": "missing"},
                {"action": "take", "id": "missing"},
            ],
        )
        assert count == {"result": 0}
        assert peers == {"result": []}
        assert approval == drained == {"error": "Device is no longer available"}
        data = identity["result"]
        assert 0 < data["port"] < 65536 and 0 < data["trusted_port"] < 65536
        assert data["port"] != data["trusted_port"]
        assert int(data["fingerprint"], 16) and len(data["fingerprint"]) == 64
        assert data["device_id"] and data["protocol"] >= 7
        (resumed,) = launch(binary, env, [{"action": "identity"}])
        assert resumed["result"]["device_id"] == data["device_id"]
        assert resumed["result"]["fingerprint"] == data["fingerprint"]
    print("Native service handled requests without D-Bus, rejected an unknown peer and retained its identity across restarts.")


if __name__ == "__main__":
    main()
