"""Test signing and device selection without using a real key or ADB connection."""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import ANY, Mock, call, patch

from tools import reader


class SigningTest(unittest.TestCase):
    def test_signing_key_must_be_outside_checkout(self):
        for value in ("reader.p12", str(reader.ROOT / "android/reader.p12")):
            with patch.dict(os.environ, SYNANC_SIGNING_KEY=value), self.assertRaises(RuntimeError):
                reader.signing_key()

    def test_never_replace_existing_or_concurrently_created_key(self):
        with tempfile.TemporaryDirectory() as directory:
            key = Path(directory) / "reader.p12"

            def simultaneous_setup(command, check):
                self.assertTrue(check)
                self.assertIn("PKCS12", command)
                Path(command[command.index("-keystore") + 1]).write_bytes(b"second")
                key.write_bytes(b"first")

            with patch("subprocess.run", side_effect=simultaneous_setup) as keytool:
                with self.assertRaises(FileExistsError):
                    reader.create_key(key)
                with self.assertRaisesRegex(RuntimeError, "Refusing to replace"):
                    reader.create_key(key)
                keytool.assert_called_once()
            self.assertEqual(key.read_bytes(), b"first")

    def test_build_does_not_generate_a_missing_key(self):
        with tempfile.TemporaryDirectory() as directory:
            key = Path(directory) / "missing.p12"
            with patch.dict(os.environ, SYNANC_SIGNING_KEY=str(key)), patch("subprocess.run") as run:
                with self.assertRaisesRegex(RuntimeError, "Restore"):
                    reader.build_release(Path(directory), offline=True)
                run.assert_not_called()

    def test_only_matching_builds_are_signed_published_or_installed(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            release = root / "release"
            release.mkdir()
            name = "app-release-unsigned.apk"
            unsigned = release / name
            unsigned.write_text("dev.synanc.reader 3")
            (release / "output-metadata.json").write_text(json.dumps({
                "applicationId": reader.PACKAGE, "variantName": "release",
                "elements": [{"outputFile": name, "type": "SINGLE", "versionName": "0.3", "versionCode": 3}],
            }))
            key = root / "dummy.p12"
            key.touch()
            published = root / "target/synanc-reader.apk"
            published.parent.mkdir()
            published.write_bytes(b"previous release")

            def run(command, **kwargs):
                tool = Path(command[0]).name
                if tool == "gradlew":
                    return subprocess.CompletedProcess(command, 0)
                if tool == "apksigner" and command[1] == "sign":
                    candidate = Path(command[-1])
                    self.assertFalse(candidate.samefile(unsigned), "Signing the shared Gradle output")
                    self.assertEqual(candidate.read_text(), "dev.synanc.reader 3", "Signing the wrong APK")
                    # The signature alone must not authorize a different build.
                    candidate.write_text("dev.synanc.reader 2")
                    return subprocess.CompletedProcess(command, 0)
                if tool == "aapt2":
                    package, code = Path(command[-1]).read_text().split()
                    if command[2] == "badging":
                        output = f"package: name='{package}' versionCode='{code}' versionName='0.3'\n"
                    else:
                        self.assertEqual(command[2], "xmltree")
                        output = f"A: android:versionCode(0x0101021b)={code}"
                    return subprocess.CompletedProcess(command, 0, stdout=output)
                self.fail(f"Unexpected command {command}")

            device = Mock()
            device.serial = "emulator-5556"
            device.current_user.return_value = "0"
            installed = "package:/data/app/reader/base.apk=dev.synanc.reader versionCode:2"
            with patch.multiple(
                reader, ROOT=root, RELEASE=release, Device=Mock(return_value=device),
                signing_key=Mock(return_value=key), signer_digest=Mock(return_value="same signer"),
            ), patch.dict(os.environ, ANDROID_HOME=str(root)), patch("subprocess.run", side_effect=run):
                for args in (["apk"], ["install", device.serial], ["update", device.serial]):
                    device.adb.return_value = installed if args[0] == "update" else ""
                    with self.subTest(args=args), patch("sys.argv", ["reader", *args]):
                        with self.assertRaisesRegex(RuntimeError, "APK manifest"):
                            reader.main()
                        self.assertEqual(published.read_bytes(), b"previous release")
                        self.assertFalse(any(c.args[0] == "install" for c in device.adb.call_args_list))

                unsigned.write_text("dev.synanc.reader.probe 3")
                with patch("sys.argv", ["reader", "apk"]), self.assertRaisesRegex(RuntimeError, "APK manifest"):
                    reader.main()


class UpdateTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        apk = Path(work.name) / "reader.apk"
        apk.write_bytes(b"new")
        self.release = reader.Release(apk, "0.2.0", 2, "same signer")
        self.device = reader.Device("emulator-5556")
        self.device.adb = Mock()
        self.path = "/data/app/~~abc=/dev.synanc.reader-abc==/base.apk"
        self.probe = f"package:{self.path}=dev.synanc.reader.probe versionCode:1"
        self.old = f"package:{self.path}=dev.synanc.reader versionCode:1"
        self.new = f"package:{self.path}=dev.synanc.reader versionCode:2"
        self.digest = reader.sha256(b"new").hexdigest()

    def install(self, *responses, update=True):
        self.device.adb.side_effect = ["1", "10", *responses]
        reader.install_release(self.device, self.release, update, "10")

    def test_only_explicit_wireless_or_emulator_serials(self):
        for serial in ("", "USB123", "0.0.0.0:5555", "192.168.1.1", "192.168.1.1:0", "emulator-1;id"):
            with self.subTest(serial=serial), self.assertRaises(ValueError):
                reader.Device(serial)
        target = "192.168.1.10:42421"
        with patch("subprocess.run") as run:
            run.return_value.returncode = 0
            reader.Device(target).adb("shell", "getprop", "ro.kernel.qemu")
            self.assertEqual(run.call_args.args[0][:3], ["adb", "-s", target])

    def test_wireless_update_connects_to_the_selected_address_before_building(self):
        target = "192.168.1.10:42421"
        with patch("sys.argv", ["reader", "update", target, "--offline"]), \
                patch.object(reader.Device, "adb", side_effect=["connected", "0", "10", ""]) as adb, \
                patch.object(reader, "build_release") as build:
            with self.assertRaisesRegex(RuntimeError, "No reader installed"):
                reader.main()
            self.assertEqual(adb.call_args_list[0], call("connect", target, timeout=20))
            build.assert_not_called()

    def test_refuse_wrong_device_ambiguous_package_or_downgrade(self):
        invalid = [
            "", self.probe, "unknown", self.old + "\n" + self.new,
            self.old.replace("abc=", "abc;"), self.old.replace("versionCode:1", "versionCode:3"),
        ]
        for response in invalid:
            with self.subTest(response=response), self.assertRaises(RuntimeError):
                self.install(response)
        with self.assertRaises(RuntimeError):
            self.install(self.old, update=False)
        for responses in (["0"], ["1", "12"]):
            self.device.adb.side_effect = responses
            with self.assertRaises(RuntimeError):
                reader.install_release(self.device, self.release, True, "10")
        self.assertTrue(all(c.args[0] == "shell" for c in self.device.adb.call_args_list))

    def test_mismatched_signer_stops_before_installation(self):
        with patch.object(reader, "signer_digest", return_value="other signer"):
            with self.assertRaisesRegex(RuntimeError, "Different signing key"):
                self.install(self.old, "pulled")
        self.assertEqual(self.device.adb.call_args.args[:2], ("pull", self.path))

    def test_install_rejects_replacement_even_with_probe_present(self):
        self.install(self.probe, "Success", self.new, self.digest, update=False)
        self.device.adb.assert_any_call("install", "-R", "--user", "10", str(self.release.apk))

    @patch.object(reader, "signer_digest", return_value="same signer")
    def test_repeated_build_number_requires_identical_apk(self, _):
        def pull(old):
            def respond(*args):
                if args[0] == "pull":
                    Path(args[2]).write_bytes(old)
                    return ""
                return {"getprop": "1", "am": "10", "pm": self.new}[args[1]]
            return respond

        self.device.adb.side_effect = pull(b"new")
        reader.install_release(self.device, self.release, True, "10")
        self.device.adb.side_effect = pull(b"changed")
        with self.assertRaisesRegex(RuntimeError, "Increase versionCode"):
            reader.install_release(self.device, self.release, True, "10")
        self.assertFalse(any(c.args[0] == "install" for c in self.device.adb.call_args_list))

    @patch.object(reader, "signer_digest", return_value="same signer")
    def test_update_checks_both_version_and_contents(self, _):
        for version, checksum in [(self.old, self.digest), (self.new, "wrong")]:
            with self.assertRaises(RuntimeError):
                self.install(self.old, "pulled", "Success", version, checksum)
        self.install(self.old, "pulled", "Success", self.new, self.digest)
        installs = [c for c in self.device.adb.call_args_list if c.args[0] == "install"]
        self.assertEqual(installs, [call("install", "-r", "--user", "10", str(self.release.apk))] * 3)

    @patch.object(reader, "signer_digest", return_value="same signer")
    def test_android_rejection_never_triggers_retry_or_uninstall(self, _):
        with self.assertRaisesRegex(RuntimeError, "rejected"):
            self.install(self.old, "pulled", "Failure [rejected]")
        self.assertEqual(self.device.adb.call_args.args[0], "install")

    @patch.object(reader, "signer_digest", return_value="same signer")
    def test_retry_after_a_lost_connection_applies_an_update_once(self, _):
        for failure in ("before install", "after install", "during verification"):
            with self.subTest(failure=failure):
                self.check_interrupted_update(failure)

    def check_interrupted_update(self, failure):
        updated = False
        retry = False
        new_path = "/data/app/updated/base.apk"

        def disconnect(stage):
            if not retry and stage == failure:
                raise RuntimeError("connection lost")

        def adb(*args):
            nonlocal updated
            if args == ("shell", "getprop", "ro.kernel.qemu"):
                return "1"
            if args == ("shell", "am", "get-current-user"):
                return "10"
            if args[:4] == ("shell", "pm", "list", "packages"):
                return self.new.replace(self.path, new_path) if updated else self.old
            if args[0] == "pull":
                self.assertEqual(args[1], new_path if updated else self.path)
                Path(args[2]).write_bytes(b"new" if updated else b"old")
                return ""
            if args == ("install", "-r", "--user", "10", str(self.release.apk)):
                self.assertFalse(updated, "Reinstalled an update that Android already applied")
                disconnect("before install")
                updated = True
                disconnect("after install")
                return "Success"
            if args == ("shell", "sha256sum", new_path):
                disconnect("during verification")
                return self.digest
            self.fail(f"Unexpected device command {args}")

        self.device.adb.side_effect = adb
        with self.assertRaisesRegex(RuntimeError, "connection lost"):
            reader.install_release(self.device, self.release, True, "10")
        self.assertEqual(updated, failure != "before install")

        self.device.adb.reset_mock()
        retry = True
        reader.install_release(self.device, self.release, True, "10")
        expected_path = self.path if failure == "before install" else new_path
        self.device.adb.assert_any_call("pull", expected_path, ANY)
        self.assertTrue(updated)
