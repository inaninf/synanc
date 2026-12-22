"""ADB operations scoped to an explicitly selected emulator or wireless reader."""

from ipaddress import IPv4Address
import re
import subprocess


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


class Device:
    def __init__(self, serial):
        if not (is_emulator(serial) or is_wireless(serial)):
            raise ValueError("Specify the wireless debugging IP:PORT or an emulator-PORT serial.")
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

    def current_user(self):
        emulated = self.adb("shell", "getprop", "ro.kernel.qemu") == "1"
        if emulated != is_emulator(self.serial):
            raise RuntimeError("The selected device does not match the requested device type")
        user = self.adb("shell", "am", "get-current-user")
        if not re.fullmatch(r"[0-9]+", user):
            raise RuntimeError("Could not identify the current Android user")
        return user
