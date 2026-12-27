import hashlib
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from poc_receipt import (  # noqa: E402
    PocLabClients,
    canonical_runtime_lock,
    finalize_receipts,
    quiet_window_metrics,
    require_admitted_session,
    run_poc_lab_guard,
    write_provisional_case_result,
)
from run_poc_b import (  # noqa: E402
    MAVEN_PINNED_IMAGE,
    TESTS,
    build_l1_maven_argv,
    run_live_l2,
    verify_alert_lifecycle_case,
    verify_availability_grid_case,
    verify_batch_ingestion_case,
    verify_pg_config_survival,
    verify_recovery_sequence_accounting,
)


class PocBHarnessTest(unittest.TestCase):
    def test_inventory_contains_exact_47_builder_b_tests(self):
        self.assertEqual(47, len(TESTS))
        by_area = {a: sum(1 for v in TESTS.values() if v["area"] == a) for a in ("Availability", "Alerts", "UI", "Recovery")}
        self.assertEqual({"Availability": 27, "Alerts": 6, "UI": 8, "Recovery": 6}, by_area)

    # B449-01: Live admission is mandatory; live CLI disabled pending host/container split
    def test_b449_01_live_cli_and_run_live_l2_fail_closed_without_admitted_session(self):
        repo = Path(__file__).resolve().parents[2]
        # Omitting lab-config/approval while passing core-url/tenant-id MUST refuse with exit 2
        proc = subprocess.run(
            [sys.executable, str(Path(__file__).resolve().parent / "run_poc_b.py"),
             "--test-id", "POC-AVL-03", "--core-url", "https://localhost:28443", "--tenant-id", "00000000-0000-0000-0000-000000000001"],
            cwd=str(repo), stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, check=False,
        )
        self.assertEqual(2, proc.returncode)
        self.assertIn("BLOCKED", proc.stderr)

        with self.assertRaises(RuntimeError) as ctx:
            run_live_l2("POC-AVL-03", None, "t1", "", "", "", "/tmp", guard_session=None)
        self.assertIn("BLOCKED", str(ctx.exception))

        unapproved = SimpleNamespace(backend=SimpleNamespace(approved=False, lease=None))
        with self.assertRaises(RuntimeError) as ctx2:
            require_admitted_session(unapproved)
        self.assertIn("BLOCKED", str(ctx2.exception))

    # B449-02: No PASS from empty, unnamed, or unrelated data; mixed-batch atomicity requires correlation
    def test_b449_02_availability_and_batch_oracles_reject_empty_unnamed_and_unrelated_alerts(self):
        summary = {"status": 200, "body": {}}
        empty_grid = {"status": 200, "body": {"items": []}}
        alerts_empty = {"status": 200, "body": {"items": []}}

        # Empty grid must be BLOCKED, never PASS
        for tid in ("POC-AVL-09", "POC-AVL-10", "POC-AVL-13H"):
            self.assertEqual("BLOCKED", verify_availability_grid_case(tid, summary, empty_grid, alerts_empty)[0])

        # Unnamed/state-absent rows must FAIL
        unnamed = {"status": 200, "body": {"items": [{"id": str(i)} for i in range(10)]}}
        self.assertEqual("FAIL", verify_availability_grid_case("POC-AVL-12", summary, unnamed, alerts_empty)[0])

        # D04 DOWN + unrelated entity's DOWN alert must NOT pass AVL-03
        d04_grid = {"status": 200, "body": {"items": [{"id": "d4", "name": "branch-sw-02", "semanticState": "DOWN"}]}}
        unrelated_alert = {"status": 200, "body": {"items": [
            {"entityId": "other", "entityName": "unrelated-dev", "semanticState": "DOWN", "lifecycleState": "NEW"}
        ]}}
        self.assertEqual("BLOCKED", verify_availability_grid_case("POC-AVL-03", summary, d04_grid, unrelated_alert)[0])
        d04_alert = {"status": 200, "body": {"items": [
            {"entityId": "d4", "entityName": "branch-sw-02", "semanticState": "DOWN", "lifecycleState": "NEW"}
        ]}}
        self.assertEqual("PASS", verify_availability_grid_case("POC-AVL-03", summary, d04_grid, d04_alert)[0])

        # AVL-02C requires per-family sequence sets from mixed payload + no stale watermark
        self.assertEqual("BLOCKED", verify_batch_ingestion_case(
            "POC-AVL-02C", post_status=200, wm_before=10, wm_after=12,
            submitted_sequences={11, 12}, persisted_icmp_sequences={11}, persisted_numeric_sequences={12},
        )[0])
        self.assertEqual("FAIL", verify_batch_ingestion_case(
            "POC-AVL-02C", post_status=200, wm_before=10, wm_after=12,
            submitted_sequences={11, 12}, submitted_icmp_sequences={11}, submitted_numeric_sequences={12},
            persisted_icmp_sequences={11}, persisted_numeric_sequences=set(),
        )[0])
        self.assertEqual("PASS", verify_batch_ingestion_case(
            "POC-AVL-02C", post_status=200, wm_before=10, wm_after=12,
            submitted_sequences={11, 12}, submitted_icmp_sequences={11}, submitted_numeric_sequences={12},
            persisted_icmp_sequences={11}, persisted_numeric_sequences={12},
        )[0])

        # AVL-02D requires verified positive mixed-batch persistence + zero partial persistence
        self.assertEqual("BLOCKED", verify_batch_ingestion_case(
            "POC-AVL-02D", post_status=400, wm_before=12, wm_after=12,
            submitted_sequences={13, 14}, persisted_icmp_sequences=set(), persisted_numeric_sequences=set(),
            positive_control_status=200,
        )[0])
        self.assertEqual("FAIL", verify_batch_ingestion_case(
            "POC-AVL-02D", post_status=400, wm_before=12, wm_after=12,
            submitted_sequences={13, 14}, persisted_icmp_sequences={13}, persisted_numeric_sequences=set(),
            positive_control_status=200,
            positive_submitted_icmp={11}, positive_submitted_numeric={12},
            positive_persisted_icmp={11}, positive_persisted_numeric={12},
        )[0])
        self.assertEqual("PASS", verify_batch_ingestion_case(
            "POC-AVL-02D", post_status=400, wm_before=12, wm_after=12,
            submitted_sequences={13, 14}, persisted_icmp_sequences=set(), persisted_numeric_sequences=set(),
            positive_control_status=200,
            positive_submitted_icmp={11}, positive_submitted_numeric={12},
            positive_persisted_icmp={11}, positive_persisted_numeric={12},
        )[0])

    # B449-03: Recovery oracle must reconcile generated, acknowledged, and stored sequences + config tables + SIGKILL guard
    def test_b449_03_recovery_accounting_and_config_survival(self):
        # Empty generated/acked cannot PASS
        self.assertEqual("BLOCKED", verify_recovery_sequence_accounting(
            "POC-REC-02", generated_sequences=set(), acked_sequences=set(), stored_sequences_list=[], drain_elapsed_sec=5.0,
        )[0])
        # Missing ACKed sequence must FAIL
        gen = {("e1", "s1", 101), ("e1", "s1", 102)}
        self.assertEqual("FAIL", verify_recovery_sequence_accounting(
            "POC-REC-02", generated_sequences=gen, acked_sequences=gen,
            stored_sequences_list=[("e1", "s1", 101)], drain_elapsed_sec=5.0,
        )[0])
        # Duplicate uncollapsed rows must FAIL
        self.assertEqual("FAIL", verify_recovery_sequence_accounting(
            "POC-REC-04", generated_sequences=gen, acked_sequences=gen,
            stored_sequences_list=[("e1", "s1", 101), ("e1", "s1", 101), ("e1", "s1", 102)], drain_elapsed_sec=5.0,
        )[0])
        # Exact 100% reconciliation passes
        self.assertEqual("PASS", verify_recovery_sequence_accounting(
            "POC-REC-02", generated_sequences=gen, acked_sequences=gen,
            stored_sequences_list=[("e1", "s1", 101), ("e1", "s1", 102)], drain_elapsed_sec=12.0,
        )[0])

        # REC-05 requires non-empty entity + config tables
        before = {"entity": (10, "h1"), "alert_policy": (1, "h2"), "monitoring_profile": (2, "h3"), "sensor_recurring_assignment": (10, "h4")}
        self.assertEqual("PASS", verify_pg_config_survival(before, dict(before))[0])
        changed = {**before, "alert_policy": (0, "empty")}
        self.assertEqual("FAIL", verify_pg_config_survival(before, changed)[0])
        self.assertEqual("BLOCKED", verify_pg_config_survival({"entity": (10, "h1")}, {"entity": (10, "h1")})[0])

    # B449-04: Provisional receipts only; finalization requires real launcher exit 0, custody, non-overwrite, no own VERIFY
    def test_b449_04_provisional_and_finalized_receipt_custody_closure(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cases = root / "cases"
            launcher = root / "launcher"
            launcher.mkdir()
            ev = write_provisional_case_result(
                evidence_root=str(cases),
                test_id="POC-AVL-11",
                stage="DEV_TEST",
                candidate_commit="a" * 40,
                candidate_tree="b" * 40,
                command_argv=["docker", "run", "--rm", MAVEN_PINNED_IMAGE],
                cwd=str(root),
                started_utc="2026-12-14T12:00:00Z",
                ended_utc="2026-12-14T12:00:10Z",
                case_return_code=0,
                assertion_outcome="PASS",
                expected_outcome="PASS",
                stdout_bytes=b"ok\n",
                stderr_bytes=b"",
                guard_custody_completed=True,
            )
            ev_path = Path(ev)
            self.assertFalse((ev_path / "receipt.json").exists())
            self.assertEqual("NOT_FINALIZED", json.loads((ev_path / "case-result.json").read_text())["receipt_status"])

            # Author-owned runner refuses VERIFY
            with self.assertRaises(ValueError):
                write_provisional_case_result(
                    evidence_root=str(cases), test_id="POC-AVL-11", stage="VERIFY",
                    candidate_commit="a" * 40, candidate_tree="b" * 40, command_argv=["x"],
                    cwd=str(root), started_utc="2026-12-14T12:00:00Z", ended_utc="2026-12-14T12:00:01Z",
                    case_return_code=0, assertion_outcome="PASS", expected_outcome="PASS",
                    stdout_bytes=b"ok", stderr_bytes=b"",
                )

            # Launcher exit 17 withholds PASS -> BLOCKED
            out_bytes = json.dumps({"results": [{"test_id": "POC-AVL-11", "evidence": ev}]}).encode()
            cmd = ["python3", "run_poc_b.py", "--test-id", "POC-AVL-11"]
            parent_receipt = {
                "command": cmd, "exit_code": 17,
                "output_sha256": hashlib.sha256(out_bytes).hexdigest(),
                "source_unchanged": True, "candidate_commit": "a" * 40, "candidate_tree": "b" * 40,
                "cwd": str(root), "started_utc": "2026-12-14T12:00:00Z", "ended_utc": "2026-12-14T12:00:11Z",
            }
            (launcher / "stdout.txt").write_bytes(out_bytes)
            (launcher / "stderr.txt").write_bytes(b"")
            (launcher / "command.json").write_text(json.dumps(cmd))
            (launcher / "receipt.json").write_text(json.dumps(parent_receipt))

            closed = finalize_receipts(str(launcher), str(cases))
            self.assertEqual("BLOCKED", closed[0]["product_outcome"])
            chk = subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=ev, capture_output=True, text=True, check=False)
            self.assertEqual(0, chk.returncode, chk.stdout)

            # Second finalization refuses overwrite
            with self.assertRaises(ValueError):
                finalize_receipts(str(launcher), str(cases))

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

    def test_guard_session_requires_live_lease_and_refuses_fake_kill_restart(self):
        with self.assertRaises(RuntimeError) as ctx:
            run_poc_lab_guard("", ["restart", "core"], session=None)
        self.assertIn("BLOCKED", str(ctx.exception))

        with tempfile.TemporaryDirectory() as tmp:
            lease_file = Path(tmp) / "lease.lock"
            lease_file.write_bytes(b"live\n")
            fd = os.open(lease_file, os.O_RDONLY)
            try:
                sess = SimpleNamespace(
                    backend=SimpleNamespace(approved=True, lease=SimpleNamespace(fd=fd, path=lease_file)),
                    config={"services": {"core": {}, "ui": {}, "sensor-net": {}, "postgres": {}}},
                    calls=[],
                )
                sess.act = lambda action, service=None: sess.calls.append((action, service))
                with patch("poc_receipt.time.sleep"):
                    res1 = run_poc_lab_guard("", ["outage", "core", "120"], session=sess)
                    res2 = run_poc_lab_guard("", ["restart-stack"], session=sess)
                self.assertEqual(0, res1.returncode)
                self.assertEqual(0, res2.returncode)
                with self.assertRaises(RuntimeError) as kill_err:
                    run_poc_lab_guard("", ["kill-restart", "sensor-net"], session=sess)
                self.assertIn("SIGKILL", str(kill_err.exception))
            finally:
                os.close(fd)

    # B449-05, B449-06 & B449-07: Strict TLS/CA, no query passwords, no CLI cookie or BFF bypass, pinned Maven argv
    def test_b449_05_06_07_ui_guards_tls_and_pinned_maven_argv(self):
        with self.assertRaises(RuntimeError):
            PocLabClients("https://localhost:38443", "http://127.0.0.1:38123", "pg", "u", "db", "cu", "cp", ca_cert=None)
        with self.assertRaises(RuntimeError):
            PocLabClients("https://evil.example.com:38443", "", "pg", "u", "db", "cu", "cp", ca_cert="/etc/hosts")

        receipt_src = (Path(__file__).resolve().parent / "poc_receipt.py").read_text(encoding="utf-8")
        self.assertNotIn("ssl.CERT_NONE", receipt_src)
        self.assertNotIn("check_hostname = False", receipt_src)
        self.assertNotIn("/?user=", receipt_src)

        ui_src = (Path(__file__).resolve().parent / "playwright_ui_poc.mjs").read_text(encoding="utf-8")
        self.assertNotIn("--ignore-certificate-errors", ui_src)
        self.assertNotIn(":acknowledge", ui_src)

        ui_script = str(Path(__file__).resolve().parent / "playwright_ui_poc.mjs")
        if os.path.exists("/usr/local/bin/node") or os.path.exists("/usr/bin/node"):
            r_cookie = subprocess.run(
                ["node", ui_script, "--test-id", "POC-UI-01", "--ui-url", "https://localhost:33000", "--cookie", "sid=1"],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(2, r_cookie.returncode)
            r_host = subprocess.run(
                ["node", ui_script, "--test-id", "POC-UI-01", "--ui-url", "https://evil.invalid:33000"],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(3, r_host.returncode)

        argv = build_l1_maven_argv("PocR450FixesTest")
        self.assertIn("--network", argv)
        self.assertEqual("none", argv[argv.index("--network") + 1])
        self.assertIn(MAVEN_PINNED_IMAGE, argv)
        self.assertTrue(any(a.endswith(":/m2-ro:ro") for a in argv))

    def test_availability_and_alert_oracles_enforce_contract_negatives(self):
        summary = {"status": 200, "body": {}}
        items = [{"id": f"d-{i}", "name": f"dev-{i}", "semanticState": "UP"} for i in range(6)] + [
            {"id": "d1", "name": "core-sw-01", "semanticState": "UP"},
            {"id": "d4", "name": "branch-sw-02", "semanticState": "UNKNOWN"},
            {"id": "d5", "name": "branch-rtr-03", "semanticState": "MONITORING_DEGRADED"},
            {"id": "d6", "name": "fw-01", "semanticState": "MONITORING_DEGRADED"},
        ]
        grid_ok = {"status": 200, "body": {"items": items}}
        alerts_empty = {"status": 200, "body": {"items": []}}

        self.assertEqual("PASS", verify_availability_grid_case("POC-AVL-04", summary, grid_ok, alerts_empty)[0])
        self.assertEqual("PASS", verify_availability_grid_case("POC-AVL-05", summary, grid_ok, alerts_empty)[0])
        self.assertEqual("PASS", verify_availability_grid_case("POC-AVL-12", summary, grid_ok, alerts_empty)[0])

        grid_bad_d05 = {"status": 200, "body": {"items": [{"id": "d5", "name": "branch-rtr-03", "semanticState": "DOWN"}]}}
        self.assertEqual("FAIL", verify_availability_grid_case("POC-AVL-04", summary, grid_bad_d05, alerts_empty)[0])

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

    def test_b449_r2_adversarial_counterexamples_fail_closed(self):
        repo = Path(__file__).resolve().parents[2]
        ui_script = str(Path(__file__).resolve().parent / "playwright_ui_poc.mjs")

        # B449-01-R2: Direct JS live invocation at poc-lab UI URL MUST refuse (exit 2) before Chrome spawn.
        if os.path.exists("/usr/local/bin/node") or os.path.exists("/usr/bin/node"):
            with tempfile.TemporaryDirectory() as tmp:
                loader = Path(tmp) / "deny-spawn-loader.mjs"
                loader.write_text(
                    "export async function load(url, ctx, nextLoad) {\n"
                    "  if (url === 'node:child_process') {\n"
                    "    return { shortCircuit: true, format: 'module',\n"
                    "      source: 'export function spawn() { throw new Error(\"REACHED_SPAWN\"); }' };\n"
                    "  }\n"
                    "  return nextLoad(url, ctx);\n"
                    "}\n",
                    encoding="utf-8",
                )
                hook = Path(tmp) / "deny-spawn.mjs"
                hook.write_text(
                    f"import {{ register }} from 'node:module';\n"
                    f"register({loader.as_uri()!r});\n",
                    encoding="utf-8",
                )
                r_live_js = subprocess.run(
                    ["node", "--import", str(hook), ui_script, "--test-id", "POC-UI-01",
                     "--ui-url", "https://localhost:33000", "--out-dir", str(Path(tmp) / "out")],
                    cwd=str(repo), env={**os.environ, "CHROME_BIN": "/bin/true"},
                    capture_output=True, text=True, check=False,
                )
                self.assertEqual(2, r_live_js.returncode, r_live_js.stderr)
                self.assertIn("BLOCKED", r_live_js.stderr)
                self.assertNotIn("REACHED_SPAWN", r_live_js.stderr + r_live_js.stdout)

        # B449-04-R2: case_return_code != 0, empty RESULT_SHA256SUMS, and reserved artifact overwrite must refuse/block.
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cases = root / "cases"
            with self.assertRaises(ValueError):
                write_provisional_case_result(
                    evidence_root=str(cases), test_id="POC-AVL-11", stage="DEV_TEST",
                    candidate_commit="a" * 40, candidate_tree="b" * 40, command_argv=["x"],
                    cwd=str(root), started_utc="2026-12-14T12:00:00Z", ended_utc="2026-12-14T12:00:01Z",
                    case_return_code=0, assertion_outcome="PASS", expected_outcome="PASS",
                    stdout_bytes=b"ok", stderr_bytes=b"",
                    artifacts={"case-result.json": {"tampered": True}},
                )

            ev_inner_fail = write_provisional_case_result(
                evidence_root=str(cases), test_id="POC-AVL-13A", stage="DEV_TEST",
                candidate_commit="a" * 40, candidate_tree="b" * 40, command_argv=["x"],
                cwd=str(root), started_utc="2026-12-14T12:00:00Z", ended_utc="2026-12-14T12:00:01Z",
                case_return_code=17, assertion_outcome="PASS", expected_outcome="PASS",
                stdout_bytes=b"ok", stderr_bytes=b"", guard_custody_completed=True,
            )
            launcher = root / "launcher1"
            launcher.mkdir()
            out_bytes = json.dumps({"results": [{"test_id": "POC-AVL-13A", "evidence": ev_inner_fail}]}).encode()
            cmd = ["python3", "run_poc_b.py", "--test-id", "POC-AVL-13A"]
            (launcher / "stdout.txt").write_bytes(out_bytes)
            (launcher / "stderr.txt").write_bytes(b"")
            (launcher / "command.json").write_text(json.dumps(cmd))
            (launcher / "receipt.json").write_text(json.dumps({
                "command": cmd, "exit_code": 0, "output_sha256": hashlib.sha256(out_bytes).hexdigest(),
                "source_unchanged": True, "candidate_commit": "a" * 40, "candidate_tree": "b" * 40,
                "cwd": str(root), "started_utc": "2026-12-14T12:00:00Z", "ended_utc": "2026-12-14T12:00:02Z",
            }))
            closed = finalize_receipts(str(launcher), str(cases))
            self.assertEqual("BLOCKED", closed[0]["product_outcome"])

            ev_empty_sums = write_provisional_case_result(
                evidence_root=str(cases), test_id="POC-AVL-13B", stage="DEV_TEST",
                candidate_commit="a" * 40, candidate_tree="b" * 40, command_argv=["x"],
                cwd=str(root), started_utc="2026-12-14T12:00:00Z", ended_utc="2026-12-14T12:00:01Z",
                case_return_code=0, assertion_outcome="PASS", expected_outcome="PASS",
                stdout_bytes=b"ok", stderr_bytes=b"", guard_custody_completed=True,
            )
            (Path(ev_empty_sums) / "RESULT_SHA256SUMS").write_text("", encoding="utf-8")
            launcher2 = root / "launcher2"
            launcher2.mkdir()
            out2 = json.dumps({"results": [{"test_id": "POC-AVL-13B", "evidence": ev_empty_sums}]}).encode()
            (launcher2 / "stdout.txt").write_bytes(out2)
            (launcher2 / "stderr.txt").write_bytes(b"")
            (launcher2 / "command.json").write_text(json.dumps(cmd))
            (launcher2 / "receipt.json").write_text(json.dumps({
                "command": cmd, "exit_code": 0, "output_sha256": hashlib.sha256(out2).hexdigest(),
                "source_unchanged": True, "candidate_commit": "a" * 40, "candidate_tree": "b" * 40,
                "cwd": str(root), "started_utc": "2026-12-14T12:00:00Z", "ended_utc": "2026-12-14T12:00:02Z",
            }))
            with self.assertRaises(ValueError):
                finalize_receipts(str(launcher2), str(cases))

        # B449-02-R2: entityName cannot override conflicting entityId; AVL-02C requires per-family sequences
        d04_grid = {"status": 200, "body": {"items": [{"id": "d4", "name": "branch-sw-02", "semanticState": "DOWN"}]}}
        wrong_id_alert = {"status": 200, "body": {"items": [
            {"entityId": "wrong-id", "entityName": "branch-sw-02", "semanticState": "DOWN", "lifecycleState": "NEW"}
        ]}}
        self.assertNotEqual("PASS", verify_availability_grid_case("POC-AVL-03", {"status": 200, "body": {}}, d04_grid, wrong_id_alert)[0])
        self.assertNotEqual("PASS", verify_batch_ingestion_case(
            "POC-AVL-02C", post_status=200, wm_before=10, wm_after=12,
            submitted_sequences={11, 12}, submitted_icmp_sequences={11}, submitted_numeric_sequences={12},
            persisted_icmp_sequences={11, 12}, persisted_numeric_sequences={999},
        )[0])

        # B449-03-R2: foreign ACK and NaN/negative drain elapsed time must not PASS
        self.assertNotEqual("PASS", verify_recovery_sequence_accounting(
            "POC-REC-02", generated_sequences={("e", "s", 11)}, acked_sequences={("e", "s", 999)},
            stored_sequences_list=[("e", "s", 11), ("e", "s", 999)], drain_elapsed_sec=1.0,
        )[0])
        self.assertNotEqual("PASS", verify_recovery_sequence_accounting(
            "POC-REC-02", generated_sequences={("e", "s", 11)}, acked_sequences={("e", "s", 11)},
            stored_sequences_list=[("e", "s", 11)], drain_elapsed_sec=float("nan"),
        )[0])

        # B449-06-R2: Plaintext ClickHouse URL or dev port rejected as core_url
        with tempfile.NamedTemporaryFile() as ca:
            ca.write(b"dummy-ca")
            ca.flush()
            with self.assertRaises(RuntimeError):
                PocLabClients("http://localhost:28123", "http://localhost:38123", "pg", "u", "db", "cu", "cp", ca_cert=ca.name)
            with self.assertRaises(RuntimeError):
                PocLabClients("https://localhost:28443", "http://localhost:38123", "pg", "u", "db", "cu", "cp", ca_cert=ca.name)


if __name__ == "__main__":
    unittest.main()
