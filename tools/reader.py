"""Build signed synanc reader releases using a local, encrypted Android keystore."""

import argparse
from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "dev.synanc.reader"
ALIAS = "synanc"
RELEASE = ROOT / "android/app/build/outputs/apk/release"


def signing_key():
    default = Path.home() / ".config/synanc-signing/reader.p12"
    key = Path(os.environ.get("SYNANC_SIGNING_KEY", default)).expanduser()
    if not key.is_absolute() or key.resolve().is_relative_to(ROOT) or key.is_symlink():
        raise RuntimeError("Choose an absolute SYNANC_SIGNING_KEY path outside the checkout, without a symlink.")
    return key


def create_key(key):
    if key.exists():
        raise RuntimeError(f"Refusing to replace {key}. Use the existing key for updates.")
    key.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    # keytool collects the password directly. Publish only a complete keystore,
    # without replacing another key created while the prompt was open.
    with tempfile.TemporaryDirectory(dir=key.parent) as work:
        new = Path(work) / "reader.p12"
        subprocess.run([
            "keytool", "-genkeypair", "-storetype", "PKCS12", "-keystore", new, "-alias", ALIAS,
            "-keyalg", "RSA", "-keysize", "3072", "-validity", "10000", "-dname", "CN=synanc",
        ], check=True)
        new.chmod(0o600)
        os.link(new, key)
    print(f"Created {key}. Back up this file and store its password separately.")


def apksigner():
    sdk = os.environ.get("ANDROID_HOME")
    if not sdk:
        raise RuntimeError("Set ANDROID_HOME to your Android SDK directory.")
    return Path(sdk) / "build-tools/35.0.0/apksigner"


def signer_digest(apk):
    result = subprocess.run([apksigner(), "verify", "--print-certs", apk],
                            check=True, text=True, stdout=subprocess.PIPE)
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]{64})$", result.stdout, re.M)
    if len(digests) != 1:
        raise RuntimeError("Expected a single APK signing certificate.")
    return digests[0].lower()


@dataclass(frozen=True)
class Release:
    apk: Path
    version: str
    code: int
    signer: str


def sign_release(directory, key, output):
    metadata = json.loads((directory / "output-metadata.json").read_text())
    if metadata["applicationId"] != PACKAGE or metadata["variantName"] != "release":
        raise RuntimeError("Expected a synanc reader release build.")
    element, = metadata["elements"]
    if element["outputFile"] != "app-release-unsigned.apk" or element["type"] != "SINGLE":
        raise RuntimeError("Expected a single unsigned release APK.")
    subprocess.run([
        apksigner(), "sign", "--ks", key, "--ks-key-alias", ALIAS, "--v4-signing-enabled", "false",
        "--out", output, directory / element["outputFile"],
    ], check=True)
    return Release(output, element["versionName"], element["versionCode"], signer_digest(output))


def build_release(work, offline):
    key = signing_key()
    if not key.is_file():
        raise RuntimeError(f"Missing {key}. Restore it from backup or run 'just signing-key' for a first install.")
    command = ["./android/gradlew", "-p", "android", "assembleRelease"]
    if offline:
        command.append("--offline")
    subprocess.run(command, cwd=ROOT, check=True, stdin=subprocess.DEVNULL)
    return sign_release(RELEASE, key, work / "synanc-reader.apk")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("signing-key", help="create the encrypted signing key once")
    apk = commands.add_parser("apk", help="build and sign a release APK")
    apk.add_argument("--offline", action="store_true", help="use cached dependencies")
    args = parser.parse_args()
    if args.action == "signing-key":
        create_key(signing_key())
        return

    target = ROOT / "target"
    target.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=target) as work:
        release = build_release(Path(work), args.offline)
        print(f"Verified reader {release.version} (build {release.code}), signer SHA-256 {release.signer}")
        print(release.apk.replace(target / release.apk.name))


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        sys.exit(f"{Path(error.cmd[0]).name} failed ({error.returncode}).")
    except (OSError, RuntimeError, ValueError, KeyError) as error:
        sys.exit(str(error))
