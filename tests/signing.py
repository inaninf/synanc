"""Build two signed releases in temporary checkouts without touching the user's key or APK."""

import argparse
from hashlib import sha256
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile

from compatibility import ROOT, extract_baseline

sys.path.insert(0, str(ROOT))
from tools.reader import build_tool, check_release_manifest, signer_digest


def check_manifest_rejections(work):
    # Compile real binary manifests, including variants that differ in only one field.
    platform = Path(os.environ["ANDROID_HOME"]) / "platforms/android-35/android.jar"
    manifest = work / "AndroidManifest.xml"
    apk = work / "fixture.apk"

    def build(package="dev.synanc.reader", major="", debug="false"):
        manifest.write_text(f"""<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="{package}" android:versionCode="42" android:versionName="1.2.3" {major}>
    <uses-sdk android:minSdkVersion="30" />
    <application android:debuggable="{debug}" />
</manifest>""")
        subprocess.run([
            build_tool("aapt2"), "link", "--manifest", manifest, "-I", platform, "-o", apk,
        ], check=True)

    def reject(reason, version="1.2.3", code=42):
        try:
            check_release_manifest(apk, version, code)
        except RuntimeError as error:
            if "APK manifest" not in str(error):
                raise
        else:
            raise AssertionError(f"Accepted {reason}")

    build()
    check_release_manifest(apk, "1.2.3", 42)
    reject("a stale build number", code=43)
    reject("a stale version name", version="1.2.4")
    build(package="dev.synanc.reader.probe")
    reject("a different Android package")
    build(major='android:versionCodeMajor="1"')
    reject("a build number with high bits set")
    build(debug="true")
    reject("a debuggable build")


def check_releases(work, options):
    old = work / "previous"
    old.mkdir()
    extract_baseline(old)
    current = work / "current"
    files = subprocess.check_output([
        "git", "ls-files", "-z", "--", "Cargo.toml", "Cargo.lock", "android", "pairing", "src",
    ], cwd=ROOT)
    for name in files.decode().split("\0"):
        if name:
            (current / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(ROOT / name, current / name)
    for project in (old, current):
        shutil.copy2(ROOT / "justfile", project)
        (project / "tools").mkdir()
        for name in ("adb.py", "reader.py"):
            shutil.copy2(ROOT / "tools" / name, project / "tools" / name)

    key = work / "signing key" / "reader.p12"
    env = dict(os.environ, SYNANC_SIGNING_KEY=str(key))
    password = secrets.token_urlsafe(32) + "\n"
    subprocess.run(["just", "signing-key"], cwd=current, env=env, check=True, text=True, input=password * 2)
    if key.stat().st_mode & 0o077:
        raise AssertionError("The disposable signing key is not private")

    certificate = subprocess.run([
        "keytool", "-exportcert", "-keystore", key, "-alias", "synanc",
    ], check=True, input=password.encode(), stdout=subprocess.PIPE).stdout
    expected = sha256(certificate).hexdigest()
    for project in (old, current):
        if project == current:
            # Existing single-key stores may use a different alias, including Gradle's debug alias.
            subprocess.run([
                "keytool", "-changealias", "-keystore", key, "-alias", "synanc", "-destalias", "AndroidDebugKey",
            ], check=True, text=True, input=password)
        subprocess.run(["just", "apk", *options], cwd=project, env=env, check=True, text=True, input=password)
        if signer_digest(project / "target/synanc-reader.apk") != expected:
            raise AssertionError(f"The {project.name} APK was not signed by the disposable key")
    print("Both APKs verified against the disposable signing certificate.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", help="Use cached build dependencies")
    options = ["--offline"] if parser.parse_args().offline else []
    with tempfile.TemporaryDirectory() as work:
        check_manifest_rejections(Path(work))
        check_releases(Path(work), options)
