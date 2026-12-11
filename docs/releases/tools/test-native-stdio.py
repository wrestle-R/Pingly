#!/usr/bin/env python3
"""Exercise the installed Qt service executable and its private request pipe."""

import json
import os
import ssl
from contextlib import closing, contextmanager, suppress
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time

from native_pair_fixture import (
    PEER, expect_unknown_peer_rejected, open_session, packet, peer_context, read_packet,
)


def launch(binary, env, requests):
    process = subprocess.run(
        [binary, "--pingly-stdio", env["PINGLY_QA_STATE"]],
        input=b"".join(json.dumps(request).encode() + b"\n" for request in requests),
        env=env,
        capture_output=True,
        timeout=20,
    )
    if process.returncode != 0:
        raise RuntimeError(f"Native daemon exited with status {process.returncode}")
    return [json.loads(line) for line in process.stdout.splitlines()]


@contextmanager
def running_daemon(binary, env):
    state = Path(env["PINGLY_QA_STATE"])
    with tempfile.TemporaryFile() as diagnostics, subprocess.Popen(
        [binary, "--pingly-stdio", state],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=diagnostics, env=env,
    ) as daemon:
        watchdog = threading.Timer(35, daemon.kill)
        watchdog.start()

        def call(action, **fields):
            daemon.stdin.write(json.dumps(dict(action=action, **fields)).encode() + b"\n")
            daemon.stdin.flush()
            reply = daemon.stdout.readline(1024 * 1024)
            assert reply.endswith(b"\n"), "Daemon did not return a complete reply"
            return json.loads(reply)

        try:
            yield call
        finally:
            watchdog.cancel()
            with suppress(OSError):
                daemon.stdin.close()
            try:
                status = daemon.wait(timeout=5)
            except subprocess.TimeoutExpired:
                daemon.kill()
                daemon.wait(timeout=5)
                raise
            if status:
                size = diagnostics.seek(0, os.SEEK_END)
                diagnostics.seek(max(0, size - 8192))
                log = diagnostics.read(8192).decode(errors="replace").strip()
                raise RuntimeError(f"Native daemon exited with status {status} ({status & 0xffffffff:#010x})\n{log}")


def wait_for(call, field, value):
    for _ in range(30):
        peers = call("peers")["result"]
        peer = next((peer for peer in peers if peer["id"] == PEER), None)
        if peer and peer[field] == value:
            return peer
        time.sleep(0.1)
    raise AssertionError(f"Expected {field} to become {value}")


def verify_pairing(binary, env, directory, identity):
    state = Path(env["PINGLY_QA_STATE"])
    tls = peer_context(directory, state / "certificate.pem")
    with running_daemon(binary, env) as call:
        active = call("identity")["result"]
        assert active["device_id"] == identity["device_id"]
        assert active["fingerprint"] == identity["fingerprint"]
        expect_unknown_peer_rejected(active)
        assert call("identity")["result"] == active
        time.sleep(0.6)
        with closing(open_session(active, active["port"], tls)) as peer, peer.makefile("rb") as incoming:
            assert read_packet(incoming, "kdeconnect.identity")["deviceId"] == active["device_id"]
            wait_for(call, "paired", False)
            assert "error" in call("send", id=PEER, envelope='{"text":"unapproved"}')
            peer.sendall(packet("kdeconnect.pair", {"pair": True, "timestamp": int(time.time())}))
            verification = wait_for(call, "requested_by_peer", True)["verification"]
            assert verification
            assert "error" in call("pairing", id=PEER, operation="accept", verification="wrong")
            assert call("pairing", id=PEER, operation="accept", verification=verification) == {"result": None}
            assert read_packet(incoming, "kdeconnect.pair")["pair"] is True
            wait_for(call, "paired", True)
        wait_for(call, "reachable", False)

    # A fresh process must recover the approved certificate, not just its own ID.
    with running_daemon(binary, env) as call:
        active = call("identity")["result"]
        assert active["device_id"] == identity["device_id"]
        assert active["fingerprint"] == identity["fingerprint"]
        assert call("paired_count") == {"result": 1}
        time.sleep(0.6)
        forged = directory / "different-certificate"
        forged.mkdir()
        forged_tls = peer_context(forged, state / "certificate.pem")
        try:
            with closing(open_session(active, active["trusted_port"], forged_tls)) as peer:
                # Python's TLS server can finish before Qt closes a rejected peer.
                assert not peer.recv(1), "A different certificate reused the saved pairing"
        except (ConnectionAbortedError, ConnectionResetError, ssl.SSLError):
            pass
        wait_for(call, "reachable", False)
        assert call("paired_count") == {"result": 1}
        assert call("identity")["result"] == active
        time.sleep(0.6)
        with closing(open_session(active, active["trusted_port"], tls)) as peer, peer.makefile("rb") as incoming:
            assert read_packet(incoming, "kdeconnect.identity")["deviceId"] == active["device_id"]
            wait_for(call, "reachable", True)
            envelope = '{"text":"transfer over the trusted port"}'
            assert call("send", id=PEER, envelope=envelope) == {"result": None}
            assert read_packet(incoming, "pingora.envelope")["json"] == envelope
            peer.sendall(packet("pingora.envelope", {"json": envelope}))
            for _ in range(30):
                inbox = call("take", id=PEER)["result"]
                if inbox:
                    assert inbox == [envelope]
                    break
                time.sleep(0.1)
            else:
                raise AssertionError("Paired fixture did not deliver its incoming envelope")
            assert call("pairing", id=PEER, operation="unpair") == {"result": None}
            assert read_packet(incoming, "kdeconnect.pair")["pair"] is False
        expect_unknown_peer_rejected(active)
        assert call("paired_count") == {"result": 0}

    with running_daemon(binary, env) as call:
        active = call("identity")["result"]
        assert call("paired_count") == {"result": 0}
        expect_unknown_peer_rejected(active)
        assert call("identity")["result"] == active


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
            PINGLY_QA_STATE=str(root / "pairing state"),
            KDECONNECT_DISABLE_UDP_BROADCAST="1",
        )
        if sys.platform == "win32":
            env.update(USERPROFILE=isolated, APPDATA=isolated, LOCALAPPDATA=isolated, QT_FORCE_STDERR_LOGGING="1")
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
        verify_pairing(binary, env, root, data)
    print("Native service retained its identity and approved pairing across process restarts, rejected a different certificate for the saved peer, exchanged trusted data, and persisted revocation.")


if __name__ == "__main__":
    main()
