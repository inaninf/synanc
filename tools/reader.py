"""Build signed synanc reader releases using a local, encrypted Android keystore."""

import argparse
from contextlib import ExitStack
from dataclasses import dataclass
import fcntl
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

from tools.adb import Device

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "dev.synanc.reader"
RELEASE = ROOT / "android/app/build/outputs/apk/release"


def signing_directory():
    return Path.home() / ".config/synanc-signing"


def signing_key():
    default = signing_directory() / "reader.p12"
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
            "keytool", "-genkeypair", "-storetype", "PKCS12", "-keystore", new, "-alias", "synanc",
            "-keyalg", "RSA", "-keysize", "3072", "-validity", "10000", "-dname", "CN=synanc",
        ], check=True)
        new.chmod(0o600)
        os.link(new, key)
    print(f"Created {key}. Back up this file and store its password separately.")


def build_tool(name):
    sdk = os.environ.get("ANDROID_HOME")
    if not sdk:
        raise RuntimeError("Set ANDROID_HOME to your Android SDK directory.")
    return Path(sdk) / "build-tools/35.0.0" / name


def signer_digest(apk):
    result = subprocess.run(
        [build_tool("apksigner"), "verify", "--print-certs", apk], check=True, text=True, stdout=subprocess.PIPE,
    )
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


def check_release_manifest(apk, version, code):
    aapt = build_tool("aapt2")
    badging = subprocess.check_output([aapt, "dump", "badging", apk], text=True)
    package = re.match(
        r"package: name='([^'\r\n]+)' versionCode='([0-9]+)' versionName='([^'\r\n]+)'(?= |\r?\n|$)", badging,
    )
    if not package or package.groups() != (PACKAGE, str(code), version):
        raise RuntimeError("APK manifest does not match the reader release. Rebuild before installing.")
    if "application-debuggable" in badging.splitlines():
        raise RuntimeError("The APK manifest enables debugging. Build a release APK.")

    # Build Tools 35 omits the high half of Android's version code from the badging summary.
    tree = subprocess.check_output([aapt, "dump", "xmltree", "--file", "AndroidManifest.xml", apk], text=True)
    if ":versionCode(" not in tree or ":versionCodeMajor(" in tree:
        raise RuntimeError("Expected versionCode alone in the APK manifest.")


def sign_release(directory, key, output):
    metadata = json.loads((directory / "output-metadata.json").read_text())
    if metadata["applicationId"] != PACKAGE or metadata["variantName"] != "release":
        raise RuntimeError("Expected a synanc reader release build.")
    element, = metadata["elements"]
    if element["outputFile"] != "app-release-unsigned.apk" or element["type"] != "SINGLE":
        raise RuntimeError("Expected a single unsigned release APK.")
    version, code = element["versionName"], element["versionCode"]
    if type(code) is not int or code <= 0:
        raise RuntimeError("Expected a positive integer reader versionCode.")

    # A concurrent Gradle build can replace its outputs during the password prompt.
    # Sign only a checked private copy, then verify the exact bytes we will publish or install.
    shutil.copyfile(directory / element["outputFile"], output)
    check_release_manifest(output, version, code)
    subprocess.run([
        build_tool("apksigner"), "sign", "--ks", key, "--v4-signing-enabled", "false",
        "--debuggable-apk-permitted", "false", output,
    ], check=True)
    signer = signer_digest(output)
    check_release_manifest(output, version, code)
    return Release(output, version, code, signer)


def build_release(work, offline):
    key = signing_key()
    if not key.is_file():
        raise RuntimeError(f"Missing {key}. Restore it from backup or run 'just signing-key' for a first install.")
    command = ["./android/gradlew", "-p", "android", "assembleRelease"]
    if offline:
        command.append("--offline")
    subprocess.run(command, cwd=ROOT, check=True, stdin=subprocess.DEVNULL)
    return sign_release(RELEASE, key, work / "synanc-reader.apk")


