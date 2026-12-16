#!/usr/bin/env python3
"""Failing-first then green controls for soak analyzer (stdlib only).

Includes Codex S478-01..04 counterexamples as author failing-first controls.
"""

from __future__ import annotations

import hashlib
import json
import tempfile
import unittest
from datetime import timedelta
from pathlib import Path

from analyzer import (
    analyze,
    judge_clickhouse_growth,
    judge_completeness,
    judge_fault_execution_evidence,
    judge_frozen_scope,
    judge_kafka_growth,
    judge_log_rotation_disk,
    judge_logical_duplicates,
    judge_memory_growth,
    judge_obs_state_reconciliation,
    judge_peak_memory,
    judge_physical_fs_usage,
    judge_postgres_wal_growth,
    judge_restarts_oom,
    judge_scheduler_counters,
    judge_silent_loss,
    judge_spool_watermark,
    judge_storage_headroom_abort,
)
from fixtures import (
    T0,
    base_docker_stats,
    base_manifest,
    fixture_completeness_9949_fail,
    fixture_completeness_995_pass,
    fixture_extra_outage_fail,
    fixture_green,
    fixture_longer_outage_fail,
    fixture_lost_acked_fail,
    fixture_manifest_after_t0_fail,
    fixture_memory_growth_20_pass,
    fixture_memory_growth_201_fail,
    fixture_missing_hourly_not_measured,
    fixture_peak_90_pass,
    fixture_peak_901_fail,
    fixture_raw_dup_falsely_logical_fail,
    fixture_raw_dup_not_logical,
    fixture_restart_outside_fault_fail,
    fixture_unexplained_sensor_outage,
    write_bundle,
)
from live_adapters import LiveDisabledAdapter
from loader import SoakInputs


def _iso(dt):
    return dt.strftime("%Y-%m-%dT%H:%M:%SZ")


def _clause(report: dict, clause_id: str) -> dict:
    found = [c for c in report["clauses"] if c["id"] == clause_id]
    assert found, f"missing clause {clause_id}"
    return found[0]


def _full_stats_rows():
    return [
        {
            "container": c,
            "captured_at": _iso(T0 + timedelta(seconds=t)),
            "memory_usage_bytes": 1,
            "memory_limit_bytes": 2,
            "cpu_throttled_periods": 0,
        }
        for t in range(0, 86401, 60)
        for c in ("core", "sensor")
        if not (c == "core" and 43200 <= t < 43320)
    ]


def _full_slots():
    return [
        {
            "slot_id": f"{c}-{t}",
            "device_id": c,
            "scheduled_at": _iso(T0 + timedelta(seconds=t)),
            "sensor_up": True,
            "expected": 1,
            "attempted": 1,
            "completed": 1,
            "failed": 0,
            "missed": 0,
        }
        for t in range(0, 86400, 30)
        for c in [f"D{i:02}" for i in range(1, 11)]
    ]


