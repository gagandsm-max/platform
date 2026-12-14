import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from poc_receipt import (  # noqa: E402
    canonical_runtime_lock,
    quiet_window_metrics,
    run_poc_lab_guard,
    write_evidence_bundle,
)
from run_poc_b import (  # noqa: E402
    TESTS,
    verify_alert_lifecycle_case,
    verify_availability_grid_case,
)


class PocBHarnessTest(unittest.TestCase):
    def test_inventory_contains_exact_47_builder_b_tests(self):
        self.assertEqual(47, len(TESTS))
        by_area = {a: sum(1 for v in TESTS.values() if v["area"] == a) for a in ("Availability", "Alerts", "UI", "Recovery")}
        self.assertEqual({"Availability": 27, "Alerts": 6, "UI": 8, "Recovery": 6}, by_area)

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

    def test_canonical_lock_rejects_missing_symlink_and_contention_without_mutating(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp) / "missing.lock"
            with self.assertRaises(RuntimeError) as ctx:
                with canonical_runtime_lock(str(missing)):
                    self.fail("missing lock must refuse")
            self.assertIn("BLOCKED", str(ctx.exception))
            self.assertFalse(missing.exists())

            real_lock = Path(tmp) / "real.lock"
            real_lock.write_bytes(b"owner-marker\n")
            sym = Path(tmp) / "sym.lock"
            sym.symlink_to(real_lock)
            with self.assertRaises(RuntimeError):
                with canonical_runtime_lock(str(sym)):
                    self.fail("symlink lock must refuse")

            ino = real_lock.stat().st_ino
            with canonical_runtime_lock(str(real_lock)):
                with self.assertRaises(RuntimeError) as busy:
                    with canonical_runtime_lock(str(real_lock)):
                        self.fail("reentrant flock must refuse as busy")
                self.assertIn("RUNTIME_BUSY", str(busy.exception))
            self.assertEqual(ino, real_lock.stat().st_ino)
            self.assertEqual(b"owner-marker\n", real_lock.read_bytes())

    def test_guard_refuses_missing_guard_script(self):
        with self.assertRaises(RuntimeError) as ctx:
            run_poc_lab_guard("/nonexistent/guard.sh", ["restart", "core"])
        self.assertIn("BLOCKED", str(ctx.exception))

    def test_guard_session_dispatches_act_without_reacquiring_lock(self):
        class FakeSession:
            def __init__(self):
                self.config = {"services": {"core": {}, "ui": {}, "sensor-net": {}, "postgres": {}}}
                self.calls = []
            def act(self, action, service=None):
                self.calls.append((action, service))

        sess = FakeSession()
        from unittest.mock import patch
        with patch("poc_receipt.canonical_runtime_lock") as lock_fn, patch("poc_receipt.time.sleep"):
            res1 = run_poc_lab_guard("", ["outage", "core", "120"], session=sess)
            res2 = run_poc_lab_guard("", ["restart-stack"], session=sess)
            lock_fn.assert_not_called()
        self.assertEqual(0, res1.returncode)
        self.assertEqual(0, res2.returncode)
        self.assertEqual(
            [("stop", "core"), ("start", "core"), ("restart", "postgres"), ("restart", "core"), ("restart", "ui"), ("restart", "sensor-net")],
            sess.calls,
        )

    def test_availability_and_alert_oracles_enforce_contract_negatives(self):
        summary = {"status": 200, "body": {}}
        items = [{"name": f"dev-{i}", "semanticState": "UP"} for i in range(8)] + [
            {"name": "branch-rtr-03", "semanticState": "MONITORING_DEGRADED"},
            {"name": "fw-01", "semanticState": "MONITORING_DEGRADED"},
        ]
        grid_ok = {"status": 200, "body": {"items": items}}
        alerts_empty = {"status": 200, "body": {"items": []}}

        self.assertEqual("PASS", verify_availability_grid_case("POC-AVL-04", summary, grid_ok, alerts_empty)[0])
        self.assertEqual("PASS", verify_availability_grid_case("POC-AVL-05", summary, grid_ok, alerts_empty)[0])
        self.assertEqual("PASS", verify_availability_grid_case("POC-AVL-12", summary, grid_ok, alerts_empty)[0])

        grid_bad_d05 = {"status": 200, "body": {"items": [{"name": "branch-rtr-03", "semanticState": "DOWN"}]}}
        self.assertEqual("FAIL", verify_availability_grid_case("POC-AVL-04", summary, grid_bad_d05, alerts_empty)[0])
        self.assertEqual("FAIL", verify_availability_grid_case("POC-AVL-10", summary, grid_bad_d05, alerts_empty)[0])

        alerts_dup = {"status": 200, "body": {"items": [
            {"entityName": "wan-rtr-01", "lifecycleState": "NEW", "occurrenceCount": 1},
            {"entityName": "wan-rtr-01", "lifecycleState": "NEW", "occurrenceCount": 1},
        ]}}
        self.assertEqual("FAIL", verify_alert_lifecycle_case("POC-ALR-03", alerts_dup)[0])
        alerts_single = {"status": 200, "body": {"items": [
            {"entityName": "wan-rtr-01", "lifecycleState": "NEW", "occurrenceCount": 4},
        ]}}
        self.assertEqual("PASS", verify_alert_lifecycle_case("POC-ALR-03", alerts_single)[0])

    def test_quiet_window_metrics_captures_host_resources(self):
        m = quiet_window_metrics("/")
        self.assertEqual(3, len(m["loadavg"]))
        self.assertGreater(m["disk_free_gib"], 0)


if __name__ == "__main__":
    unittest.main()
