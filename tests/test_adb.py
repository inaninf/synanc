"""Exercise reader selection with two simulated devices. Never invoke the host ADB server."""

from hashlib import sha256
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

from tools import reader


class ConnectionTest(unittest.TestCase):
    address = "192.0.2.8:37123"
    apk = b"PK\x03\x04\x00\n\xff" * 20000

    def setUp(self):
        self.transport = "41"
        self.owner = "first"
        self.result = "Success"
        self.guard = None
        self.installed = False
        self.listing = None
        self.before_package = None
        self.building = None
        self.verifying = None
        self.selectors = []
        self.connects = []

        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.patch(reader, "ROOT", self.root)
        self.patch(reader, "build_release", self.build)
        self.patch(reader, "signer_digest", lambda apk: "same key")
        self.popen = subprocess.Popen
        self.patch(subprocess, "Popen", self.open_shell)
        self.patch(subprocess, "run", self.run_adb)

    def patch(self, module, name, value):
        replacement = patch.object(module, name, value)
        replacement.start()
        self.addCleanup(replacement.stop)

    def open_shell(self, command, **kwargs):
        self.assertNotIn("ANDROID_SERIAL", kwargs["env"])
        if command[1] == "-s":
            self.assertEqual(command, ["adb", "-s", self.address, "shell", "-T", "cat"])
            self.guard = self.popen(["cat"], **kwargs)
            return self.guard

        if self.before_package:
            self.before_package()
        self.assertEqual(command[:2], ["adb", "-t"])
        self.assertEqual(command[3:5], ["shell", "-T"])
        if command[2] != self.transport:
            return self.popen(["false"], **kwargs)

        # Execute the actual handshake with pipes and a test-only Android cmd executable.
        receiver = self.root / self.owner
        receiver.mkdir(exist_ok=True)
        commands = Path(__file__).resolve().parent / "fake_android"
        kwargs["env"].update(PATH=f"{commands}:/bin:/usr/bin", RECEIVER=str(receiver), INSTALL_RESULT=self.result)
        return self.popen(["sh", "-c", command[5]], **kwargs)

    def check_install(self, owner, mode):
        self.assertEqual((self.root / owner / "received.apk").read_bytes(), self.apk)
        expected = f"package install {mode} --user 10 -S {len(self.apk)}\n"
        self.assertEqual((self.root / owner / "commands").read_text(), expected)

    def check_no_package_command(self):
        self.assertEqual(list(self.root.glob("*/commands")), [])
        self.assertEqual(list(self.root.glob("*/received.apk")), [])

    def reconnect(self, transport):
        if self.guard:
            self.guard.kill()
            self.guard.wait(timeout=5)
        self.owner = "second"
        self.transport = transport

    def build(self, work, offline):
        self.assertTrue(offline)
        if self.building:
            self.building()
        apk = work / "reader.apk"
        apk.write_bytes(self.apk)
        return reader.Release(apk, "0.2", 2, "same key")

    def run_adb(self, command, **kwargs):
        def response(text="", status=0):
            return subprocess.CompletedProcess(command, status, stdout=text, stderr="")

        self.assertEqual(command[0], "adb")
        self.assertNotIn("ANDROID_SERIAL", kwargs.get("env", {}))
        if command[-2:] == ["connect", self.address]:
            self.assertGreater(kwargs["timeout"], 0)
            self.connects.append(self.address)
            return response("connected")
        if command[1:] == ["devices", "-l"]:
            if self.listing is not None:
                return response(self.listing)
            return response(
                f"List of devices attached\n{self.address}0 device transport_id:40\n"
                f"{self.address} device product:reader transport_id:{self.transport}\n"
            )

        selector, target, *args = command[1:]
        self.selectors.append((selector, target))
        if selector == "-t" and target != self.transport:
            return response("no device with that transport", status=1)
        self.assertEqual(selector, "-t")
        if args == ["shell", "getprop", "ro.kernel.qemu"]:
            return response("0")
        if args == ["shell", "am", "get-current-user"]:
            return response("10")
        if args[:4] == ["shell", "pm", "list", "packages"]:
            received = (self.root / self.owner / "received.apk").exists()
            if not self.installed and not received:
                return response()
            code = 2 if received else 1
            return response(f"package:/data/app/base.apk=dev.synanc.reader versionCode:{code}")
        if args[0] == "pull":
            Path(args[-1]).write_bytes(b"old")
            return response()
        if args == ["shell", "sha256sum", "/data/app/base.apk"]:
            digest = sha256((self.root / self.owner / "received.apk").read_bytes()).hexdigest()
            if self.verifying:
                self.verifying()
            return response(digest)
        self.fail(f"Unexpected ADB command {command}")

    def invoke(self, action):
        with patch("sys.argv", ["reader", action, self.address, "--offline"]), \
                patch.dict(os.environ, HOME=str(self.root), ANDROID_SERIAL="unrelated-device"):
            reader.main()

    def test_wireless_update_connects_and_checks_the_installation_before_building(self):
        self.building = lambda: self.fail("Built an update for an empty device")
        with self.assertRaisesRegex(RuntimeError, "No reader installed"):
            self.invoke("update")
        self.assertEqual(self.connects, [self.address])
        self.assertIsNotNone(self.guard.poll())

    def test_unusable_or_ambiguous_listings_fail_before_preflight(self):
        row = f"{self.address} device transport_id:41"
        for listing in (
            "", f"{self.address}0 device transport_id:41", f"{self.address} offline transport_id:41",
            row + "\n" + row, f"{self.address} device", row + " transport_id:42",
            row + "\nemulator-5556 device transport_id:41",
            f"{self.address} device transport_id:0", f"{self.address} device transport_id:18446744073709551616",
            f"{self.address} device transport_id:41oops",
        ):
            self.listing = listing
            with self.subTest(listing=listing), self.assertRaises(RuntimeError):
                self.invoke("install")
            self.assertIsNotNone(self.guard.poll())
        self.assertEqual(self.selectors, [])

    def test_unresponsive_connection_stops_before_preflight_and_closes_the_shell(self):
        with patch("tools.adb.select.select", return_value=([], [], [])), self.assertRaisesRegex(
            RuntimeError, "reconnect and retry"
        ):
            self.invoke("install")
        self.assertEqual(self.selectors, [])
        self.assertIsNotNone(self.guard.poll())

    def test_replaced_endpoint_during_signing_requires_a_fresh_command(self):
        self.building = lambda: self.reconnect("42")
        with self.assertRaisesRegex(RuntimeError, "connection"):
            self.invoke("install")
        self.check_no_package_command()
        self.building = None
        self.invoke("install")
        self.check_install("second", "-R")
        self.assertEqual(self.connects, [self.address, self.address])
        self.assertEqual(set(self.selectors), {("-t", "41"), ("-t", "42")})
        self.assertIsNotNone(self.guard.poll())

    def test_reconnecting_with_the_same_transport_id_cannot_redirect_an_update(self):
        self.installed = True
        self.building = lambda: self.reconnect("41")
        with self.assertRaisesRegex(RuntimeError, "connection"):
            self.invoke("update")
        self.check_no_package_command()

    def test_replacement_as_the_upload_opens_never_receives_a_package(self):
        self.installed = True
        for replacement in ("41", "42"):
            self.before_package = lambda: self.reconnect(replacement)
            with self.subTest(transport=replacement), self.assertRaisesRegex(RuntimeError, "connection"):
                self.invoke("update")
            self.check_no_package_command()
            self.assertEqual(set(self.selectors), {("-t", "41")})
            self.owner = "first"

    def test_probe_cleanup_cannot_uninstall_from_a_replacement(self):
        self.before_package = lambda: self.reconnect("41")
        with reader.Device(self.address).session() as device:
            with self.assertRaisesRegex(RuntimeError, "connection"):
                device.uninstall("dev.synanc.reader.probe", "10")
        self.check_no_package_command()

    def test_second_install_is_refused_during_final_checksum(self):
        other = Mock(serial=self.address)
        other.current_user.return_value = "10"

        def compete():
            with self.assertRaisesRegex(RuntimeError, "Another reader install"):
                reader.install_release(other, self.build(self.root, True), True, "10")

        self.verifying = Mock(side_effect=compete)
        self.invoke("install")
        self.verifying.assert_called_once()
        other.install.assert_not_called()
        self.check_install("first", "-R")

    def test_connection_loss_during_the_final_checksum_does_not_report_success(self):
        self.verifying = lambda: self.reconnect("41")
        with self.assertRaisesRegex(RuntimeError, "connection"):
            self.invoke("install")
        self.check_install("first", "-R")
        self.assertFalse((self.root / "second").exists())

    def test_disconnect_during_a_failed_command_reports_how_to_retry(self):
        def disconnect(command, **kwargs):
            self.reconnect("41")
            return subprocess.CompletedProcess(command, 255, stdout="", stderr="")

        with reader.Device(self.address).session() as device:
            with patch.object(subprocess, "run", disconnect), self.assertRaisesRegex(
                RuntimeError, "reconnect and retry"
            ):
                device.current_user()

    def test_disconnect_during_upload_reports_how_to_retry_without_resending(self):
        def disconnect(process, data, timeout):
            process.stdin.write(data[:256])
            self.reconnect("41")
            process.kill()
            process.wait(timeout=5)
            return b"", None

        with patch.object(self.popen, "communicate", disconnect), self.assertRaisesRegex(
            RuntimeError, "reconnect and retry"
        ):
            self.invoke("install")
        self.assertFalse((self.root / "second").exists())
        self.assertEqual(self.connects, [self.address])

    def test_emulator_never_connects_to_a_wireless_address(self):
        self.address = "emulator-5556"
        with reader.Device(self.address).session(connect=True) as device:
            device.uninstall("dev.synanc.reader.probe", "10")
        self.assertEqual(self.connects, [])
        commands = (self.root / "first" / "commands").read_text()
        self.assertEqual(commands, "package uninstall --user 10 dev.synanc.reader.probe\n")

    def test_normal_update_uses_one_transport_including_verification(self):
        self.installed = True
        self.invoke("update")
        self.check_install("first", "-r")
        self.assertEqual(set(self.selectors), {("-t", "41")})
        self.assertIsNotNone(self.guard.poll())

    def test_package_manager_rejection_is_not_retried(self):
        self.result = "Failure [rejected]"
        with self.assertRaisesRegex(RuntimeError, "rejected"):
            self.invoke("install")
        self.check_install("first", "-R")