def installed_reader(device, user):
    output = device.adb("shell", "pm", "list", "packages", "-f", "--show-versioncode", "--user", user, PACKAGE)
    # Android filters by substring, so the separate probe can appear here too.
    installed = None
    for line in output.splitlines():
        match = re.fullmatch(r"package:(/[a-zA-Z0-9._~/+=-]+)=([\w.]+) versionCode:([0-9]+)", line)
        if not match:
            raise RuntimeError("Unexpected Android package listing. Cannot verify the installed reader.")
        path, name, code = match.groups()
        if name == PACKAGE:
            if installed or not path.endswith("/base.apk"):
                raise RuntimeError("Cannot identify a unique installed reader APK.")
            installed = (path, int(code))
    return installed


def check_target(device, user, update):
    installed = installed_reader(device, user)
    if update and installed is None:
        raise RuntimeError("No reader installed for this user. Use 'just install-reader' for a first install.")
    if not update and installed is not None:
        raise RuntimeError("Reader already installed. Use 'just update-reader' to update it in place.")
    return installed


def install_release(device, release, update, user):
    # Share the lock across checkouts, reader addresses and copies of the signing key.
    # Keep the file in place so later callers always lock the same inode.
    directory = signing_directory()
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd = os.open(directory / "install.lock", os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "r+b") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise RuntimeError("Another reader install is in progress. Wait for it to finish and retry.") from None
        _install_locked(device, release, update, user)


def _install_locked(device, release, update, user):
    # Signing may have left a password prompt open for some time.
    if device.current_user() != user:
        raise RuntimeError("The active Android user changed during the build. Check the reader and retry.")
    installed = check_target(device, user, update)
    digest = sha256(release.apk.read_bytes()).hexdigest()
    if installed:
        path, code = installed
        if code > release.code:
            raise RuntimeError(f"Refusing to downgrade reader build {code} to {release.code}.")
        with tempfile.TemporaryDirectory() as work:
            previous = Path(work) / "installed.apk"
            device.adb("pull", path, str(previous))
            if signer_digest(previous) != release.signer:
                raise RuntimeError("Different signing key. Restore the original key and keep the app installed.")
            if code == release.code:
                if sha256(previous.read_bytes()).hexdigest() == digest:
                    print(f"Reader build {code} is already installed.")
                    return
                raise RuntimeError(f"Build {code} is installed with different contents. Increase versionCode.")

    # Android enforces the signature and downgrade checks again during replacement.
    device.install(release.apk, user, replace=update)
    after = installed_reader(device, user)
    if not after or after[1] != release.code:
        raise RuntimeError("Android reported success but the installed reader version could not be verified.")
    checksum = device.adb("shell", "sha256sum", after[0]).split()
    if not checksum or checksum[0] != digest:
        raise RuntimeError("The installed APK does not match the signed release. Check the reader before syncing.")
    print(f"Verified reader {release.version} (build {release.code}) on {device.serial}.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("signing-key", help="create the encrypted signing key once")
    for action, help_text in (
        ("apk", "build and sign a release APK"),
        ("install", "install the reader for the first time"),
        ("update", "update an existing reader in place"),
    ):
        command = commands.add_parser(action, help=help_text)
        if action != "apk":
            command.add_argument("serial", help="wireless debugging IP:PORT or emulator-PORT")
        command.add_argument("--offline", action="store_true", help="use cached dependencies")
    args = parser.parse_args()
    if args.action == "signing-key":
        create_key(signing_key())
        return

    with ExitStack() as stack:
        if args.action != "apk":
            device = stack.enter_context(Device(args.serial).session(connect=True))
            user = device.current_user()
            update = args.action == "update"
            check_target(device, user, update)

        target = ROOT / "target"
        target.mkdir(exist_ok=True)
        work = stack.enter_context(tempfile.TemporaryDirectory(dir=target))
        release = build_release(Path(work), args.offline)
        print(f"Verified reader {release.version} (build {release.code}), signer SHA-256 {release.signer}")
        if args.action == "apk":
            print(release.apk.replace(target / release.apk.name))
        else:
            install_release(device, release, update, user)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        sys.exit(f"{Path(error.cmd[0]).name} failed ({error.returncode}).")
    except (OSError, RuntimeError, ValueError, KeyError) as error:
        sys.exit(str(error))
