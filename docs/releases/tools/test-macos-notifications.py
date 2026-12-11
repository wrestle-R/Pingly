#!/usr/bin/env python3
"""Approve Pingly's synthetic notification test through the normal Mac prompt."""

from pathlib import Path
from contextlib import suppress
import importlib.util
import os
import plistlib
import signal
import subprocess
import sys
import tempfile
import time


ALLOW = r'''
import AppKit
import ApplicationServices
func attribute(_ element: AXUIElement, _ name: CFString) -> CFTypeRef? {
    var value: CFTypeRef?
    return AXUIElementCopyAttributeValue(element, name, &value) == .success ? value : nil
}
func descendants(_ root: AXUIElement, _ depth: Int = 0) -> [AXUIElement] {
    if depth > 14 { return [] }
    let children = attribute(root, kAXChildrenAttribute as CFString) as? [AXUIElement] ?? []
    return [root] + children.prefix(100).flatMap { descendants($0, depth + 1) }
}
func label(_ element: AXUIElement) -> String {
    return [kAXTitleAttribute, kAXDescriptionAttribute, kAXValueAttribute].compactMap {
        attribute(element, $0 as CFString) as? String
    }.joined(separator: " ")
}
print("Native accessibility access: \(AXIsProcessTrusted())")
guard AXIsProcessTrusted() else { exit(2) }
for process in NSWorkspace.shared.runningApplications {
    let name = process.localizedName ?? ""
    guard ["Notification Center", "NotificationCenter", "UserNotificationCenter",
           "UserNotificationCenterAgent", "Pingly", "pingora-desktop", "System Settings"].contains(name) else { continue }
    let command = CommandLine.arguments.count == 3 ? CommandLine.arguments[1] : ""
    if command == "--press" && name != "Pingly" && name != "pingora-desktop" { continue }
    let root = AXUIElementCreateApplication(process.processIdentifier)
    AXUIElementSetMessagingTimeout(root, 1)
    let windows = attribute(root, kAXWindowsAttribute as CFString) as? [AXUIElement] ?? []
    // Popup menus are children of the application accessibility root and may
    // be absent from AXWindows. Inspect them before reopening Options.
    for window in (name == "System Settings" ? windows : [root] + windows) {
        let elements = descendants(window)
        if name == "System Settings" && !CommandLine.arguments.contains("--diagnose") {
            // Only touch the normal Notifications pane for this test app.
            guard elements.contains(where: { label($0).contains("Notifications") }),
                  elements.contains(where: { label($0).trimmingCharacters(in: .whitespacesAndNewlines) == "Pingly" }) else { continue }
            for element in elements {
                let names = [kAXTitleAttribute, kAXDescriptionAttribute, kAXValueAttribute].compactMap {
                    (attribute(element, $0 as CFString) as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
                }
                if names.contains("Allow notifications") || names.contains("Allow Notifications") {
                    if (attribute(element, kAXValueAttribute as CFString) as? NSNumber)?.intValue == 0,
                       AXUIElementPerformAction(element, kAXPressAction as CFString) == .success {
                        print("Enabled Pingly notifications through System Settings")
                        exit(0)
                    }
                }
            }
            for element in elements where label(element).trimmingCharacters(in: .whitespacesAndNewlines) == "Pingly" {
                if AXUIElementPerformAction(element, kAXPressAction as CFString) == .success { exit(0) }
            }
            continue
        }
        guard elements.contains(where: { label($0).contains("Pingly") }) else { continue }
        if CommandLine.arguments.count == 3 && CommandLine.arguments[1] == "--press" && (name == "Pingly" || name == "pingora-desktop") {
            let wanted = CommandLine.arguments[2]
            for element in elements {
                let labels = [kAXTitleAttribute, kAXDescriptionAttribute, kAXValueAttribute].compactMap {
                    (attribute(element, $0 as CFString) as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
                }
                if labels.contains(wanted) && CommandLine.arguments[1] == "--press" && AXUIElementPerformAction(element, kAXPressAction as CFString) == .success {
                    print("Pressed Pingly control: " + wanted)
                    exit(0)
                }
            }
            continue
        }
        if name.contains("Notification") && !CommandLine.arguments.contains("--diagnose") {
            for element in elements {
                let title = attribute(element, kAXTitleAttribute as CFString) as? String ?? ""
                if title == "Notification Settings…" && AXUIElementPerformAction(element, kAXPressAction as CFString) == .success {
                    print("Opened Pingly's notification settings")
                    exit(0)
                }
            }
        }
        for element in elements {
            let role = attribute(element, kAXRoleAttribute as CFString) as? String ?? ""
            let title = attribute(element, kAXTitleAttribute as CFString) as? String ?? ""
            let description = attribute(element, kAXDescriptionAttribute as CFString) as? String ?? ""
            if !CommandLine.arguments.contains("--diagnose") && (role == kAXButtonRole || role == kAXMenuItemRole) && (title == "Allow" || description == "Allow") {
                if AXUIElementPerformAction(element, kAXPressAction as CFString) == .success {
                    print("Allowed the Pingly permission prompt")
                    exit(0)
                }
            }
        }
        if name.contains("Notification") && !CommandLine.arguments.contains("--diagnose") {
            for element in elements where label(element).contains("Pingly") && label(element).contains("Notifications") {
                let role = attribute(element, kAXRoleAttribute as CFString) as? String ?? ""
                guard role == kAXGroupRole else { continue }
                // Permission banners reveal their action controls on hover.
                if let position = attribute(element, kAXPositionAttribute as CFString),
                   let dimensions = attribute(element, kAXSizeAttribute as CFString),
                   CFGetTypeID(position) == AXValueGetTypeID(), CFGetTypeID(dimensions) == AXValueGetTypeID() {
                    var point = CGPoint.zero
                    var size = CGSize.zero
                    AXValueGetValue(position as! AXValue, .cgPoint, &point)
                    AXValueGetValue(dimensions as! AXValue, .cgSize, &size)
                    CGEvent(mouseEventSource: nil, mouseType: .mouseMoved,
                            mouseCursorPosition: CGPoint(x: point.x + size.width - 20, y: point.y + size.height / 2),
                            mouseButton: .left)?.post(tap: .cghidEventTap)
                }
                for option in descendants(element) where label(option).trimmingCharacters(in: .whitespacesAndNewlines) == "Options" {
                    var names: CFArray?
                    _ = AXUIElementCopyActionNames(option, &names)
                    let actions = names as? [String] ?? []
                    let action = actions.contains(kAXShowMenuAction) ? kAXShowMenuAction : kAXPressAction
                    if AXUIElementPerformAction(option, action as CFString) == .success {
                        print("Opened Pingly's notification permission options")
                        exit(0)
                    }
                }
                break
            }
        }
        if CommandLine.arguments.contains("--diagnose") {
            print("Pingly window in \(name): " + elements.map {
                let role = attribute($0, kAXRoleAttribute as CFString) as? String ?? ""
                let value = attribute($0, kAXValueAttribute as CFString) as? NSNumber
                return role + ":" + label($0) + (value.map { " [value:\($0)]" } ?? "")
            }.joined(separator: " | "))
        }
    }
}
if CommandLine.arguments.contains("--press") { exit(3) }
'''


