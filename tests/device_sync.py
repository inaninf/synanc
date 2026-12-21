"""Run a synthetic sync against one selected Android emulator or wireless reader."""

import argparse
from contextlib import ExitStack, contextmanager
from hashlib import sha256
from ipaddress import IPv4Address, IPv4Network
from pathlib import Path
import re
import select
import subprocess
import sys
import tempfile
import time


ROOT = Path(__file__).resolve().parents[1]
SERVER = ROOT / "target/release/synanc"
APK = ROOT / "android/app/build/outputs/apk/probe/app-probe.apk"
PACKAGE = "dev.synanc.reader.probe"
NOTES = "Fiction/Shelf 0/Book 0.sdr/notes.txt"
SINGLE = "New Arrivals/One.epub"
MIB = 1024 * 1024


class Device:
    def __init__(self, serial):
        self.serial = serial

    def adb(self, *args, timeout=120, missing_ok=False):
        try:
            result = subprocess.run(
                ["adb", "-s", self.serial, *args], text=True, capture_output=True, timeout=timeout,
            )
        except subprocess.TimeoutExpired:
            raise RuntimeError(f"adb {args[0]} timed out") from None
        if missing_ok and result.returncode == 1 and not result.stdout.strip() and not result.stderr.strip():
            return ""
        if result.returncode:
            detail = result.stderr.strip() or result.stdout.strip()
            raise RuntimeError(f"adb {args[0]} failed. {detail}")
        return result.stdout.strip()

    @contextmanager
    def installed(self):
        emulated = self.adb("shell", "getprop", "ro.kernel.qemu") == "1"
        if emulated != self.serial.startswith("emulator-"):
            raise RuntimeError("The selected device does not match the requested device type")
        user = self.adb("shell", "am", "get-current-user")
        if not user.isdecimal():
            raise RuntimeError("Could not identify the current Android user")
        if self.adb("shell", "pm", "path", "--user", user, PACKAGE, missing_ok=True):
            raise RuntimeError(f"{PACKAGE} already exists. Refusing to replace it.")
        # -R rejects a replacement even if a second invocation raced the preflight.
        result = self.adb("install", "-R", "--user", user, str(APK))
        if "Success" not in result:
            raise RuntimeError(f"Probe installation failed. {result}")
        try:
            yield user
        finally:
            result = self.adb("shell", "pm", "uninstall", "--user", user, PACKAGE)
            if "Success" not in result:
                raise RuntimeError(f"Could not remove {PACKAGE}. {result}")

    @contextmanager
    def tunnel(self, port):
        endpoint = f"tcp:{port}"
        self.adb("reverse", "--no-rebind", endpoint, endpoint)
        try:
            yield
        finally:
            self.adb("reverse", "--remove", endpoint)

    def sync(self, user, phase, storage, **extras):
        args = ["shell", "am", "instrument", "--user", user, "-w", "-r"]
        for key, value in dict(phase=phase, storage=storage, **extras).items():
            args.extend(["-e", key, str(value)])
        output = self.adb(*args, f"{PACKAGE}/dev.synanc.reader.SyncProbe", timeout=1800)
        report = dict(re.findall(r"^INSTRUMENTATION_RESULT: (\w+)=(.+)$", output, re.M))
        if "INSTRUMENTATION_CODE: -1" not in output.splitlines() or "tree" not in report:
            error = report.get("failure", "No probe result returned. Check that the device is still connected.")
            raise RuntimeError(f"{phase} failed. {error}")
        tree = report.pop("tree")
        return tree, {key: int(value) for key, value in report.items()}


@contextmanager
def running(command, log):
    with log.open("wb") as stderr, subprocess.Popen(
        command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=stderr,
    ) as process:
        try:
            yield process
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()


def wait_for_port(process, log, prefix):
    marker = prefix.encode("ascii")
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline and process.poll() is None:
        # The server can still be writing the port or a multibyte character.
        for line in log.read_bytes().splitlines(keepends=True):
            if line.startswith(marker) and line.endswith(b"\n"):
                return int(line.removeprefix(marker))
        time.sleep(0.05)
    raise RuntimeError(f"Could not start {log.stem}. {log.read_text(errors='replace').strip()}")


def book(i):
    return f"Fiction/Shelf {i % 10}/Book {i}.epub"


def write(root, name, data):
    path = root / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def tree_digest(root):
    # Independent of the server manifest and of the reader's SQLite index.
    files = {NOTES: sha256(b"reader note").hexdigest()}
    for path in root.rglob("*"):
        if path.is_file():
            files[path.relative_to(root).as_posix()] = sha256(path.read_bytes()).hexdigest()
    digest = sha256()
    for name, checksum in sorted(files.items()):
        digest.update(f"{checksum} {name}\n".encode())
    return digest.hexdigest()


