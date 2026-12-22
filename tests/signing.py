"""Build two signed releases in temporary checkouts without touching the user's key or APK."""

import argparse
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile

from compatibility import ROOT, extract_baseline

sys.path.insert(0, str(ROOT))
from tools.reader import signer_digest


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

    digests = []
    for project in (old, current):
        if project == current:
            # Existing single-key stores may use a different alias, including Gradle's debug alias.
            subprocess.run([
                "keytool", "-changealias", "-keystore", key, "-alias", "synanc", "-destalias", "AndroidDebugKey",
            ], check=True, text=True, input=password)
        subprocess.run(["just", "apk", *options], cwd=project, env=env, check=True, text=True, input=password)
        digests.append(signer_digest(project / "target/synanc-reader.apk"))
    if digests[0] != digests[1]:
        raise AssertionError("The two APKs have different signing identities")
    print("Both APKs verified with the same disposable signing identity.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", help="Use cached build dependencies")
    options = ["--offline"] if parser.parse_args().offline else []
    with tempfile.TemporaryDirectory() as work:
        check_releases(Path(work), options)
