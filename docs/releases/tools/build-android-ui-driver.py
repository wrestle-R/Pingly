#!/usr/bin/env python3
"""Build the small instrumentation driver on the Android validation runner."""

import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile


def main():
    root = Path(__file__).resolve().parents[3]
    sdk = Path(os.environ["ANDROID_HOME"])
    tools = sdk / "build-tools/36.0.0"
    platform = sdk / "platforms/android-37.0/android.jar"
    source = root / "app/qa/ui-driver"
    output = Path(sys.argv[1]).resolve()
    with tempfile.TemporaryDirectory(prefix="pingly-ui-driver-") as temporary:
        work = Path(temporary)
        classes, dex = work / "classes", work / "dex"
        classes.mkdir()
        dex.mkdir()
        subprocess.run(["javac", "--release", "8", "-classpath", str(platform), "-d", str(classes),
                        str(source / "InputInstrumentation.java")], check=True)
        subprocess.run([str(tools / "d8"), "--lib", str(platform), "--min-api", "23", "--output", str(dex),
                        str(classes / "io/github/wrestle_r/pingly/qa/InputInstrumentation.class")], check=True)
        subprocess.run([str(tools / "aapt2"), "link", "-I", str(platform), "--manifest", str(source / "AndroidManifest.xml"),
                        "-o", str(work / "unsigned.apk")], check=True)
        with zipfile.ZipFile(work / "unsigned.apk", "a") as apk:
            apk.write(dex / "classes.dex", "classes.dex")
        subprocess.run([str(tools / "zipalign"), "-f", "4", str(work / "unsigned.apk"), str(output)], check=True)
        subprocess.run([str(tools / "apksigner"), "sign", "--ks", str(Path.home() / ".android/debug.keystore"),
                        "--ks-key-alias", "androiddebugkey", "--ks-pass", "pass:android", "--key-pass", "pass:android", str(output)], check=True)
        subprocess.run([str(tools / "apksigner"), "verify", str(output)], check=True)
    print("Built the instrumentation-only UI input APK.")


if __name__ == "__main__":
    main()
