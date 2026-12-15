#!/usr/bin/env python3
"""Failing-first then green controls for build_compare (stdlib only)."""
from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from compare import run_comparison
from dockerfile_guard import find_jar_wildcard_copies
from synthetic import (
    clean_release_lab_pair,
    fixture_duplicate_factory,
    fixture_extra_class_in_release,
    fixture_pair_mismatch,
    fixture_release_with_seam,
    fixture_stale_jar_wildcard,
    fixture_unexplained_drift,
)


class BuildCompareFailingFirstTest(unittest.TestCase):
    def test_01_release_containing_seam_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fx = fixture_release_with_seam(Path(raw))
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
            )
            self.assertEqual("FAIL", report["verdict"])
            seam = [c for c in report["checks"] if c["id"] == "RELEASE_SEAM_SCAN"][0]
            self.assertEqual("FAIL", seam["verdict"])
            detail = json.dumps(seam)
            self.assertTrue(
                "SEAM_BOOLEAN_OPT_IN_CTOR" in detail
                or "SEAM_PROTECTED_TYPE_LITERAL" in detail
                or "SEAM_BOOLEAN_DESCRIPTOR" in detail,
                detail,
            )

    def test_02_extra_class_in_release_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fx = fixture_extra_class_in_release(Path(raw))
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
            )
            self.assertEqual("FAIL", report["verdict"])
            cross = [c for c in report["checks"] if c["id"] == "CROSS_FLAVOUR_DELTA"][0]
            self.assertEqual("FAIL", cross["verdict"])
            self.assertTrue(any(u[0] == "release_only" for u in cross.get("unexplained", [])))

    def test_03_duplicate_factory_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fx = fixture_duplicate_factory(Path(raw))
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
            )
            self.assertEqual("FAIL", report["verdict"])
            seam = [c for c in report["checks"] if c["id"] == "RELEASE_SEAM_SCAN"][0]
            self.assertEqual("FAIL", seam["verdict"])
            self.assertIn("DUPLICATE_FACTORY", json.dumps(seam))

    def test_04_unexplained_shared_byte_drift_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fx = fixture_unexplained_drift(Path(raw))
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
            )
            self.assertEqual("FAIL", report["verdict"])
            cross = [c for c in report["checks"] if c["id"] == "CROSS_FLAVOUR_DELTA"][0]
            self.assertEqual("FAIL", cross["verdict"])
            self.assertTrue(any(u[0] == "content_diff" for u in cross.get("unexplained", [])))

    def test_05_stale_jar_beside_wildcard_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fx = fixture_stale_jar_wildcard(Path(raw))
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
                delta_path=str(fx["delta"]),
                dockerfile=str(fx["dockerfile"]),
                copy_dir=str(fx["copy_dir"]),
                intended_jar=str(fx["intended_jar"]),
            )
            self.assertEqual("FAIL", report["verdict"])
            guard = [c for c in report["checks"] if c["id"] == "DOCKERFILE_COPY_GUARD"][0]
            self.assertEqual("FAIL", guard["verdict"])
            blob = json.dumps(guard)
            self.assertTrue(
                "DOCKERFILE_JAR_WILDCARD" in blob or "DOCKERFILE_STALE_OR_LAB_JAR_BESIDE" in blob,
                blob,
            )
            self.assertTrue(find_jar_wildcard_copies(Path(fx["dockerfile"]).read_text(encoding="utf-8")))

    def test_06_pair_mismatch_fails(self):
        with tempfile.TemporaryDirectory() as raw:
            fx = fixture_pair_mismatch(Path(raw))
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
            )
            self.assertEqual("FAIL", report["verdict"])
            pair = [c for c in report["checks"] if c["id"] == "RELEASE_PAIR_BYTE_IDENTICAL"][0]
            self.assertEqual("FAIL", pair["verdict"])

    def test_07_green_clean_pair_passes(self):
        with tempfile.TemporaryDirectory() as raw:
            fx = clean_release_lab_pair(Path(raw))
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
                delta_path=str(fx["delta"]),
                dockerfile=str(fx["dockerfile"]),
                copy_dir=str(fx["copy_dir"]),
                intended_jar=str(fx["intended_jar"]),
            )
            self.assertEqual("PASS", report["verdict"], json.dumps(report["checks"], indent=2))
            self.assertEqual("NOT_RUN", report["parentOutcome"])
            self.assertEqual("OFF", report["liveMode"])
            self.assertEqual(0, report["fail_count"])


if __name__ == "__main__":
    unittest.main()
