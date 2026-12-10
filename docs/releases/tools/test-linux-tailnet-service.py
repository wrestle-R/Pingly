#!/usr/bin/env python3
"""Exercise pairing and saved-peer TLS on an isolated Linux session bus."""

import argparse
import ast
from contextlib import closing
import json
import os
from pathlib import Path
import socket
import ssl
import subprocess
import tempfile
import time


SERVICE = "io.github.wrestle_r.pingora"
ROOT = "/modules/kdeconnect"
DAEMON = "org.kde.kdeconnect.daemon"
DEVICE = "org.kde.kdeconnect.device"
PEER = "e2e00000000000000000000000000001"
PEER_PATH = f"{ROOT}/devices/{PEER}"


def bus(path, method, *arguments):
    return subprocess.check_output(
        ["gdbus", "call", "--session", "--dest", SERVICE, "--object-path", path,
         "--method", method, *arguments], text=True, timeout=5, stderr=subprocess.PIPE,
    ).strip()


def property_value(name):
    return bus(PEER_PATH, "org.freedesktop.DBus.Properties.Get", DEVICE, name)


def wait_for_property(name, value):
    for _ in range(30):
        try:
            if property_value(name) == f"(<{value}>,)":
                return
        except subprocess.CalledProcessError as error:
            if "org.freedesktop.DBus.Error.UnknownObject:" not in error.stderr:
                raise
        time.sleep(0.1)
    raise RuntimeError(f"Expected {name} to become {value}")


def packet(kind, body):
    return json.dumps({"id": time.time_ns() // 1_000_000, "type": kind, "body": body}).encode() + b"\n"


def transport_identity(identity):
    return packet("kdeconnect.identity", {
        "deviceId": PEER, "protocolVersion": 8, "targetDeviceId": identity["device_id"],
        "targetProtocolVersion": 8,
    })


def open_session(identity, port, context):
    with socket.create_connection(("127.0.0.1", port), timeout=5) as raw:
        raw.sendall(transport_identity(identity))
        stream = context.wrap_socket(raw, server_side=True)
    stream.sendall(packet("kdeconnect.identity", {
        "deviceId": PEER, "deviceName": "Pingly test peer", "deviceType": "phone",
        "protocolVersion": 8, "incomingCapabilities": ["pingora.envelope"],
        "outgoingCapabilities": ["pingora.envelope"],
    }))
    return stream


def read_packet(incoming, expected_type):
    for _ in range(8):
        item = json.loads(incoming.readline(32768))
        if item["type"] == expected_type:
            return item["body"]
    raise RuntimeError(f"Daemon did not send a {expected_type} packet")


def expect_unknown_peer_rejected(identity):
    with socket.create_connection(("127.0.0.1", identity["trusted_port"]), timeout=5) as stream:
        stream.sendall(transport_identity(identity))
        if stream.recv(1) != b"":
            raise RuntimeError("Saved-pair port accepted an unknown peer")


def verify(directory):
    identity = json.loads(ast.literal_eval(bus(ROOT, f"{DAEMON}.pinglyPairingIdentity"))[0])
    assert identity["protocol"] == 8 and len(identity["fingerprint"]) == 64
    expect_unknown_peer_rejected(identity)
    time.sleep(0.6)

    cert, key = directory / "peer.pem", directory / "peer.key"
    subprocess.run(
        ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
         "-subj", f"/CN={PEER}", "-out", str(cert), "-keyout", str(key)],
        capture_output=True, check=True, timeout=15,
    )
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)
    context.verify_mode = ssl.CERT_REQUIRED
    context.load_verify_locations(cafile=directory / "config/pingora/certificate.pem")

    with closing(open_session(identity, identity["port"], context)) as peer, peer.makefile("rb") as incoming:
        desktop = read_packet(incoming, "kdeconnect.identity")
        assert desktop["deviceId"] == identity["device_id"]
        wait_for_property("isPaired", "false")
        assert bus(PEER_PATH, f"{DEVICE}.sendEnvelope", '{"text":"before approval"}') == "(false,)"
        peer.sendall(packet("kdeconnect.pair", {"pair": True, "timestamp": int(time.time())}))
        wait_for_property("isPairRequestedByPeer", "true")
        assert property_value("verificationKey") != "(<''>,)"
        bus(PEER_PATH, f"{DEVICE}.acceptPairing")
        assert read_packet(incoming, "kdeconnect.pair")["pair"] is True
        wait_for_property("isPaired", "true")

    wait_for_property("isReachable", "false")
    time.sleep(0.6)
    with closing(open_session(identity, identity["trusted_port"], context)) as peer, peer.makefile("rb") as incoming:
        assert read_packet(incoming, "kdeconnect.identity")["deviceId"] == identity["device_id"]
        wait_for_property("isReachable", "true")
        assert bus(PEER_PATH, f"{DEVICE}.sendEnvelope", '{"text":"paired fixture"}') == "(true,)"
        assert json.loads(read_packet(incoming, "pingora.envelope")["json"]) == {"text": "paired fixture"}
        bus(PEER_PATH, f"{DEVICE}.unpair")
        assert read_packet(incoming, "kdeconnect.pair")["pair"] is False

    time.sleep(0.6)
    expect_unknown_peer_rejected(identity)
    print("Qt verified pairing approval, envelope delivery after reconnect, and refusal after unpairing.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("daemon", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="pingly-native-tailnet-test-") as temp:
        directory = Path(temp)
        environment = {
            **os.environ,
            "XDG_CONFIG_HOME": str(directory / "config"),
            "XDG_DATA_HOME": str(directory / "data"),
            "XDG_CACHE_HOME": str(directory / "cache"),
            "QT_QPA_PLATFORM": "offscreen",
            "KDECONNECT_DISABLE_UDP_BROADCAST": "1",
        }
        with subprocess.Popen([str(args.daemon.resolve())], env=environment, stdout=subprocess.DEVNULL) as daemon:
            try:
                subprocess.run(["gdbus", "wait", "--session", "--timeout", "15", SERVICE], check=True, timeout=20)
                verify(directory)
            finally:
                daemon.terminate()


if __name__ == "__main__":
    main()
