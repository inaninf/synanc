"""Safety checks for test device selection and cleanup. No Android connection needed."""

from contextlib import redirect_stderr
import io
import unittest
from unittest.mock import Mock, call

from device_sync import APK, Device, PACKAGE, arguments, wait_for_port


class DeviceTest(unittest.TestCase):
    def test_reject_implicit_targets_usb_serials_and_wildcard_listeners(self):
        for argv in (
            [], ["--emulator", "USB123"], ["--wireless", "USB123"],
            ["--wireless", "10.0.0.1:65536"], ["--emulator", "emulator-5554", "--wifi-host", "0.0.0.0"],
        ):
            with self.subTest(argv=argv), self.assertRaises(SystemExit), redirect_stderr(io.StringIO()):
                arguments(argv)
        args = arguments(["--wireless", "192.168.1.2:37200", "--removable", "--books", "5000", "--batch", "1000"])
        self.assertIsNone(args.wifi_host)
        self.assertTrue(args.removable)

    def test_wait_for_complete_listener_address(self):
        prefix = "Listening on https://127.0.0.1:"
        process, log = Mock(), Mock()
        process.poll.return_value = None
        log.read_bytes.side_effect = [prefix.encode() + suffix for suffix in (b"", b"55", b"55555\n")]
        self.assertEqual(55555, wait_for_port(process, log, prefix))

    def test_do_not_touch_existing_install_or_wrong_device(self):
        for responses in (["0"], ["1", "0", "package:/existing.apk"]):
            device = Device("emulator-5554")
            device.adb = Mock(side_effect=responses)
            device.install = Mock()
            with self.subTest(responses=responses), self.assertRaises(RuntimeError), device.installed():
                self.fail("installed a probe")
            self.assertEqual(len(responses), device.adb.call_count)
            device.install.assert_not_called()

    def test_failed_tunnel_never_removes_someone_elses_forward(self):
        device = Device("emulator-5554")
        device.adb = Mock(side_effect=RuntimeError("port busy"))
        with self.assertRaises(RuntimeError), device.tunnel(1234):
            self.fail("bound a busy port")
        device.adb.assert_called_once_with("reverse", "--no-rebind", "tcp:1234", "tcp:1234")

    def test_failed_phase_removes_only_its_probe_and_tunnel(self):
        device = Device("emulator-5554")
        device.adb = Mock(side_effect=["1", "10", "", "", ""])
        device.install = Mock()
        device.uninstall = Mock()
        with self.assertRaisesRegex(RuntimeError, "interrupted"), device.installed(), device.tunnel(1234):
            raise RuntimeError("interrupted")
        device.install.assert_called_once_with(APK, "10", replace=False)
        self.assertEqual(device.adb.call_args_list[-1], call("reverse", "--remove", "tcp:1234"))
        device.uninstall.assert_called_once_with(PACKAGE, "10")


if __name__ == "__main__":
    unittest.main()
