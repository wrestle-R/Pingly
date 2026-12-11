#!/usr/bin/env python3
"""Exercise the CI Android APK against a packaged desktop Qt service."""

import argparse
import base64
from contextlib import suppress
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import threading
import time
import uuid
import xml.etree.ElementTree as ET

spec = importlib.util.spec_from_file_location("android_setup", Path(__file__).with_name("test-android-tailnet.py"))
android = importlib.util.module_from_spec(spec)
spec.loader.exec_module(android)
adb = android.adb
PACKAGE = android.PACKAGE
TEXT = "Pingly synthetic clipboard round trip"
BODY = "Android and desktop integration check"


def screen():
    adb("shell", "uiautomator", "dump", android.DUMP)
    return list(ET.fromstring(adb("exec-out", "cat", android.DUMP)).iter("node"))


def node(label, *, suffix=False):
    for _ in range(20):
        for item in screen():
            if item.get("package") != PACKAGE:
                continue
            values = [item.get(key, "") for key in ("text", "content-desc")]
            if any(value.endswith(label) if suffix else value == label for value in values):
                return item
        time.sleep(.3)
    raise AssertionError(f"The Android UI did not show {label}")


class Desktop:
    def __init__(self, binary, root):
        self.lock = threading.Lock()
        self.events = []
        self.event_lock = threading.Condition()
        self.stop = threading.Event()
        self.error = None
        self.peer = None
        self.remote = ""
        self.token = secrets.token_hex(24)
        self.seq = 0
        self.root = root
        self.diagnostics = tempfile.TemporaryFile()
        env = dict(os.environ, XDG_CONFIG_HOME=str(root / "config"), XDG_DATA_HOME=str(root / "data"),
                   DBUS_SESSION_BUS_ADDRESS="unix:path=" + str(root / "missing-bus"), KDECONNECT_DISABLE_UDP_BROADCAST="1")
        if os.name == "nt":
            env.update(USERPROFILE=str(root), APPDATA=str(root), LOCALAPPDATA=str(root), QT_FORCE_STDERR_LOGGING="1")
        self.process = subprocess.Popen([str(binary), "--pingly-stdio", str(root / "lan")], env=env,
                                        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.diagnostics)
        self.watchdog = threading.Timer(600, self.process.kill)
        self.watchdog.start()
        self.identity = self.call("identity")
        self.worker = threading.Thread(target=self.pump, daemon=True)
        self.worker.start()

    def call(self, action, **fields):
        with self.lock:
            self.process.stdin.write(json.dumps(dict(action=action, **fields)).encode() + b"\n")
            self.process.stdin.flush()
            result = json.loads(self.process.stdout.readline(1024 * 1024))
        if "error" in result:
            raise RuntimeError(result["error"])
        return result["result"]

    def send(self, kind, data):
        with self.event_lock:
            self.seq += 1
            envelope = dict(seq=self.seq, id=str(uuid.uuid4()), kind=kind, session=self.remote, data=data)
            self.call("send", id=self.peer["id"], envelope=json.dumps(envelope))

    def pump(self):
        while not self.stop.wait(.1):
            try:
                if not self.peer:
                    continue
                current = next((p for p in self.call("peers") if p["id"] == self.peer["id"]), None)
                if not current or not current["paired"] or not current["reachable"]:
                    continue
                for raw in self.call("take", id=self.peer["id"]):
                    item = json.loads(raw)
                    if item["kind"] == "hello":
                        self.remote = item["data"]["token"]
                        self.send("hello_ack", dict(token=self.token))
                        self.send("policy", dict(paused=False, enabled={name: True for name in (
                            "notifications", "clipboard", "files", "folders", "battery", "ring")}))
                    with self.event_lock:
                        if len(self.events) >= 256:
                            raise RuntimeError("The synthetic peer exceeded the test event bound")
                        self.events.append(item)
                        self.event_lock.notify_all()
            except Exception as error:
                self.error = error
                self.stop.set()
                with self.event_lock:
                    self.event_lock.notify_all()

    def event(self, kind, *, after=0, timeout=40):
        deadline = time.monotonic() + timeout
        with self.event_lock:
            while time.monotonic() < deadline:
                if self.error:
                    raise RuntimeError("The desktop transport stopped") from self.error
                found = next((item for item in self.events[after:] if item["kind"] == kind), None)
                if found:
                    return found["data"]
                self.event_lock.wait(.2)
        raise AssertionError(f"The Android peer did not send {kind}")

    def pair(self):
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            peers = self.call("peers")
            if peers:
                assert len(peers) == 1, "The isolated runner discovered unrelated Pingly peers"
                self.peer = peers[0]
                break
            time.sleep(.2)
        else:
            raise AssertionError("Android did not reach the native desktop service")
        # Recreate only the Activity, keeping its foreground connection service alive.
        adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/{android.ACTIVITY}",
            "-f", "0x10008000", "--es", "deviceId", self.identity["device_id"])
        android.tap(node("Request pairing"))
        for _ in range(50):
            peer = next(p for p in self.call("peers") if p["id"] == self.peer["id"])
            if peer["requested_by_peer"]:
                break
            time.sleep(.1)
        else:
            raise AssertionError("Android did not request pairing")
        code = peer["verification"]
        assert code and any(code in (item.get("text", "") + item.get("content-desc", "")) for item in screen()), "Pairing comparison codes differ"
        self.call("pairing", id=peer["id"], operation="accept", verification=code)
        self.event("policy")
        print("The APK and packaged native service paired with matching verification codes.")

    def share(self):
        self.send("notice", dict(source="qa-source", version="one", app="Pingly QA", conversation="qa-thread",
                                 title="Synthetic QA notification", sender="QA fixture", body=BODY, snapshot=False))
        android.tap(node("Inbox"))
        node(BODY)
        # Restart proves saved identity and pairing survive a new Android process.
        previous = len(self.events)
        adb("shell", "am", "force-stop", PACKAGE)
        android.start()
        self.event("hello", after=previous)
        self.event("policy", after=previous)
        android.tap(node("Inbox"))
        node(BODY)
        android.tap(node("Home"))
        self.send("clipboard", dict(text=TEXT))
        time.sleep(1)
        previous = len(self.events)
        android.tap(node("Send clipboard"))
        node("Choose your clipboard laptop")
        android.tap(node("Connected via Tailscale", suffix=True))
        android.tap(node("Send clipboard"))
        assert self.event("clipboard", after=previous)["text"] == TEXT
        print("The APK displayed the synthetic notice, reconnected after restart, and returned identical clipboard text.")
        for index in range(2):
            ident = str(uuid.uuid4())
            data = f"Pingly synthetic transfer {index}".encode()
            previous = len(self.events)
            self.send("file_offer", dict(id=ident, name="pingly-qa-repeat.txt", size=len(data), sha256=hashlib.sha256(data).hexdigest()))
            android.tap(node("Transfers & links"))
            android.tap(node("Accept pingly-qa-repeat.txt"))
            request = self.event("file_next", after=previous)
            assert request == dict(id=ident, offset=0)
            self.send("file_chunk", dict(id=ident, offset=0, bytes=base64.b64encode(data).decode()))
            assert self.event("file_done", after=previous)["id"] == ident
            name = "pingly-qa-repeat.txt" if index == 0 else "1-pingly-qa-repeat.txt"
            saved = subprocess.run(["adb", "exec-out", "run-as", PACKAGE, "cat", "files/Pingly/downloads/" + name],
                                   check=True, capture_output=True, timeout=20).stdout
            assert saved == data
            android.tap(node("Back to Home"))
        self.call("pairing", id=self.peer["id"], operation="unpair")
        assert self.call("paired_count") == 0
        print("Two approved same-name files retained both byte streams; desktop unpair revoked the session.")

    def close(self):
        self.stop.set()
        self.worker.join(timeout=3)
        with suppress(OSError):
            self.process.stdin.close()
        try:
            self.process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait(timeout=5)
        self.watchdog.cancel()
        self.diagnostics.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--daemon", type=Path, required=True)
    parser.add_argument("--fixture", type=Path, required=True)
    parser.add_argument("--apk-directory", type=Path, required=True)
    parser.add_argument("--ui-driver", type=Path)
    args = parser.parse_args()
    apk, = args.apk_directory.rglob("*.apk")
    adb("install", "-g", str(apk), timeout=180)
    with tempfile.TemporaryDirectory(prefix="pingly-interop-") as directory:
        root = Path(directory)
        desktop = Desktop(args.daemon.resolve(strict=True), root)
        identity = root / "identity.json"
        identity.write_text(json.dumps(desktop.identity))
        env = dict(os.environ, PINGLY_ANDROID_FIXTURE_DIR=directory, PINGLY_ANDROID_FIXTURE_PEER=str(identity))
        try:
            with subprocess.Popen([str(args.fixture.resolve(strict=True)), "-test.run=^TestAndroidEnrollmentFixture$", "-test.timeout=10m"],
                                  env=env, stdin=subprocess.PIPE) as control:
                ports = []
                try:
                    deadline = time.monotonic() + 20
                    ready = root / "ready.json"
                    while not ready.is_file():
                        if control.poll() is not None or time.monotonic() > deadline:
                            raise RuntimeError("The isolated enrollment service did not start")
                        time.sleep(.1)
                    config = json.loads(ready.read_text())
                    for port in config["ports"]:
                        adb("reverse", f"tcp:{port}", f"tcp:{port}")
                        ports.append(port)
                    android.start()
                    android.submit_code(config["code"], args.ui_driver)
                    desktop.pair()
                    desktop.share()
                    control.communicate(b"1", timeout=10)
                    assert control.returncode == 0, "Enrollment issued an unexpected number of keys"
                finally:
                    if control.poll() is None:
                        with suppress(subprocess.TimeoutExpired):
                            control.communicate(b"0", timeout=5)
                        if control.poll() is None:
                            control.kill()
                    for port in ports:
                        adb("reverse", "--remove", f"tcp:{port}")
        finally:
            desktop.close()


if __name__ == "__main__":
    main()
