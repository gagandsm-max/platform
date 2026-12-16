#!/usr/bin/env python3
"""Controls for WO-L3 route-independent approval/evidence/binding helpers (Stage A; live OFF)."""
from __future__ import annotations

import datetime as dt
import hashlib
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path

POC_B = Path(__file__).resolve().parent
if str(POC_B) not in sys.path:
    sys.path.insert(0, str(POC_B))

import wo_l3_evidence as w3  # noqa: E402


def _hex64(tag: str) -> str:
    return hashlib.sha256(tag.encode("utf-8")).hexdigest()


def _hex40(tag: str) -> str:
    return hashlib.sha1(tag.encode("utf-8")).hexdigest()


def _sample_approval_dict(*, now: dt.datetime) -> dict:
    issued = (now - dt.timedelta(hours=1)).strftime("%Y-%m-%dT%H:%M:%SZ")
    expires = (now + dt.timedelta(days=7)).strftime("%Y-%m-%dT%H:%M:%SZ")
    payload = {
        "schema_version": "POC_LAB_APPROVAL_CONTEXT_V1",
        "approval_id": "lead-note-7731631855",
        "recorded_by": "gagandsm-max",
        "founder_quote_ref": "comment-7730474388",
        "run_id": "wo-l3-test-01",
        "candidate_commit": _hex40("cand"),
        "candidate_tree": _hex40("tree"),
        "engineering_build_sha256": _hex64("eng-build"),
        "source_manifest_sha256": _hex64("manifest"),
        "deployment_id": "01940000-0000-7000-8000-000000000010",
        "deployment_epoch": 1,
        "proof_key_sha256": _hex64("real-proof-key"),
        "product_version": "1.0.0",
        "wire_profile": "amrudai.licence.wire.v0.1.0-s1-candidate",
        "trust_revision": 1,
        "tenant_id": "018f0e0a-0000-7000-8000-000000000001",
        "scope_id": "01940000-0000-7000-8000-000000000020",
        "kid": "lab-key-01",
        "spki_sha256": _hex64("real-spki"),
        "issued_utc": issued,
        "expires_utc": expires,
        "trust_class": "ENGINEERING_TRUST",
        "calibration_class": "PROVISIONAL_CALIBRATION",
        "limitations": ["AL-LIC-01", "AL-CAL-01"],
    }
    payload["approval_digest_sha256"] = w3.compute_approval_digest(payload)
    return payload