class SoakAnalyzerFailingFirstTest(unittest.TestCase):
    def test_00_live_adapter_refuses(self):
        adapter = LiveDisabledAdapter()
        with self.assertRaises(RuntimeError):
            adapter.collect_manifest(Path("/tmp"))

    def test_01_completeness_995_pass(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_completeness_995_pass(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_COMPLETENESS_P17")
            self.assertEqual("PASS", c["verdict"], c)
            self.assertAlmostEqual(0.995, c["detail"]["ratio"], places=9)
            self.assertEqual("NOT_RUN", report["parent_outcomes"]["SOK-01"])

    def test_02_completeness_9949_fail(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_completeness_9949_fail(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_COMPLETENESS_P17")
            self.assertEqual("FAIL", c["verdict"], c)
            self.assertAlmostEqual(0.9949, c["detail"]["ratio"], places=9)

    def test_03_memory_growth_20_pass(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_memory_growth_20_pass(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_MEMORY_GROWTH_P18")
            self.assertEqual("PASS", c["verdict"], c)
            self.assertAlmostEqual(0.20, c["detail"]["growth"], places=9)

    def test_04_memory_growth_201_fail(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_memory_growth_201_fail(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_MEMORY_GROWTH_P18")
            self.assertEqual("FAIL", c["verdict"], c)
            self.assertAlmostEqual(0.201, c["detail"]["growth"], places=9)

    def test_05_peak_90_pass(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_peak_90_pass(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK02_PEAK_MEMORY_P19")
            self.assertEqual("PASS", c["verdict"], c)
            self.assertTrue(all(v <= 0.90 + 1e-12 for v in c["detail"]["peaks"].values()), c)

    def test_06_peak_901_fail(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_peak_901_fail(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK02_PEAK_MEMORY_P19")
            self.assertEqual("FAIL", c["verdict"], c)
            self.assertTrue(any(v > 0.90 for v in c["detail"]["peaks"].values()), c)

    def test_07_one_lost_acked_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_lost_acked_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("FAIL", _clause(report, "SOK01_ACKED_ACCOUNTING_P27")["verdict"])
            self.assertEqual("FAIL", _clause(report, "SOK01_SILENT_LOSS_P28")["verdict"])

    def test_08_manifest_declared_after_t0_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_manifest_after_t0_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("FAIL", _clause(report, "SOK01_MANIFEST_BEFORE_T0")["verdict"])

    def test_09_extra_outage_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_extra_outage_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("FAIL", _clause(report, "SOK01_CORE_OUTAGE_H12")["verdict"])

    def test_10_longer_outage_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_longer_outage_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("FAIL", _clause(report, "SOK01_CORE_OUTAGE_H12")["verdict"])

    def test_11_missing_hourly_not_measured(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_missing_hourly_not_measured(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_MEMORY_GROWTH_P18")
            self.assertEqual("NOT_MEASURED", c["verdict"], c)
            self.assertNotEqual("PASS", c["verdict"])

    def test_12_unexplained_sensor_outage_counts_against_completeness(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_unexplained_sensor_outage(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_COMPLETENESS_P17")
            self.assertEqual("FAIL", c["verdict"], c)
            self.assertEqual(5, c["detail"]["unexplained_sensor_outage_slots"])
            self.assertLess(c["detail"]["ratio"], 0.995)

    def test_13_restart_outside_fault_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_restart_outside_fault_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("FAIL", _clause(report, "SOK01_RESTART_OOM")["verdict"])

    def test_14_raw_duplicate_rows_not_logical_duplicates(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_raw_dup_not_logical(Path(raw))
            report = analyze(Path(raw))
            c = _clause(report, "SOK01_LOGICAL_DUPLICATE_RULE")
            self.assertEqual("PASS", c["verdict"], c)
            self.assertEqual(4, c["detail"]["raw_extra_rows"])
            self.assertEqual(0, c["detail"]["logical_duplicates"])

    def test_15_raw_dup_falsely_marked_logical_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_raw_dup_falsely_logical_fail(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual(
                "FAIL", _clause(report, "SOK01_LOGICAL_DUPLICATE_RULE")["verdict"]
            )

    def test_16_green_bundle_parents_still_not_run_and_store_clauses_not_measured(self):
        with tempfile.TemporaryDirectory() as raw:
            fixture_green(Path(raw))
            report = analyze(Path(raw))
            self.assertEqual("NOT_RUN", report["parent_outcomes"]["SOK-01"])
            self.assertEqual("NOT_RUN", report["parent_outcomes"]["SOK-02"])
            fails = [c for c in report["clauses"] if c["verdict"] == "FAIL"]
            self.assertEqual([], fails, fails)
            not_m = [c for c in report["clauses"] if c["verdict"] == "NOT_MEASURED"]
            # S478-01: mandatory store/scope/fault-execution clauses must surface as NOT_MEASURED
            self.assertGreater(len(not_m), 0, "unimplemented mandatory clauses must be NOT_MEASURED")
            # Sparse stats cannot PASS full-run peak/throttle
            self.assertNotEqual("PASS", _clause(report, "SOK02_PEAK_MEMORY_P19")["verdict"])
            self.assertNotEqual(
                "PASS", _clause(report, "SOK02_CPU_THROTTLING_RECORDED")["verdict"]
            )
            self.assertEqual("OFF", report["live"])
            self.assertTrue(report.get("coverage_map"))


class CodexS478Counterexamples(unittest.TestCase):
    """Codex S478-01..04 counterexamples retained as failing-first controls."""

    def test_two_stats_ticks_do_not_measure_24h_peaks(self):
        with tempfile.TemporaryDirectory() as d:
            fixture_green(Path(d))
            report = analyze(Path(d))
            for cid in ("SOK02_PEAK_MEMORY_P19", "SOK02_CPU_THROTTLING_RECORDED"):
                with self.subTest(clause=cid):
                    row = next(c for c in report["clauses"] if c["id"] == cid)
                    self.assertNotEqual(
                        "PASS",
                        row["verdict"],
                        "two ticks cannot measure 24h/60s coverage",
                    )

    def test_one_invalid_sensor_limit_cannot_be_hidden_by_other_valid_rows(self):
        rows = _full_stats_rows()
        # Corrupt one sensor sample limit to 0 while others remain valid.
        for row in rows:
            if row["container"] == "sensor" and row["captured_at"].endswith("00:01:00Z"):
                row["memory_limit_bytes"] = 0
                break
        inp = SoakInputs(Path("/tmp"), manifest=base_manifest(), docker_stats=rows)
        self.assertNotEqual("PASS", judge_peak_memory(inp)["verdict"])

    def test_claimed_fault_flag_cannot_excuse_wrong_container_and_time(self):
        inp = SoakInputs(
            Path("/tmp"),
            manifest=base_manifest(),
            restart_oom={
                "restarts": [
                    {
                        "container": "sensor",
                        "count": 1,
                        "at": _iso(T0 + timedelta(hours=1)),
                        "inside_declared_fault": True,
                    }
                ],
                "oom_kills": [],
            },
        )
        self.assertNotEqual("PASS", judge_restarts_oom(inp)["verdict"])

    def test_known_accepted_loss_missing_id_cannot_disappear(self):
        inp = SoakInputs(
            Path("/tmp"),
            manifest=base_manifest(),
            observations=[
                {"state": "accepted", "accounted": False, "acked_for_deletion": False}
            ],
        )
        self.assertNotEqual("PASS", judge_silent_loss(inp)["verdict"])

    def test_device_fault_does_not_exclude_other_nine_devices(self):
        manifest = base_manifest()
        manifest["fault_schedule"].append(
            {
                "id": "d09-flap",
                "kind": "DEVICE_FLAP",
                "start_offset_s": 3600,
                "duration_s": 900,
                "affects": ["D09"],
            }
        )
        rows = _full_slots()
        for row in rows:
            sec = int(row["slot_id"].rsplit("-", 1)[1])
            if 3600 <= sec < 4500 and row["device_id"] != "D09":
                row.update(completed=0, failed=1)
        inp = SoakInputs(Path("/tmp"), manifest=manifest, slots=rows)
        self.assertNotEqual(
            "PASS",
            judge_completeness(inp)["verdict"],
            "270 unrelated failures were excluded by D09 fault",
        )

    def test_completed_cannot_exceed_expected(self):
        rows = _full_slots()
        rows[0]["completed"] = 2
        self.assertNotEqual(
            "PASS",
            judge_completeness(
                SoakInputs(Path("/tmp"), manifest=base_manifest(), slots=rows)
            )["verdict"],
        )

    def test_absent_required_store_metrics_must_not_look_fully_measured(self):
        with tempfile.TemporaryDirectory() as d:
            fixture_green(Path(d))
            report = analyze(Path(d))
            self.assertGreater(
                report["SOK-01"]["clause_counts"]["NOT_MEASURED"],
                0,
                "unimplemented mandatory oracle clauses were omitted, not NOT_MEASURED",
            )




class CodexS478ResidualCounterexamples(unittest.TestCase):
    """Residual S478-01/S478-04 from CODEX REVIEW 7733698262 — failing-first."""

    STORE_FIELDS = (
        ("physical_filesystems", "SOK01_PHYSICAL_FS_USAGE", judge_physical_fs_usage),
        ("storage_headroom_abort", "SOK01_STORAGE_HEADROOM_ABORT", judge_storage_headroom_abort),
        ("clickhouse", "SOK01_CLICKHOUSE_GROWTH", judge_clickhouse_growth),
        ("kafka", "SOK01_KAFKA_GROWTH", judge_kafka_growth),
        ("postgres", "SOK01_POSTGRES_WAL_GROWTH", judge_postgres_wal_growth),
        ("spool", "SOK01_SPOOL_WATERMARK", judge_spool_watermark),
        ("container_logs", "SOK01_LOG_ROTATION_DISK", judge_log_rotation_disk),
    )

    def test_empty_store_objects_must_not_pass(self):
        empty = {name: {} for name, _, _ in self.STORE_FIELDS}
        inp = SoakInputs(Path("/tmp"), manifest=base_manifest(), store_metrics=empty)
        for name, clause_id, fn in self.STORE_FIELDS:
            with self.subTest(field=name):
                row = fn(inp)
                self.assertEqual(clause_id, row["id"])
                self.assertNotEqual(
                    "PASS",
                    row["verdict"],
                    f"empty {name} must not PASS",
                )
                self.assertEqual("NOT_MEASURED", row["verdict"], row)

    def test_fault_id_only_with_wrong_timing_must_not_pass(self):
        # Codex: known ID with start 1s / duration 0 / exit 1 is NOT the 120s outage at hour 12.
        inp = SoakInputs(
            Path("/tmp"),
            manifest=base_manifest(),
            fault_execution={
                "executed": [
                    {
                        "fault_id": "core-outage-h12",
                        "actual_start_offset_s": 1,
                        "actual_duration_s": 0,
                        "outcome": "FAILED",
                        "exit_code": 1,
                    }
                ]
            },
        )
        row = judge_fault_execution_evidence(inp)
        self.assertNotEqual("PASS", row["verdict"], row)

    def test_missing_declared_required_execution_must_not_pass(self):
        inp = SoakInputs(
            Path("/tmp"),
            manifest=base_manifest(),
            fault_execution={"executed": []},
        )
        row = judge_fault_execution_evidence(inp)
        self.assertNotEqual("PASS", row["verdict"], row)

    def test_scheduler_conservation_counterexample_fails(self):
        # expected1/attempted0/completed1/failed100/missed100 must FAIL
        slots = [
            {
                "slot_id": "bad-0",
                "device_id": "D01",
                "scheduled_at": _iso(T0),
                "sensor_up": True,
                "expected": 1,
                "attempted": 0,
                "completed": 1,
                "failed": 100,
                "missed": 100,
            }
        ]
        inp = SoakInputs(Path("/tmp"), manifest=base_manifest(), slots=slots)
        self.assertEqual("FAIL", judge_scheduler_counters(inp)["verdict"])
        self.assertNotEqual("PASS", judge_completeness(inp)["verdict"])

    def test_raw_row_count_zero_not_coerced_to_one(self):
        inp = SoakInputs(
            Path("/tmp"),
            observations=[
                {
                    "obs_id": "z",
                    "state": "accepted",
                    "acked_for_deletion": True,
                    "accounted": True,
                    "raw_row_count": 0,
                }
            ],
        )
        row = judge_obs_state_reconciliation(inp)
        self.assertNotEqual("PASS", row["verdict"], row)

    def test_accepted_accounted_acked_without_identity_not_measured(self):
        inp = SoakInputs(
            Path("/tmp"),
            observations=[
                {
                    "obs_id": "a1",
                    "state": "accepted",
                    "acked_for_deletion": True,
                    "accounted": True,
                    "raw_row_count": 1,
                    # no identity_evidence
                }
            ],
        )
        row = judge_obs_state_reconciliation(inp)
        self.assertEqual("NOT_MEASURED", row["verdict"], row)

    def test_bool_coercion_rejected_on_scheduler_counters(self):
        slots = [
            {
                "slot_id": "bool-0",
                "device_id": "D01",
                "scheduled_at": _iso(T0),
                "sensor_up": True,
                "expected": True,  # bool must not coerce to 1
                "attempted": True,
                "completed": True,
                "failed": False,
                "missed": False,
            }
        ]
        self.assertEqual(
            "FAIL",
            judge_scheduler_counters(
                SoakInputs(Path("/tmp"), manifest=base_manifest(), slots=slots)
            )["verdict"],
        )

    def test_duplicate_devices_fail_frozen_scope(self):
        m = base_manifest()
        m["frozen_candidate_sha"] = "a" * 40
        m["scenario_id"] = "SOK"
        m["devices_in_scope"] = [f"D{i:02}" for i in range(1, 10)] + ["D01"]  # 10 with dup
        self.assertEqual(
            "FAIL",
            judge_frozen_scope(SoakInputs(Path("/tmp"), manifest=m))["verdict"],
        )

    def test_memory_growth_not_measured_when_grid_incomplete(self):
        # Incomplete hourly grid => growth NOT_MEASURED (fail-closed / not PASS)
        with tempfile.TemporaryDirectory() as d:
            from fixtures import write_bundle, base_hourly

            write_bundle(
                Path(d),
                hourly=base_hourly(skip_hours={5}),
            )
            report = analyze(Path(d))
            row = next(c for c in report["clauses"] if c["id"] == "SOK01_MEMORY_GROWTH_P18")
            self.assertEqual("NOT_MEASURED", row["verdict"], row)
            self.assertNotEqual("PASS", row["verdict"])

    def test_headroom_continue_at_99pct_must_not_pass(self):
        # Codex 7734566309: capacity1000/used999/abort100/CONTINUE must not PASS.
        block = {
            "schema": "POC_SOAK_STORAGE_HEADROOM_V1",
            "captured_at": _iso(T0),
            "source": "lab",
            "capacity_bytes": 1000,
            "used_bytes": 999,
            "abort_before_pct": 100,
            "decision": "CONTINUE",
            "unit": "bytes",
        }
        inp = SoakInputs(
            Path("/tmp"),
            manifest=base_manifest(),
            store_metrics={"storage_headroom_abort": block},
        )
        row = judge_storage_headroom_abort(inp)
        self.assertNotEqual("PASS", row["verdict"], row)
        self.assertEqual("FAIL", row["verdict"], row)

    def test_headroom_below_80_positive_can_pass(self):
        block = {
            "schema": "POC_SOAK_STORAGE_HEADROOM_V1",
            "captured_at": _iso(T0),
            "source": "lab",
            "capacity_bytes": 1000,
            "used_bytes": 500,
            "abort_before_pct": 80,
            "decision": "CONTINUE",
            "unit": "bytes",
        }
        inp = SoakInputs(
            Path("/tmp"),
            manifest=base_manifest(),
            store_metrics={"storage_headroom_abort": block},
        )
        self.assertEqual("PASS", judge_storage_headroom_abort(inp)["verdict"])

    def test_stale_store_capture_outside_run_not_measured(self):
        # Codex 7736115334 S478-01: captured_at 2000-01-01 must not PASS for T0=2026-12-27.
        headroom = {
            "schema": "POC_SOAK_STORAGE_HEADROOM_V1",
            "captured_at": "2000-01-01T00:00:00Z",
            "source": "lab",
            "capacity_bytes": 1000,
            "used_bytes": 500,
            "abort_before_pct": 80,
            "decision": "CONTINUE",
            "unit": "bytes",
        }
        physical = {
            "schema": "POC_SOAK_PHYSICAL_FS_V1",
            "captured_at": "2000-01-01T00:00:00Z",
            "source": "lab",
            "filesystems": [
                {
                    "fs_id": "fs-a",
                    "used_bytes": 100,
                    "total_bytes": 1000,
                    "unit": "bytes",
                }
            ],
        }
        inp_h = SoakInputs(
            Path("/tmp"),
            manifest=base_manifest(),
            store_metrics={"storage_headroom_abort": headroom},
        )
        inp_p = SoakInputs(
            Path("/tmp"),
            manifest=base_manifest(),
            store_metrics={"physical_filesystems": physical},
        )
        for row in (
            judge_storage_headroom_abort(inp_h),
            judge_physical_fs_usage(inp_p),
        ):
            self.assertNotEqual("PASS", row["verdict"], row)
            self.assertEqual("NOT_MEASURED", row["verdict"], row)

    def test_duplicate_fs_id_and_used_above_total_must_not_pass(self):
        block = {
            "schema": "POC_SOAK_PHYSICAL_FS_V1",
            "captured_at": _iso(T0),
            "source": "lab",
            "filesystems": [
                {
                    "fs_id": "fs-a",
                    "used_bytes": 2000,
                    "total_bytes": 1000,
                    "unit": "bytes",
                },
                {
                    "fs_id": "fs-a",
                    "used_bytes": 2000,
                    "total_bytes": 1000,
                    "unit": "bytes",
                },
            ],
        }
        inp = SoakInputs(
            Path("/tmp"),
            manifest=base_manifest(),
            store_metrics={"physical_filesystems": block},
        )
        row = judge_physical_fs_usage(inp)
        self.assertNotEqual("PASS", row["verdict"], row)
        self.assertEqual("FAIL", row["verdict"], row)

    def test_postgres_wrong_unit_and_bad_sample_time_must_not_pass(self):
        block = {
            "schema": "POC_SOAK_POSTGRES_V1",
            "captured_at": "2000-01-01T00:00:00.000Z",
            "source": "lab",
            "unit": "oranges",
            "samples": [{"t": "not-a-time", "db_bytes": 0, "wal_bytes": 0}],
        }
        inp = SoakInputs(
            Path("/tmp"),
            manifest=base_manifest(),
            store_metrics={"postgres": block},
        )
        row = judge_postgres_wal_growth(inp)
        self.assertNotEqual("PASS", row["verdict"], row)
        self.assertEqual("NOT_MEASURED", row["verdict"], row)

    def test_identity_evidence_bare_string_not_measured(self):
        inp = SoakInputs(
            Path("/tmp"),
            observations=[
                {
                    "obs_id": "a1",
                    "state": "accepted",
                    "acked_for_deletion": True,
                    "accounted": True,
                    "raw_row_count": 1,
                    "identity_evidence": "looks-reconciled",
                }
            ],
        )
        row = judge_obs_state_reconciliation(inp)
        self.assertEqual("NOT_MEASURED", row["verdict"], row)

    def test_identity_evidence_unresolved_self_assert_not_measured(self):
        # Codex 7736115334 S478-04: matching labels + all-zero digest + missing source file.
        inp = SoakInputs(
            Path("/tmp"),
            observations=[
                {
                    "obs_id": "a1",
                    "state": "accepted",
                    "acked_for_deletion": True,
                    "accounted": True,
                    "raw_row_count": 1,
                    "identity_evidence": {
                        "schema": "POC_SOAK_IDENTITY_EVIDENCE_V1",
                        "obs_id": "a1",
                        "persisted_identity": "same-label",
                        "accepted_identity": "same-label",
                        "source": "nonexistent-reader-output",
                        "evidence_sha256": "0" * 64,
                    },
                }
            ],
        )
        row = judge_obs_state_reconciliation(inp)
        self.assertNotEqual("PASS", row["verdict"], row)
        self.assertEqual("NOT_MEASURED", row["verdict"], row)

    def test_identity_evidence_structured_can_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            payload = {
                "obs_id": "a1",
                "persisted_identity": "ent-1",
                "accepted_identity": "ent-1",
            }
            evidence_rel = "identity_evidence/a1.json"
            evidence_path = root / evidence_rel
            evidence_path.parent.mkdir(parents=True, exist_ok=True)
            raw = (json.dumps(payload, sort_keys=True) + "\n").encode("utf-8")
            evidence_path.write_bytes(raw)
            digest = hashlib.sha256(raw).hexdigest()
            inp = SoakInputs(
                root,
                observations=[
                    {
                        "obs_id": "a1",
                        "state": "accepted",
                        "acked_for_deletion": True,
                        "accounted": True,
                        "raw_row_count": 1,
                        "identity_evidence": {
                            "schema": "POC_SOAK_IDENTITY_EVIDENCE_V1",
                            "obs_id": "a1",
                            "persisted_identity": "ent-1",
                            "accepted_identity": "ent-1",
                            "source": evidence_rel,
                            "evidence_sha256": digest,
                        },
                    }
                ],
            )
            self.assertEqual("PASS", judge_obs_state_reconciliation(inp)["verdict"])


if __name__ == "__main__":
    unittest.main()
