"""Synthetic Pingly peer used to exercise the real Qt TLS service."""

import json
import socket
import ssl
import subprocess
import time


PEER = "e2e00000000000000000000000000001"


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
        try:
            data = stream.recv(1)
        except (ConnectionAbortedError, ConnectionResetError):
            return
        if data:
            raise RuntimeError("Saved-pair port accepted an unknown peer")


def peer_context(directory, certificate):
    cert, key = directory / "peer.pem", directory / "peer.key"
    config = directory / "peer-openssl.cnf"
    config.write_text("[req]\ndistinguished_name = subject\n[subject]\ncommonName = Pingly test peer\n", encoding="ascii")
    result = subprocess.run(
        ["openssl", "req", "-config", str(config), "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
         "-subj", f"/CN={PEER}", "-out", str(cert), "-keyout", str(key)],
        capture_output=True, text=True, timeout=15,
    )
    if result.returncode:
        raise RuntimeError(f"Could not generate the test peer certificate:\n{result.stderr.strip()}")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)
    context.verify_mode = ssl.CERT_REQUIRED
    context.load_verify_locations(cafile=certificate)

    return context