class WoL3EvidenceTest(unittest.TestCase):
    def test_live_stays_off_and_no_core_or_issuer_imports(self):
        self.assertFalse(w3.LIVE_ENABLED)
        src = (POC_B / "wo_l3_evidence.py").read_text(encoding="utf-8")
        for forbidden in ("PRIVATE KEY", "ECPrivateKey", "INSERT INTO", "EffectiveGrantVerifier("):
            self.assertNotIn(forbidden, src)

    def test_approval_context_binding_and_negative_refusals(self):
        now = dt.datetime(2026, 12, 15, 11, 0, 0, tzinfo=dt.timezone.utc)
        raw = _sample_approval_dict(now=now)
        ctx = w3.validate_approval_context(
            raw,
            now_utc=now,
            expected_manifest_sha256=raw["source_manifest_sha256"],
        )
        self.assertEqual("lead-note-7731631855", ctx.approval_id)
        self.assertEqual("gagandsm-max", ctx.recorded_by)

        # 1. Empty recorded_by or Founder-quoted manifest digest mismatch refuses
        bad_rec = dict(raw)
        bad_rec["recorded_by"] = " "
        bad_rec["approval_digest_sha256"] = w3.compute_approval_digest(bad_rec)
        with self.assertRaises(w3.WoL3Refused):
            w3.validate_approval_context(bad_rec, now_utc=now)
        with self.assertRaises(w3.WoL3Refused):
            w3.validate_approval_context(raw, now_utc=now, expected_manifest_sha256=_hex64("wrong-manifest"))

        # 2. Fabricated zero/repeated proof_key_sha256 or spki_sha256 refuses
        for field in ("proof_key_sha256", "spki_sha256"):
            for fake in ("0" * 64, "a" * 64):
                bad_hash = dict(raw)
                bad_hash[field] = fake
                bad_hash["approval_digest_sha256"] = w3.compute_approval_digest(bad_hash)
                with self.subTest(field=field, fake=fake), self.assertRaises(w3.WoL3Refused):
                    w3.validate_approval_context(bad_hash, now_utc=now)

        # 3. >14 day window refuses; expired context refuses (no 15-day grace)
        too_long = dict(raw)
        too_long["expires_utc"] = (now + dt.timedelta(days=15)).strftime("%Y-%m-%dT%H:%M:%SZ")
        too_long["approval_digest_sha256"] = w3.compute_approval_digest(too_long)
        with self.assertRaises(w3.WoL3Refused):
            w3.validate_approval_context(too_long, now_utc=now)

        expired_now = now + dt.timedelta(days=7, seconds=1)
        with self.assertRaises(w3.WoL3Refused):
            w3.validate_approval_context(raw, now_utc=expired_now)

        # 4. Digest mismatch refuses
        tampered = dict(raw)
        tampered["run_id"] = "tampered-run"
        with self.assertRaises(w3.WoL3Refused):
            w3.validate_approval_context(tampered, now_utc=now)

    def test_manifest_screenshot_and_export_evidence_by_filename_plus_digest(self):
        now = dt.datetime(2026, 12, 15, 11, 0, 0, tzinfo=dt.timezone.utc)
        ctx = w3.validate_approval_context(_sample_approval_dict(now=now), now_utc=now)
        with tempfile.TemporaryDirectory() as tmp:
            bundle = Path(tmp)
            (bundle / "screenshots").mkdir()
            (bundle / "exports").mkdir()
            (bundle / "source-manifest.json").write_text('{"manifest": true}\n', encoding="utf-8")
            (bundle / "screenshots" / "ui-01-health.png").write_bytes(b"\x89PNG\r\n\x1a\nFAKEPNG")
            (bundle / "exports" / "report.pdf").write_bytes(b"%PDF-1.4\nAmrudAi\n")
            (bundle / "exports" / "metrics.csv").write_text("device,state\nd01,UP\n", encoding="utf-8")

            index = w3.build_evidence_bundle_index(
                bundle_root=bundle,
                approval=ctx,
                artifacts=[
                    ("source-manifest.json", "manifest"),
                    ("screenshots/ui-01-health.png", "screenshot"),
                    ("exports/report.pdf", "pdf_export"),
                    ("exports/metrics.csv", "csv_export"),
                ],
            )
            verified = w3.verify_evidence_bundle_index(bundle_root=bundle, index=index, approval=ctx)
            self.assertEqual(4, len(verified.artifacts))
            self.assertEqual("ENGINEERING_TRUST", verified.trust_class)
            self.assertEqual("PROVISIONAL_CALIBRATION", verified.calibration_class)

            # Negative 1: forbidden report format (.html / .xlsx) refuses
            (bundle / "exports" / "bad.html").write_text("<html></html>", encoding="utf-8")
            with self.assertRaises(w3.WoL3Refused):
                w3.build_evidence_bundle_index(
                    bundle_root=bundle,
                    approval=ctx,
                    artifacts=[("exports/bad.html", "pdf_export")],
                )
            (bundle / "exports" / "bad.html").unlink()

            # Negative 2: path traversal or symlink refuses
            (bundle / "screenshots" / "link.png").symlink_to(bundle / "screenshots" / "ui-01-health.png")
            with self.assertRaises(w3.WoL3Refused):
                w3.build_evidence_bundle_index(
                    bundle_root=bundle,
                    approval=ctx,
                    artifacts=[("screenshots/link.png", "screenshot")],
                )
            (bundle / "screenshots" / "link.png").unlink()

            with self.assertRaises(w3.WoL3Refused):
                w3.build_evidence_bundle_index(
                    bundle_root=bundle,
                    approval=ctx,
                    artifacts=[("../outside.png", "screenshot")],
                )

            # Negative 3: byte tampering after indexing fails verification
            (bundle / "exports" / "metrics.csv").write_text("device,state\nd01,DOWN\n", encoding="utf-8")
            with self.assertRaises(w3.WoL3Refused):
                w3.verify_evidence_bundle_index(bundle_root=bundle, index=index, approval=ctx)

    def test_profile_catalogue_clock_resource_and_sensor_binding_and_bounded_deadline(self):
        now = dt.datetime(2026, 12, 15, 11, 0, 0, tzinfo=dt.timezone.utc)
        ctx = w3.validate_approval_context(_sample_approval_dict(now=now), now_utc=now)

        # Profile set must be exact {dev, identity, poc-engineering}
        self.assertEqual(frozenset({"dev", "identity", "poc-engineering"}), w3.validate_profile_set(["dev", "identity", "poc-engineering"]))
        for bad_profiles in (
            ["dev", "poc-engineering"],  # missing identity
            ["prod", "identity", "poc-engineering"],  # prod forbidden
            ["dev", "identity", "poc-engineering", "ha"],  # mixed domain
        ):
            with self.subTest(bad_profiles=bad_profiles), self.assertRaises(w3.WoL3Refused):
                w3.validate_profile_set(bad_profiles)
        with self.assertRaises(w3.WoL3Refused):
            w3.validate_profile_set(["dev", "identity", "poc-engineering"], hot_reload=True)

        catalogue = w3.validate_catalogue_binding(
            {
                "module_id": "CORE_MONITORING",
                "meter_key": "monitored.entities",
                "unit": "COUNT",
                "accounting_basis": "CANONICAL_ENTITY_COUNT",
                "revision": 1,
                "active": True,
                "approval_reference": ctx.approval_id,
            },
            approval=ctx,
        )

        # Clock must be real and not expired
        clock = w3.validate_clock_evidence(
            {
                "observed_utc": (now - dt.timedelta(seconds=10)).strftime("%Y-%m-%dT%H:%M:%SZ"),
                "clock_verified_until": (now + dt.timedelta(days=2)).strftime("%Y-%m-%dT%H:%M:%SZ"),
                "source": "postgres_clock_timestamp",
                "evidence_sha256": _hex64("clock-obs"),
            },
            now_utc=now,
        )
        with self.assertRaises(w3.WoL3Refused):
            w3.validate_clock_evidence(
                {
                    "observed_utc": now.strftime("%Y-%m-%dT%H:%M:%SZ"),
                    "clock_verified_until": (now + dt.timedelta(days=2)).strftime("%Y-%m-%dT%H:%M:%SZ"),
                    "source": "synthetic",
                    "evidence_sha256": _hex64("fake-clock"),
                },
                now_utc=now,
            )

        # Resource snapshot enforces <80% storage protection
        resources = w3.validate_resource_snapshot(
            {
                "mem_available_kib": 16_000_000,
                "disk_free_bytes": 50_000_000_000,
                "backing_filesystem_id": "/dev/nvme0n1p2",
                "max_storage_pct": 42.5,
                "collected_utc": now.strftime("%Y-%m-%dT%H:%M:%SZ"),
                "snapshot_sha256": _hex64("res-snap"),
                "measurement_status": "UNMEASURED_PROVISIONAL_HOST_SNAPSHOT",
            }
        )
        with self.assertRaises(w3.WoL3Refused):
            w3.validate_resource_snapshot(
                {
                    "mem_available_kib": 16_000_000,
                    "disk_free_bytes": 50_000_000_000,
                    "backing_filesystem_id": "/dev/nvme0n1p2",
                    "max_storage_pct": 80.0,
                    "collected_utc": now.strftime("%Y-%m-%dT%H:%M:%SZ"),
                    "snapshot_sha256": _hex64("res-snap-full"),
                    "measurement_status": "UNMEASURED_PROVISIONAL_HOST_SNAPSHOT",
                }
            )

        # Authentic Sensor binding refuses allow_all_tenant_entities=True and empty scope
        sensor = w3.validate_authentic_sensor_binding(
            {
                "sensor_id": "sensor-net-01",
                "tenant_id": ctx.tenant_id,
                "role": "NETWORK",
                "cert_fingerprint_sha256": _hex64("sensor-der-cert"),
                "active": True,
                "allow_all_tenant_entities": False,
                "allowed_entity_ids": ["01940000-0000-7000-8000-000000000101"],
                "applied_generation": 3,
                "last_contact_utc": (now - dt.timedelta(seconds=5)).strftime("%Y-%m-%dT%H:%M:%SZ"),
            },
            expected_tenant_id=ctx.tenant_id,
        )
        with self.assertRaises(w3.WoL3Refused):
            w3.validate_authentic_sensor_binding(
                {
                    "sensor_id": "sensor-net-01",
                    "tenant_id": ctx.tenant_id,
                    "role": "NETWORK",
                    "cert_fingerprint_sha256": _hex64("sensor-der-cert"),
                    "active": True,
                    "allow_all_tenant_entities": True,
                    "allowed_entity_ids": ["01940000-0000-7000-8000-000000000101"],
                    "applied_generation": 3,
                    "last_contact_utc": now.strftime("%Y-%m-%dT%H:%M:%SZ"),
                },
                expected_tenant_id=ctx.tenant_id,
            )

        # Bounded deadline = min(approval.expires, clock.clock_verified_until, key_valid_until, grant_expires_at)
        key_until = now + dt.timedelta(days=5)
        grant_until = now + dt.timedelta(days=10)
        res = w3.evaluate_admission_context(
            approval=ctx,
            profiles=["dev", "identity", "poc-engineering"],
            catalogue=catalogue,
            clock=clock,
            resources=resources,
            sensor=sensor,
            key_valid_until=key_until,
            grant_expires_at=grant_until,
            now_utc=now,
        )
        self.assertTrue(res.admitted)
        self.assertEqual(clock.clock_verified_until, res.effective_until)
        self.assertTrue(res.replay_and_ack_preserved)

        # Expired context denies admission while preserving replay/ACK/history continuity
        denied = w3.evaluate_admission_context(
            approval=ctx,
            profiles=["dev", "identity", "poc-engineering"],
            catalogue=catalogue,
            clock=clock,
            resources=resources,
            sensor=sensor,
            key_valid_until=key_until,
            grant_expires_at=grant_until,
            now_utc=now + dt.timedelta(days=8),
        )
        self.assertFalse(denied.admitted)
        self.assertIn("LICENCE_CONTEXT_EXPIRED", denied.denial_codes)
        self.assertTrue(denied.replay_and_ack_preserved)


if __name__ == "__main__":
    unittest.main()
