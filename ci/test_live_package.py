"""Offline selection and integrity checks. Never invoke the disposable stand."""
import base64
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

path = Path(__file__).parent / "live-acceptance" / "verify_package.py"
spec = importlib.util.spec_from_file_location("verify_package", path)
package = importlib.util.module_from_spec(spec)
spec.loader.exec_module(package)


class LivePackageTest(unittest.TestCase):
    def test_pins_match_workflow_choices_and_defaults(self):
        versions = ("1.3.1", "1.3.2", "1.3.3")
        self.assertEqual(tuple(json.loads(package.PINS.read_text())["versions"]), versions)
        workflow = (path.parents[2] / ".github/workflows/live-acceptance.yml").read_text()
        self.assertIn(f"options: {list(versions)}", workflow)
        self.assertIn("default: '1.3.2'", workflow)
        self.assertIn("default: ordinary", workflow)
        for version in versions:
            for suite in ("ordinary", "access", "clipboard-x11"):
                if suite == "clipboard-x11" and version == "1.3.1":
                    with self.assertRaises(ValueError):
                        package.select(suite, version)
                else:
                    pin = package.select(suite, version)
                    self.assertEqual(len(base64.b64decode(pin.removeprefix("sha512-"), validate=True)), 64)

    def test_reject_unreviewed_or_malformed_inputs(self):
        for bad in ("", "latest", "1.3.4", "1.3.3 ", "v1.3.3", "1.3.3\n", "$(id)", "--help", "x; id"):
            with self.assertRaises(ValueError):
                package.select("ordinary", bad)
            with self.assertRaises(ValueError):
                package.select(bad, "1.3.3")

    def test_cli_treats_options_as_untrusted_input(self):
        for suite, version in (("--help", "1.3.3"), ("ordinary", "--help"), ("ordinary", "1.3.3; id")):
            result = subprocess.run([sys.executable, path, suite, version], capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn(version.encode(), result.stderr)

    def test_missing_and_invalid_pins_fail_closed(self):
        for pins in ({}, {"1.3.3": ""}, {"1.3.3": "sha512-xxx"}, {"1.3.3": None}):
            with patch.object(Path, "read_text", return_value=json.dumps({"versions": pins})):
                with self.assertRaises(ValueError):
                    package.select("ordinary", "1.3.3")

    def test_verify_archive_rejects_modified_bytes_and_wrong_release(self):
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "fixture.tgz"
            archive.write_bytes(b"fixture")
            pin = "sha512-" + base64.b64encode(hashlib.sha512(b"fixture").digest()).decode()
            package.verify(archive, pin)
            with self.assertRaises(ValueError):
                package.verify(archive, package.select("ordinary", "1.3.3"))
            archive.write_bytes(b"fixturE")
            with self.assertRaises(ValueError):
                package.verify(archive, pin)
