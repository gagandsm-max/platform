import json
import os
import subprocess
import tempfile
import unittest

import sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from poc_receipt import run_poc_lab_guard, write_evidence_bundle  # noqa: E402


class PocBHarnessTest(unittest.TestCase):
    def test_write_evidence_bundle_emits_required_fields_and_checksums(self):
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = write_evidence_bundle(
                evidence_root=tmp,
                test_id="POC-AVL-01",
                stage="DEV_TEST",
                candidate_commit="85441a2029d3bd80bcd41c6f02151e1c74df629f",
                candidate_tree="0" * 40,
                command="echo ok",
                cwd=tmp,
                started_utc="2026-12-14T08:00:00Z",
                ended_utc="2026-12-14T08:00:01Z",
                exit_code=0,
                product_outcome="PASS",
                expected_outcome="PASS",
                output_text="ok\n",
            )
            with open(os.path.join(ev_dir, "receipt.json"), encoding="utf-8") as f:
                receipt = json.load(f)
            required = {
                "receipt_id", "test_or_job_id", "candidate_commit", "candidate_tree",
                "command", "cwd", "started_utc", "ended_utc", "exit_code",
                "product_outcome", "expected_outcome", "output_sha256",
                "executor_family", "code_author_family", "independent",
            }
            self.assertTrue(required.issubset(receipt.keys()))
            chk = subprocess.run(
                ["sha256sum", "-c", "SHA256SUMS"],
                cwd=ev_dir, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, check=False,
            )
            self.assertEqual(0, chk.returncode, chk.stdout)

    def test_guard_refuses_missing_guard_script(self):
        with self.assertRaises(RuntimeError) as ctx:
            run_poc_lab_guard("/nonexistent/guard.sh", ["restart", "core"])
        self.assertIn("BLOCKED", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
