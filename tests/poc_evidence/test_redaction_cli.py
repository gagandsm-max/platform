"""CLI controls with synthetic private fixture input only."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


class CliTests(unittest.TestCase):
    def run_fixture(self, mode):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            captures = root / "captures"
            captures.mkdir()
            marker = "SYNTHETIC-ONLY-cli-secret-abcdef"
            manifest = []
            for role in ("api", "ui", "logs", "core-spool", "sensor-spool"):
                data = marker.encode() if mode == "leak" and role == "ui" else b"synthetic capture fixture"
                path = captures / role
                path.write_bytes(data)
                manifest.append({"role": role, "path": path.name, "sha256": hashlib.sha256(data).hexdigest()})
            manifest_file = root / "manifest.json"
            manifest_file.write_text(json.dumps(manifest))
            secret_file = root / "secrets.json"
            secret_file.write_text(json.dumps([marker]))
            secret_file.chmod(0o644 if mode == "public-input" else 0o600)
            if mode == "bad-json":
                secret_file.write_text(marker)
            result = subprocess.run([sys.executable, str(Path(__file__).with_name("redaction_scan.py")),
                                     "--corpus-root", str(captures), "--manifest", str(manifest_file),
                                     "--secrets-file", str(secret_file)], capture_output=True, timeout=5)
            self.assertNotIn(marker.encode(), result.stdout + result.stderr)
            self.assertEqual(b"", result.stderr)
            return result.returncode, json.loads(result.stdout)

    def test_clean_exit_zero_is_not_pass_receipt(self):
        code, result = self.run_fixture("clean")
        self.assertEqual(0, code)
        self.assertEqual("CLEAN", result["scan_status"])
        self.assertNotIn("product_outcome", result)

    def test_leak_exit_one_without_value(self):
        code, result = self.run_fixture("leak")
        self.assertEqual(1, code)
        self.assertEqual(1, result["artifacts_with_hits"])

    def test_private_permissions_required(self):
        code, result = self.run_fixture("public-input")
        self.assertEqual(2, code)
        self.assertEqual("INCOMPLETE", result["scan_status"])

    def test_malformed_input_never_echoed(self):
        code, result = self.run_fixture("bad-json")
        self.assertEqual(2, code)
        self.assertEqual("INCOMPLETE", result["scan_status"])


if __name__ == "__main__":
    unittest.main()
