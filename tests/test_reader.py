"""Guard the signing identity without creating or accessing a real signing key."""

from pathlib import Path
import os
import tempfile
import unittest
from unittest.mock import patch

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
