"""Test signing and device selection without using a real key or ADB connection."""

from contextlib import nullcontext
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from textwrap import dedent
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
            device.session.return_value = nullcontext(device)
            device.current_user.return_value = "0"
            installed = "package:/data/app/reader/base.apk=dev.synanc.reader versionCode:2"
            with patch.multiple(
                reader, ROOT=root, RELEASE=release, Device=Mock(return_value=device),
                signing_key=Mock(return_value=key), signer_digest=Mock(return_value="same signer"),
            ), patch.dict(os.environ, HOME=str(root), ANDROID_HOME=str(root)), patch("subprocess.run", side_effect=run):
                for args in (["apk"], ["install", device.serial], ["update", device.serial]):
                    device.adb.return_value = installed if args[0] == "update" else ""
                    with self.subTest(args=args), patch("sys.argv", ["reader", *args]):
                        with self.assertRaisesRegex(RuntimeError, "APK manifest"):
                            reader.main()
                        self.assertEqual(published.read_bytes(), b"previous release")
                        device.install.assert_not_called()

                unsigned.write_text("dev.synanc.reader.probe 3")
                with patch("sys.argv", ["reader", "apk"]), self.assertRaisesRegex(RuntimeError, "APK manifest"):
                    reader.main()


class UpdateTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        home = patch.dict(os.environ, HOME=work.name)
        home.start()
        self.addCleanup(home.stop)
        apk = Path(work.name) / "reader.apk"
        apk.write_bytes(b"new")
        self.release = reader.Release(apk, "0.2.0", 2, "same signer")
        self.device = reader.Device("emulator-5556")
        self.device.adb = Mock()
        self.device.install = Mock()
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
        with patch("subprocess.run") as run, self.assertRaisesRegex(RuntimeError, "No active ADB session"):
            reader.Device("192.168.1.10:42421").adb("shell", "getprop", "ro.kernel.qemu")
        run.assert_not_called()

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
        self.device.install.assert_not_called()

    def test_mismatched_signer_stops_before_installation(self):
        with patch.object(reader, "signer_digest", return_value="other signer"):
            with self.assertRaisesRegex(RuntimeError, "Different signing key"):
                self.install(self.old, "pulled")
        self.assertEqual(self.device.adb.call_args.args[:2], ("pull", self.path))
        self.device.install.assert_not_called()

    def test_competing_updates_cannot_replace_the_same_build_with_different_bytes(self):
        apk = self.release.apk.with_name("other.apk")
        apk.write_bytes(b"other")
        other = reader.Release(apk, self.release.version, self.release.code, self.release.signer)
        checkout = Path.home() / "second"
        tools = checkout / "tools"
        tools.mkdir(parents=True)
        for script in (reader.ROOT / "tools").glob("*.py"):
            shutil.copy(script, tools)

        def verify_while_competing(_):
            # The first updater has pulled build 1 but has not yet installed build 2.
            competitor = dedent("""\
                from pathlib import Path
                from unittest import TestCase
                from unittest.mock import Mock
                from tools import reader

                device = Mock(serial="192.0.2.8:37123")
                device.current_user.return_value = "10"
                release = reader.Release(Path.home() / "other.apk", "0.2.0", 2, "same signer")
                with TestCase().assertRaisesRegex(RuntimeError, "Another reader install"):
                    reader.install_release(device, release, True, "10")
                device.adb.assert_not_called()
                device.install.assert_not_called()
            """)
            subprocess.run(
                [sys.executable, "-E", "-B", "-S", "-c", competitor],
                cwd=checkout, check=True, timeout=10,
            )
            return self.release.signer

        with patch.object(reader, "signer_digest", side_effect=verify_while_competing):
            self.install(self.old, "pulled", self.new, self.digest)
        self.device.install.assert_called_once()

        # Once the first install finishes, a retry must inspect the new APK.
        def installed(*args):
            if args[0] == "pull":
                Path(args[2]).write_bytes(self.release.apk.read_bytes())
                return ""
            return self.new

        competing = Mock(serial=self.device.serial)
        competing.current_user.return_value = "10"
        competing.adb.side_effect = installed
        with patch.object(reader, "signer_digest", return_value=other.signer):
            with self.assertRaisesRegex(RuntimeError, "Increase versionCode"):
                reader.install_release(competing, other, True, "10")
        competing.install.assert_not_called()

    def test_install_rejects_replacement_even_with_probe_present(self):
        self.install(self.probe, self.new, self.digest, update=False)
        self.device.install.assert_called_once_with(self.release.apk, "10", replace=False)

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
        self.device.install.assert_not_called()

    @patch.object(reader, "signer_digest", return_value="same signer")
    def test_update_checks_both_version_and_contents(self, _):
        for version, checksum in [(self.old, self.digest), (self.new, "wrong")]:
            with self.assertRaises(RuntimeError):
                self.install(self.old, "pulled", version, checksum)
        self.install(self.old, "pulled", self.new, self.digest)
        self.assertEqual(self.device.install.call_args_list, [call(self.release.apk, "10", replace=True)] * 3)

    @patch.object(reader, "signer_digest", return_value="same signer")
    def test_android_rejection_never_triggers_retry_or_uninstall(self, _):
        self.device.uninstall = Mock()
        self.device.install.side_effect = RuntimeError("Failure [rejected]")
        with self.assertRaisesRegex(RuntimeError, "rejected"):
            self.install(self.old, "pulled")
        self.device.install.assert_called_once()
        self.device.uninstall.assert_not_called()
        self.assertFalse(any("uninstall" in call.args for call in self.device.adb.call_args_list))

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

        def install(apk, user, *, replace):
            nonlocal updated
            self.assertEqual((apk, user, replace), (self.release.apk, "10", True))
            self.assertFalse(updated, "Reinstalled an update that Android already applied")
            disconnect("before install")
            updated = True
            disconnect("after install")

        def adb(*args):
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
            if args == ("shell", "sha256sum", new_path):
                disconnect("during verification")
                return self.digest
            self.fail(f"Unexpected device command {args}")

        self.device.install.side_effect = install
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
