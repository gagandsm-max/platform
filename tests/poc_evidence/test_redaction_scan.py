"""Synthetic-only scanner controls; no product execution or workbook PASS."""
import base64
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
from urllib.parse import quote

import redaction_scan as scan


class ScanTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.secret = "SYNTHETIC-ONLY-marker+alpha/123="
        self.manifest = []
        for role in ("api", "ui", "logs", "core-spool", "sensor-spool"):
            self.put(role, b"synthetic observation without credential")

    def put(self, role, content):
        path = self.root / (role + ".capture")
        path.write_bytes(content)
        entry = {"role": role, "path": path.name, "sha256": hashlib.sha256(content).hexdigest()}
        self.manifest = [row for row in self.manifest if row["role"] != role] + [entry]

    def test_complete_clean_fixture_is_clean_but_never_pass(self):
        result = scan.scan(self.root, self.manifest, [self.secret])
        self.assertEqual("CLEAN", result["scan_status"])
        self.assertEqual(5, result["artifacts_checked"])
        self.assertNotIn("PASS", json.dumps(result))
        self.assertNotIn(self.secret, json.dumps(result))

    def test_leak_in_each_capture_kind_is_detected_without_echo(self):
        for role in ("api", "ui", "logs", "core-spool", "sensor-spool"):
            with self.subTest(role=role):
                self.put(role, b"prefix\x00" + self.secret.encode() + b"\xffsuffix")
                result = scan.scan(self.root, self.manifest, [self.secret])
                self.assertEqual("LEAK_DETECTED", result["scan_status"])
                self.assertNotIn(self.secret, json.dumps(result))
                self.put(role, b"synthetic clean fixture")

    def test_encoded_known_values_are_also_detected(self):
        for secret in (self.secret, 'SYNTHETIC-ONLY-"quote\\slash'):
            for raw in (quote(secret, safe="").encode(), base64.b64encode(secret.encode()), json.dumps(secret)[1:-1].encode()):
                with self.subTest():
                    self.put("api", raw)
                    self.assertEqual("LEAK_DETECTED", scan.scan(self.root, self.manifest, [secret])["scan_status"])

    def test_missing_empty_or_unknown_capture_roles_are_incomplete(self):
        for manifest in ([], self.manifest[:-1], self.manifest + [{"role": "other", "path": "unknown", "sha256": "0"*64}]):
            with self.subTest():
                self.assertEqual("INCOMPLETE", scan.scan(self.root, manifest, [self.secret])["scan_status"])

    def test_mutated_or_missing_bytes_cannot_be_clean(self):
        (self.root / "api.capture").write_bytes(b"changed after capture")
        self.assertEqual("INCOMPLETE", scan.scan(self.root, self.manifest, [self.secret])["scan_status"])
        (self.root / "api.capture").unlink()
        self.assertEqual("INCOMPLETE", scan.scan(self.root, self.manifest, [self.secret])["scan_status"])

    def test_escape_symlink_directory_and_duplicate_capture_refuse(self):
        for path in ("../outside", "/absolute", ".", "symlink"):
            with self.subTest(path=path):
                link = self.root / "symlink"
                if not link.exists():
                    link.symlink_to(self.root / "api.capture")
                rows = [{**row, "path": path} if row["role"] == "api" else row for row in self.manifest]
                self.assertEqual("INCOMPLETE", scan.scan(self.root, rows, [self.secret])["scan_status"])
        self.assertEqual("INCOMPLETE", scan.scan(self.root, self.manifest + [self.manifest[0]], [self.secret])["scan_status"])

    def test_no_secrets_or_invalid_input_cannot_report_clean(self):
        for secrets in ([], [""], [None], ["x"*4097], "not-list"):
            with self.subTest():
                self.assertEqual("INCOMPLETE", scan.scan(self.root, self.manifest, secrets)["scan_status"])

    def test_size_bounds_fail_closed_before_reading_whole_file(self):
        with unittest.mock.patch.object(scan, "MAX_FILE_BYTES", 4):
            self.assertEqual("INCOMPLETE", scan.scan(self.root, self.manifest, [self.secret])["scan_status"])


if __name__ == "__main__":
    unittest.main()
