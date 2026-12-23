"""ADB operations scoped to an explicitly selected emulator or wireless reader."""

from contextlib import contextmanager
from ipaddress import IPv4Address
import os
import re
import select
import shlex
import subprocess

DISCONNECTED = "Lost the original ADB connection. Check the device address, reconnect and retry."


def is_emulator(serial):
    return re.fullmatch(r"emulator-[0-9]+", serial) is not None


def is_wireless(serial):
    host, _, port = serial.partition(":")
    try:
        address = IPv4Address(host)
    except ValueError:
        return False
    return (
        not address.is_unspecified and not address.is_multicast
        and re.fullmatch(r"[0-9]{1,5}", port) is not None and 1 <= int(port) <= 65535
    )


def _environment():
    env = os.environ.copy()
    env.pop("ANDROID_SERIAL", None)
    return env


def _run(selector, command, *args, timeout=120, missing_ok=False):
    try:
        result = subprocess.run(
            ["adb", *selector, command, *args], text=True, capture_output=True, timeout=timeout, env=_environment(),
        )
    except subprocess.TimeoutExpired:
        raise RuntimeError(f"adb {command} timed out") from None
    if missing_ok and result.returncode == 1 and not result.stdout.strip() and not result.stderr.strip():
        return ""
    if result.returncode:
        detail = result.stderr.strip() or result.stdout.strip()
        raise RuntimeError(f"adb {command} failed. {detail}")
    return result.stdout.strip()


def _transport_id(serial):
    listing = _run([], "devices", "-l", timeout=20)
    rows = [line.split() for line in listing.splitlines()]
    matches = [row for row in rows if row and row[0] == serial]
    if len(matches) != 1 or len(matches[0]) < 2 or matches[0][1] != "device":
        raise RuntimeError("Expected one connected ADB device at the selected address. Reconnect and retry.")
    fields = [field for field in matches[0] if field.startswith("transport_id:")]
    if len(fields) == 1 and sum(fields[0] in row for row in rows) == 1:
        match = re.fullmatch(r"transport_id:([1-9][0-9]{0,19})", fields[0])
        if match and int(match[1]) < 2**64:
            return match[1]
    raise RuntimeError("Cannot identify the selected ADB transport. Check Android Platform Tools and retry.")


@contextmanager
def _shell(selector, command):
    args = ["adb", *selector, "shell", "-T", command]
    with subprocess.Popen(
        args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, bufsize=0, env=_environment(),
    ) as stream:
        try:
            yield stream
        finally:
            stream.kill()


def _expect_newline(stream):
    if select.select([stream.stdout], [], [], 10)[0] and stream.stdout.read(1) == b"\n":
        return
    raise RuntimeError(DISCONNECTED)


def _ping(stream):
    try:
        stream.stdin.write(b"\n")
    except BrokenPipeError:
        raise RuntimeError(DISCONNECTED) from None
    _expect_newline(stream)


class Device:
    def __init__(self, serial):
        if not (is_emulator(serial) or is_wireless(serial)):
            raise ValueError("Specify the wireless debugging IP:PORT or an emulator-PORT serial.")
        self.serial = serial
        self._guard = None

    @contextmanager
    def session(self, *, connect=False):
        if self._guard is not None:
            raise RuntimeError("ADB session already open.")
        if connect and is_wireless(self.serial):
            _run([], "connect", self.serial, timeout=20)
        # A transport can reconnect with its old ID. An open shell cannot follow it.
        with _shell(["-s", self.serial], "cat") as shell:
            _ping(shell)
            self._transport = _transport_id(self.serial)
            self._guard = shell
            try:
                yield self
            finally:
                self._guard = None

    def _selector(self):
        if self._guard is None:
            raise RuntimeError("No active ADB session.")
        _ping(self._guard)
        return ["-t", self._transport]

    def adb(self, *args, timeout=120, missing_ok=False):
        selector = self._selector()
        try:
            return _run(selector, *args, timeout=timeout, missing_ok=missing_ok)
        finally:
            # A disconnect can leave ADB with a stale verification result or an empty error.
            _ping(self._guard)

    def install(self, apk, user, *, replace):
        data = apk.read_bytes()
        mode = "-r" if replace else "-R"
        self._package("install", mode, "--user", user, "-S", str(len(data)), data=data)

    def uninstall(self, package, user):
        self._package("uninstall", "--user", user, package)

    def _package(self, action, *args, data=b""):
        command = "echo && read -r start && echo && exec " + shlex.join(["cmd", "package", action, *args])
        with _shell(self._selector(), command) as stream:
            _expect_newline(stream)
            _ping(self._guard)
            # This newline lets Android run the package command. Send it only after the
            # original shell answers, then wait for the second echo before sending APK bytes.
            _ping(stream)
            try:
                output, _ = stream.communicate(data, timeout=120)
            except subprocess.TimeoutExpired:
                raise RuntimeError(f"Android {action} timed out. Check the device and retry.") from None
            finally:
                _ping(self._guard)
            result = output.decode(errors="replace").strip()
            if stream.returncode or "Success" not in result.splitlines():
                raise RuntimeError(f"Android {action} failed. {result}")

    def current_user(self):
        emulated = self.adb("shell", "getprop", "ro.kernel.qemu") == "1"
        if emulated != is_emulator(self.serial):
            raise RuntimeError("The selected device does not match the requested device type")
        user = self.adb("shell", "am", "get-current-user")
        if not re.fullmatch(r"[0-9]+", user):
            raise RuntimeError("Could not identify the current Android user")
        return user