def exercise(device, user, args, library, pairing, digits):
    storage = "removable" if args.removable else "primary"

    def check(
        phase, *, downloaded=0, adopted=0, moved=0, removed=0, verified=0, received=0, expected_tree=None,
    ):
        print(f"{phase} ...", flush=True)
        setup = {}
        if phase == "adopt":
            setup = dict(books=args.books, address=pairing, digits=digits)
        tree, result = device.sync(user, phase, storage, **setup)
        if tree != (expected_tree or tree_digest(library)):
            raise RuntimeError(f"{phase} changed the wrong files or bytes")
        if phase == "stop":
            received = result["received"]
            if not 0 < received < MIB:
                raise RuntimeError("Cancellation did not interrupt a partial download")
        expected = dict(
            downloaded=downloaded, adopted=adopted, moved=moved, removed=removed,
            verified=verified, received=received,
        )
        for key, value in expected.items():
            if result.get(key) != value:
                raise RuntimeError(f"{phase} expected {key}={value}, got {result.get(key)}")
        print(f"  verified {verified} B, received {received} B")
        steps = ("MANIFEST", "VERIFY", "DOWNLOAD", "FILES", "INDEX")
        print("  " + ", ".join(f"{key.lower()} {result[key]} ms" for key in steps), flush=True)

    check("adopt", adopted=args.books, verified=args.books * 1024)
    check("warm")
    write(library, SINGLE, b"x" * MIB)
    check("single", downloaded=1, received=MIB)

    count = args.batch // 4
    for i in range(count):
        target = library / f"Collected Works/Volume {i // 10}/Renamed {i}.epub"
        target.parent.mkdir(parents=True, exist_ok=True)
        (library / book(i)).rename(target)
        write(library, book(i + count), f"edition {i}".encode().ljust(1024, b"!"))
        (library / book(i + 2 * count)).unlink()
        write(library, f"New Arrivals/Series {i // 10}/New {i}.epub", f"new {i}".encode().ljust(2048, b"."))
    # The reader verifies each move twice and checks same-size replacements before fetching them.
    check(
        "mixed", downloaded=2 * count, moved=count, removed=count,
        verified=count * 3072, received=count * 3072,
    )

    before = tree_digest(library)
    write(library, SINGLE, b"y" * MIB)
    (library / "New Arrivals/Series 0/New 0.epub").unlink()
    check("stop", expected_tree=before, verified=MIB)
    check("retry", downloaded=1, removed=1, verified=MIB, received=MIB)
    check("final")


def run(args):
    if not APK.is_file() or not SERVER.is_file():
        raise RuntimeError("Build the release server and assembleProbe first")
    device = Device(args.emulator or args.wireless)
    host = str(args.wifi_host or "127.0.0.1")
    with tempfile.TemporaryDirectory(prefix="synanc-") as directory, ExitStack() as stack:
        root = Path(directory)
        library = root / "source"
        for i in range(args.books):
            write(library, book(i), f"book {i}".encode().ljust(1024, b"."))
        user = stack.enter_context(device.installed())
        state = ["--state-dir", root / "state", "--listen"]
        log = root / "server.log"
        server = stack.enter_context(running([SERVER, library, *state, f"{host}:0"], log))
        port = wait_for_port(server, log, f"Listening on https://{host}:")
        if not args.wifi_host:
            stack.enter_context(device.tunnel(port))

        log = root / "pairing.log"
        pair = stack.enter_context(running([SERVER, "pairing", *state, f"{host}:{port}"], log))
        temporary = wait_for_port(pair, log, f"Pairing address: {host}:")
        if not select.select([pair.stdout], [], [], 5)[0]:
            raise RuntimeError("Pairing did not produce a code")
        digits = pair.stdout.readline().strip().decode("ascii")
        if not re.fullmatch("[0-9]{8}", digits):
            raise RuntimeError("Invalid pairing code")
        if not args.wifi_host:
            stack.enter_context(device.tunnel(temporary))
        exercise(device, user, args, library, f"{host}:{temporary}", digits)
    print("All phases passed. Test app and temporary server removed.")


def arguments(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--emulator", metavar="emulator-PORT", help="running emulator serial")
    target.add_argument("--wireless", metavar="IP:PORT", help="already connected wireless ADB serial")
    parser.add_argument("--wifi-host", type=IPv4Address, help="bind to this LAN address instead of using ADB reverse")
    parser.add_argument("--removable", action="store_true", help="require mounted removable storage")
    parser.add_argument("--books", type=int, default=24, help="number of seed books (default 24, maximum 5000)")
    parser.add_argument("--batch", type=int, default=16, help="mixed update size (default 16, maximum 1000)")
    args = parser.parse_args(argv)
    if args.emulator is not None and not re.fullmatch(r"emulator-[0-9]+", args.emulator):
        parser.error("expected an explicit emulator serial")
    if args.wireless is not None:
        host, _, port = args.wireless.partition(":")
        try:
            IPv4Address(host)
        except ValueError:
            parser.error("expected an IPv4 wireless ADB serial")
        if not re.fullmatch(r"[0-9]{1,5}", port) or not 1 <= int(port) <= 65535:
            parser.error("expected an IPv4 wireless ADB serial with a port")
    lan = ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
    if args.wifi_host and not any(args.wifi_host in IPv4Network(prefix) for prefix in lan):
        parser.error("--wifi-host must specify one private LAN IPv4 address")
    if not 1 <= args.books <= 5000:
        parser.error("books must be between 1 and 5000")
    if not 8 <= args.batch <= 1000 or args.batch % 4 or args.batch * 3 // 4 > args.books:
        parser.error("batch must be a multiple of 4 from 8 to 1000, with at least 3 seed books per 4 changes")
    return args


if __name__ == "__main__":
    try:
        run(arguments())
    except (OSError, RuntimeError) as error:
        sys.exit(str(error))
