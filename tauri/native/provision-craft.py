#!/usr/bin/env python3
"""Install the pinned Qt/KDE build tooling on an isolated CI runner."""

import os
from pathlib import Path
import platform
import subprocess
import sys

CRAFT = "a1156faaa0ab9cbe72575256831d0203a54f96cc"
BLUEPRINTS = "94f266956c5f8ec6618e6114f590681579f75c39"


def replace(path, before, after):
    content = path.read_text(encoding="utf-8")
    if before not in content:
        raise RuntimeError(f"Unexpected pinned Craft code in {path}")
    path.write_text(content.replace(before, after, 1), encoding="utf-8")


def pin_recipes(craft):
    for package, repo, revision in (
        ("craft-core", "craft", CRAFT),
        ("craft-blueprints-kde", "craft-blueprints-kde", BLUEPRINTS),
    ):
        recipe = craft / "blueprints/craft" / package / (package + ".py")
        replace(
            recipe,
            f"https://invent.kde.org/packaging/{repo}.git|{{ver}}|",
            f"https://github.com/KDE/{repo}.git||{revision}",
        )
    if sys.platform == "darwin" and platform.machine() == "x86_64":
        # KDE's Intel cache contains an arm64 7zz. The pinned recipe can
        # download the upstream x86_64 executable instead.
        recipe = craft / "blueprints/dev-utils/7zip-base/7zip-base.py"
        replace(
            recipe,
            "        super().__init__(**kwargs)",
            "        super().__init__(**kwargs)\n        self.subinfo.options.package.disableBinaryCache = True",
        )


def main():
    root = Path(sys.argv[1]).resolve()
    checkout = root.with_name(root.name + "-source")
    subprocess.run(["git", "init", checkout], check=True)
    git = ["git", "-C", checkout]
    subprocess.run([*git, "fetch", "--depth", "1", "https://github.com/KDE/craft.git", CRAFT], check=True)
    subprocess.run([*git, "checkout", "--detach", "FETCH_HEAD"], check=True)
    pin_recipes(checkout)
    bootstrap = checkout / "setup/CraftBootstrap.py"
    # The optional desktop utilities run an update that replaces the pinned repositories.
    replace(bootstrap, '    run(args, cmd + ["--unshelve", tmpShelf])', '    # Optional desktop utilities are omitted in CI.')
    if sys.platform == "win32":
        # A failed mirror redirect otherwise falls back to a full Qt source build.
        replace(
            bootstrap,
            '    boot.setSettingsValue("Packager", "RepositoryUrl", "https://files.kde.org/craft/Qt6/")',
            '    boot.setSettingsValue("Packager", "RepositoryUrl", "https://ftp.gwdg.de/pub/linux/kde/extrafiles/craft/Qt6/")\n'
            '    boot.setSettingsValue("ContinuousIntegration", "ClearBuildFolder", "True")',
        )
    environment = os.environ.copy()
    # Hosted desktop runners also have an Android SDK, which Craft otherwise detects.
    for key in ("ANDROID_SDK_ROOT", "ANDROID_NDK"):
        environment.pop(key, None)
    subprocess.run(
        [sys.executable, bootstrap, "--prefix", root, "--localDev", checkout, "--use-defaults"],
        env=environment,
        check=True,
    )
    installed = root / "craft"
    revision = subprocess.check_output(["git", "-C", installed, "rev-parse", "HEAD"], text=True).strip()
    if revision != CRAFT:
        raise RuntimeError("Craft bootstrap installed an unexpected revision")
    pin_recipes(installed)
    if sys.platform == "win32":
        replace(installed / "craftenv.ps1", "\ncls\n", "\n# CI has no interactive console to clear.\n")


if __name__ == "__main__":
    main()