def main():
    binary = Path(sys.argv[1]).resolve(strict=True)
    reuse_permission = "--reuse-permission" in sys.argv[2:]
    domain = f"gui/{os.getuid()}"
    for definition in Path("/System/Library/LaunchAgents").glob("*.plist"):
        config = plistlib.loads(definition.read_bytes())
        program = " ".join(config.get("ProgramArguments", [])) + config.get("Program", "")
        if "/NotificationCenter.app/" not in program:
            continue
        label = config["Label"]
        state = subprocess.run(["launchctl", "print", domain + "/" + label], capture_output=True, timeout=10)
        if state.returncode:
            print("Bootstrapping Apple's Notification Center agent: " + label, flush=True)
            subprocess.run(["launchctl", "enable", domain + "/" + label], check=True, timeout=10)
            subprocess.run(["launchctl", "bootstrap", domain, str(definition)], check=True, timeout=10)
    # Hosted Mac sessions can omit Notification Center. usernoted cannot
    # present the normal permission alert or deliver a banner without it.
    for attempt in range(2):
        center = subprocess.run(["/usr/bin/open", "-a", "/System/Library/CoreServices/NotificationCenter.app"],
                                capture_output=True, text=True, timeout=20)
        if center.returncode == 0:
            break
        if attempt or "error -600" not in center.stderr:
            raise RuntimeError("Could not start Notification Center: " + center.stderr.strip())
        print("Notification Center is still starting; retrying its launch once.", flush=True)
        time.sleep(5)
    spec = importlib.util.spec_from_file_location("window_probe", Path(__file__).with_name("test-desktop-window.py"))
    window = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(window)
    # The real Settings action grants permission and triggers the synthetic
    # delivery/removal assertions in this same application instance.
    with tempfile.TemporaryDirectory(prefix="pingly-notification-") as temporary, subprocess.Popen(
        ["/usr/bin/open", "-n", "-W", "--stdout", str(Path(temporary) / "stdout"),
         "--stderr", str(Path(temporary) / "stderr"), "-a", str(binary.parents[2]),
         "--args", "--probe-notification-delivery"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    ) as gui:
        automation = Path(temporary) / "allow-pingly"
        gui_pid = None
        try:
            subprocess.run([
                "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister",
                "-f", str(binary.parents[2]),
            ], check=True, timeout=20)
            access = Path(temporary) / "accessibility.swift"
            access.write_text(ALLOW)
            subprocess.run(["/usr/bin/swiftc", str(access), "-o", str(automation)], check=True, timeout=60)
            # Report the runner's automation permission independently of the
            # application's notification permission. Do not change TCC grants.
            if not reuse_permission:
                subprocess.run([str(automation)], check=False, timeout=10)
            locate = Path(temporary) / "application.swift"
            locate.write_text('''
import AppKit
let deadline = Date().addingTimeInterval(30)
while Date() < deadline {
    if let app = NSWorkspace.shared.runningApplications.first(where: {
        $0.executableURL?.resolvingSymlinksInPath().path == CommandLine.arguments[1]
    }) { print(app.processIdentifier); exit(0) }
    Thread.sleep(forTimeInterval: 0.2)
}
exit(1)
''')
            located = subprocess.run(["/usr/bin/swift", str(locate), str(binary)], capture_output=True, text=True, check=True, timeout=60)
            gui_pid = int(located.stdout.strip())
            source = Path(temporary) / "foreground.swift"
            source.write_text(window.MAC_PROBE.replace("{ exit(0) }", "{ NSRunningApplication(processIdentifier: pid)?.activate(options: [.activateIgnoringOtherApps]); exit(0) }"))
            subprocess.run(["/usr/bin/swift", str(source), str(gui_pid)], check=True, timeout=60)
            for control in ("Settings", "Allow notification access"):
                for attempt in range(10):
                    action = subprocess.run([str(automation), "--press", control], capture_output=True, text=True, timeout=10)
                    if action.returncode == 0:
                        print(action.stdout.strip(), flush=True)
                        break
                    time.sleep(.5)
                else:
                    raise RuntimeError("The native Mac UI did not expose " + control)
            deadline = time.monotonic() + 90
            while gui.poll() is None and time.monotonic() < deadline:
                if not reuse_permission:
                    subprocess.run([str(automation)], capture_output=True, timeout=10)
                time.sleep(.5)
            if gui.poll() is None:
                raise RuntimeError("The authorized Pingly app did not finish its notification probe.")
            output, errors = Path(temporary) / "stdout", Path(temporary) / "stderr"
            result = output.read_text() if output.exists() else ""
            failure = errors.read_text() if errors.exists() else ""
            if gui.returncode or "Pingly notification delivery and removal verified." not in result:
                raise RuntimeError("The Mac notification probe failed. " + failure[-2048:])
            print("Pingly's native notification reached Mac Notification Center and was removed.")
            if reuse_permission:
                print("The OS permission survived an application restart without another grant.")

        except Exception as failure:
            destination = Path(os.environ.get("RUNNER_TEMP", temporary))
            subprocess.run(["/usr/sbin/screencapture", "-x", str(destination / "pingly-mac-notification.png")],
                           capture_output=True, timeout=10)
            detail = None
            if automation.exists():
                with suppress(subprocess.TimeoutExpired):
                    detail = subprocess.run([str(automation), "--diagnose"], capture_output=True, text=True, timeout=15)
            (destination / "pingly-mac-notification.txt").write_text(str(failure) + ("\n" + detail.stdout + detail.stderr if detail else ""))
            events = subprocess.run([
                "/usr/bin/log", "show", "--last", "3m", "--style", "compact",
                "--predicate", 'process == "usernoted" OR subsystem BEGINSWITH "com.apple.unc" OR (process == "NotificationCenter" AND subsystem != "com.apple.xpc" AND subsystem != "com.apple.tcc")',
            ], capture_output=True, timeout=20)
            (destination / "pingly-mac-permission.log").write_bytes(events.stdout[-131072:])
            service = subprocess.run(["launchctl", "print", f"gui/{os.getuid()}/com.apple.notificationcenterui"], capture_output=True, timeout=10)
            (destination / "pingly-mac-center.log").write_bytes(service.stdout + service.stderr)
            for report in (Path.home() / "Library/Logs/DiagnosticReports").glob("NotificationCenter*.ips"):
                (destination / "pingly-mac-center-crash.log").write_bytes(report.read_bytes()[:32768])
                break
            raise
        finally:
            try:
                if gui_pid:
                    os.kill(gui_pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                gui.wait(timeout=10)
            except subprocess.TimeoutExpired:
                gui.kill()
                gui.wait(timeout=5)


if __name__ == "__main__":
    main()
