#!/usr/bin/env python3
"""Assemble native Windows and macOS packages from binaries built on that host."""

import argparse
from pathlib import Path
import os
import plistlib
import re
import shutil
import subprocess
import sys
import tomllib


ROOT = Path(__file__).resolve().parent
TAURI = ROOT.parent / "src-tauri"


def run(*args):
    subprocess.run(args, check=True)


def capture(*args):
    return subprocess.check_output(args, text=True, encoding="utf-8", errors="replace")


def tls_plugin(craft, name):
    for relative in ("plugins/tls", "bin/plugins/tls", "lib/qt6/plugins/tls"):
        candidate = craft / relative / name
        if candidate.is_file():
            return candidate
    raise FileNotFoundError(f"Craft did not install {name}")


def windows_runtime(craft, daemon, native):
    system = Path(os.environ["SystemRoot"]) / "System32"
    vc = Path(os.environ["VCToolsRedistDir"]) / "x64/Microsoft.VC143.CRT"
    libraries = {
        path.name.lower(): path
        for directory in (craft / "bin", vc, daemon.parent)
        for path in directory.glob("*.dll")
    }
    initial = {
        daemon: native / "kdeconnectd.exe",
        tls_plugin(craft, "qopensslbackend.dll"): native / "plugins/tls/qopensslbackend.dll",
    }
    for pattern in ("libssl-3*.dll", "libcrypto-3*.dll"):
        candidate = sorted((craft / "bin").glob(pattern))
        if len(candidate) != 1:
            raise RuntimeError(f"Expected one Craft OpenSSL DLL for {pattern}")
        initial[candidate[0]] = native / candidate[0].name
    installed = set()

    def deploy(source, destination):
        if destination in installed:
            return
        installed.add(destination)
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, destination)
        imports = re.findall(r"(?im)^\s+([\w.-]+\.dll)\s*$", capture("dumpbin", "/dependents", source))
        for dll in imports:
            name = dll.lower()
            if name.startswith(("api-ms-", "ext-ms-")):
                continue
            if name in libraries:
                deploy(libraries[name], native / libraries[name].name)
            elif not (system / dll).is_file():
                raise FileNotFoundError(f"Missing Windows runtime library {dll}")

    for source, destination in initial.items():
        deploy(source, destination)


def mac_runtime(craft, daemon, contents):
    libraries = contents / "Frameworks"
    plugins = contents / "PlugIns/tls"
    binaries = {}
    system_roots = ("/usr/lib/", "/System/Library/")

    def resolve(reference, source):
        if reference.startswith("@rpath/"):
            suffix = reference.removeprefix("@rpath/")
            candidates = [base / suffix for base in (source.parent, daemon.parent, craft / "lib", craft / "bin")]
        elif reference.startswith("@loader_path/"):
            candidates = [source.parent / reference.removeprefix("@loader_path/")]
        elif reference.startswith("@executable_path/"):
            candidates = [daemon.parent / reference.removeprefix("@executable_path/")]
        else:
            candidates = [Path(reference)]
        for candidate in candidates:
            if candidate.is_file():
                return candidate
        raise FileNotFoundError(f"Could not resolve {reference} used by {source.name}")

    def deploy(source, destination, library=False):
        identity = source.resolve()
        if identity in binaries:
            return binaries[identity]
        if destination in binaries.values():
            raise RuntimeError(f"Conflicting macOS runtime library {destination.name}")
        binaries[identity] = destination
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, destination)
        attributes = capture("otool", "-L", source).splitlines()[1:]
        references = [part.strip().split(" (compatibility version ", 1)[0] for part in attributes]
        if library and references:
            references = references[1:]  # The first entry in a dylib is its own install name.
        changes = []
        for reference in references:
            if reference.startswith(system_roots):
                continue
            dependency = resolve(reference, source)
            installed = deploy(dependency, libraries / dependency.name, True)
            relative = os.path.relpath(installed, destination.parent)
            changes.extend(["-change", reference, f"@loader_path/{relative}"])
        if library:
            changes.extend(["-id", f"@rpath/{destination.name}"])
        if changes:
            run("install_name_tool", *changes, destination)
        run("codesign", "--force", "--sign", "-", destination)
        return destination

    deploy(daemon, contents / "Helpers/kdeconnectd")
    plugin = tls_plugin(craft, "libqopensslbackend.dylib")
    deploy(plugin, plugins / plugin.name)
    for name in ("libssl.3.dylib", "libcrypto.3.dylib"):
        deploy(craft / "lib" / name, libraries / name, True)


def stage(args):
    version = tomllib.loads((TAURI / "Cargo.toml").read_text())["package"]["version"]
    output = args.output
    output.mkdir(parents=True, exist_ok=False)
    if sys.platform == "win32":
        app_name = "pingora-desktop.exe"
        binary_dir = output
        native = binary_dir / "native"
        resources = native
    else:
        app_name = "pingora-desktop"
        bundle = output / "Pingly.app"
        contents = bundle / "Contents"
        binary_dir = contents / "MacOS"
        native = contents / "Helpers"
        resources = contents / "Resources"
        binary_dir.mkdir(parents=True)
        resources.mkdir()
        icons = TAURI / "icons/icon.icns"
        shutil.copy2(icons, resources / "icon.icns")
        (contents / "Info.plist").write_bytes(plistlib.dumps({
            "CFBundleExecutable": app_name,
            "CFBundleIconFile": "icon.icns",
            "CFBundleIdentifier": "io.github.wrestle-r.pingora",
            "CFBundleName": "Pingly",
            "CFBundlePackageType": "APPL",
            "CFBundleShortVersionString": version,
            "CFBundleVersion": version,
            "LSMinimumSystemVersion": "15.0",
            "NSLocalNetworkUsageDescription": "Pingly finds and connects to your paired phone on your local network.",
            "NSHighResolutionCapable": True,
        }))
    native.mkdir()
    shutil.copy2(args.app, binary_dir / app_name)
    shutil.copy2(args.helper, native / args.helper.name)
    shutil.copy2(ROOT.parent / "COPYING", resources / "COPYING")
    if sys.platform == "win32":
        (native / "qt.conf").write_text("[Paths]\nPrefix=.\nPlugins=plugins\nLibraries=lib\n")
        windows_runtime(args.craft, args.daemon, native)
        assets = ROOT / "windows"
        for asset in assets.glob("*.png"):
            shutil.copy2(asset, output)
        template = (assets / "AppxManifest.xml").read_text()
        (output / "AppxManifest.xml").write_text(template.replace('Version="0.1.18.0"', f'Version="{version}.0"'))
    else:
        mac_runtime(args.craft, args.daemon, contents)
        run("codesign", "--force", "--sign", "-", native / args.helper.name)
        run("codesign", "--force", "--sign", "-", bundle)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("app", "helper", "daemon", "craft", "output"):
        parser.add_argument(f"--{name}", type=lambda path: Path(path).resolve(), required=True)
    if sys.platform not in ("win32", "darwin"):
        parser.error("Run this on the target Windows or macOS host.")
    stage(parser.parse_args())


if __name__ == "__main__":
    main()
