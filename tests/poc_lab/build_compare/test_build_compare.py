#!/usr/bin/env python3
"""Failing-first then green controls for build_compare (stdlib only).

Includes Codex BC477-01..04 red cases retained as author controls, plus javac
Java 21 look-alike seam shapes compiled --network=none.
"""
from __future__ import annotations

import json
import tempfile
import unittest
import zipfile
from pathlib import Path

from classfile import parse_class_file
from compare import SCHEMA, compare_flavours, run_comparison
from dockerfile_guard import bind_copy_to_intended, find_jar_wildcard_copies, guard_copy_directory
from inventory import JarInventory, inventory_jar
from seams import scan_release_seams
from synthetic import (
    clean_release_lab_pair,
    fixture_delta_wrong_pins,
    fixture_duplicate_archive_entries,
    fixture_duplicate_factory,
    fixture_exact_copy_wrong_archive,
    fixture_extra_class_in_release,
    fixture_javac_package_private_seams,
    fixture_pair_mismatch,
    fixture_release_with_seam,
    fixture_stale_jar_wildcard,
    fixture_unexplained_drift,
)

LOOKALIKE_ROOT = (
    Path(__file__).resolve().parent / "fixtures" / "seam_lookalikes" / "classes"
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
                expected_from_stage=fx.get("expected_from_stage"),
                approved_container_source_path=fx.get("approved_container_source_path"),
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
                expected_from_stage=str(fx["expected_from_stage"]),
                approved_container_source_path=str(fx["approved_container_source_path"]),
            )
            self.assertEqual("PASS", report["verdict"], json.dumps(report["checks"], indent=2))
            self.assertEqual("NOT_RUN", report["parentOutcome"])
            self.assertEqual("OFF", report["liveMode"])
            self.assertEqual(0, report["fail_count"])
            guard = [c for c in report["checks"] if c["id"] == "DOCKERFILE_COPY_GUARD"][0]
            self.assertEqual("PASS", guard["verdict"])
            self.assertTrue(guard.get("bindings"), guard)
            binding = guard["bindings"][0]
            self.assertEqual("builder", binding.get("stage"))
            self.assertEqual(
                fx["approved_container_source_path"],
                binding.get("source_normalized"),
            )
            self.assertEqual(64, len(binding.get("intended_sha256") or ""))
            self.assertTrue(binding.get("path_bound"))

    # --- BC477-01: package-private opt-in constructors (javac look-alikes) ---

    def test_08_javac_package_private_opt_in_constructors_rejected(self):
        for rel, simple, desc_substr in (
            (
                "com/platform/core/domain/licensing/EffectiveGrantVerifier.class",
                "EffectiveGrantVerifier",
                "(Z)V",
            ),
            (
                "com/platform/core/domain/provisioningprofile/QualifiedWorkloadModelService.class",
                "QualifiedWorkloadModelService",
                "ObjectMapper;Z)V",
            ),
        ):
            with self.subTest(cls=simple):
                blob = (LOOKALIKE_ROOT / rel).read_bytes()
                info = parse_class_file(blob)
                ctors = [m for m in info.methods if m.name == "<init>"]
                self.assertTrue(any(m.access == "package-private" for m in ctors), ctors)
                self.assertTrue(
                    any(desc_substr in m.descriptor for m in ctors),
                    [(m.access, m.descriptor) for m in ctors],
                )
                inv = JarInventory(
                    "lookalike",
                    len(blob),
                    "unused",
                    class_blobs={"BOOT-INF/classes/" + rel: blob},
                )
                findings = scan_release_seams(inv)
                self.assertTrue(
                    findings,
                    f"package-private boolean seam was accepted: {simple}",
                )
                self.assertTrue(
                    any(f.get("id") == "SEAM_BOOLEAN_OPT_IN_CTOR" for f in findings),
                    findings,
                )

        with tempfile.TemporaryDirectory() as raw:
            fx = fixture_javac_package_private_seams(Path(raw))
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
            )
            self.assertEqual("FAIL", report["verdict"])
            seam = [c for c in report["checks"] if c["id"] == "RELEASE_SEAM_SCAN"][0]
            self.assertEqual("FAIL", seam["verdict"])
            blob = json.dumps(seam)
            self.assertIn("EffectiveGrantVerifier", blob)
            self.assertIn("QualifiedWorkloadModelService", blob)

    # --- BC477-02: exact COPY must bind full path + stage to intended archive ---

    def test_09_exact_copy_of_lab_jar_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            (Path(d) / "release.jar").touch()
            (Path(d) / "lab.jar").touch()
            result = guard_copy_directory(
                dockerfile_text="COPY --from=builder /build/target/lab.jar /app/core.jar\n",
                directory=d,
                intended_jar_name="release.jar",
                expected_from_stage="builder",
                approved_container_source_path="/build/target/release.jar",
            )
            findings = result["findings"]
            self.assertTrue(findings, "exact COPY of lab.jar must fail when intended is release.jar")
            self.assertTrue(
                any(f.get("id") == "DOCKERFILE_COPY_WRONG_ARCHIVE" for f in findings),
                findings,
            )
            self.assertEqual("FAIL", result["status"])

        with tempfile.TemporaryDirectory() as raw:
            fx = fixture_exact_copy_wrong_archive(Path(raw))
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
                delta_path=str(fx["delta"]),
                dockerfile=str(fx["dockerfile"]),
                copy_dir=str(fx["copy_dir"]),
                intended_jar=str(fx["intended_jar"]),
                expected_from_stage="builder",
                approved_container_source_path="/build/target/release.jar",
            )
            self.assertEqual("FAIL", report["verdict"])
            guard = [c for c in report["checks"] if c["id"] == "DOCKERFILE_COPY_GUARD"][0]
            self.assertEqual("FAIL", guard["verdict"])

    def test_09b_codex_stale_full_path_same_basename_rejected(self):
        """Codex BC477-02 counterexample: same basename in wrong container path must fail.

        COPY --from=builder /stale/engineering/release.jar must not pass merely because
        the inspected local directory also contains release.jar.
        """
        with tempfile.TemporaryDirectory() as d:
            (Path(d) / "release.jar").write_bytes(b"approved archive fixture")
            result = guard_copy_directory(
                dockerfile_text=(
                    "COPY --from=builder /stale/engineering/release.jar /app/core.jar\n"
                ),
                directory=d,
                intended_jar_name="release.jar",
                expected_from_stage="builder",
                approved_container_source_path="/build/target/release.jar",
            )
            findings = result["findings"]
            self.assertTrue(
                findings,
                "COPY source path was not bound to the directory/artifact actually checked",
            )
            self.assertTrue(
                any(f.get("id") == "DOCKERFILE_COPY_SOURCE_MISMATCH" for f in findings),
                findings,
            )
            self.assertEqual("FAIL", result["status"])
            self.assertTrue(result.get("bindings"))
            self.assertEqual(
                "/stale/engineering/release.jar",
                result["bindings"][0].get("source_normalized"),
            )
            self.assertFalse(result["bindings"][0].get("path_bound"))

        # Without approved mapping, claim is NOT_VERIFIED (never certified) even if
        # basename+stage match a local release.jar.
        with tempfile.TemporaryDirectory() as d:
            (Path(d) / "release.jar").write_bytes(b"approved archive fixture")
            result = guard_copy_directory(
                dockerfile_text=(
                    "COPY --from=builder /stale/engineering/release.jar /app/core.jar\n"
                ),
                directory=d,
                intended_jar_name="release.jar",
                expected_from_stage="builder",
            )
            self.assertTrue(result["findings"])
            self.assertTrue(
                any(
                    f.get("id") == "DOCKERFILE_APPROVED_SOURCE_MISSING"
                    for f in result["findings"]
                ),
                result["findings"],
            )
            self.assertEqual("NOT_VERIFIED", result["status"])

    # --- BC477-05: copy-dir JAR digest must equal compared release pair ---

    def test_09c_bc477_05_renamed_lab_bytes_under_release_name_rejected(self):
        """Codex BC477-05 counterexample (failing-first then fix).

        Clean release/lab pair, correct full path and builder stage; only
        copy-dir/platform-core.jar replaced by lab archive bytes must NOT PASS.
        """
        with tempfile.TemporaryDirectory() as raw:
            fx = clean_release_lab_pair(Path(raw))

            def run():
                return run_comparison(
                    release_a=str(fx["release_a"]),
                    release_b=str(fx["release_b"]),
                    lab_a=str(fx["lab_a"]),
                    lab_b=str(fx["lab_b"]),
                    delta_path=str(fx["delta"]),
                    dockerfile=str(fx["dockerfile"]),
                    copy_dir=str(fx["copy_dir"]),
                    intended_jar=str(fx["intended_jar"]),
                    expected_from_stage=fx["expected_from_stage"],
                    approved_container_source_path=fx["approved_container_source_path"],
                )

            positive = run()
            self.assertEqual(
                "PASS",
                positive["verdict"],
                "valid matching positive must pass before negative",
            )
            digest_ok = [
                c for c in positive["checks"] if c["id"] == "COPY_DIGEST_EQUALS_RELEASE_PAIR"
            ][0]
            self.assertEqual("PASS", digest_ok["verdict"])

            # Codex counterexample: rename lab bytes onto the intended release filename.
            (fx["copy_dir"] / fx["intended_jar"]).write_bytes(fx["lab_a"].read_bytes())
            negative = run()
            self.assertNotEqual(
                "PASS",
                negative["verdict"],
                "lab archive renamed to intended release name must not PASS",
            )
            digest_fail = [
                c for c in negative["checks"] if c["id"] == "COPY_DIGEST_EQUALS_RELEASE_PAIR"
            ][0]
            self.assertEqual("FAIL", digest_fail["verdict"])

    def test_09d_bc477_05_neighbours_release_b_sibling_stale_binding(self):
        """Neighbours: release_b mismatch, differently-named sibling, stale intended_sha256."""
        with tempfile.TemporaryDirectory() as raw:
            fx = clean_release_lab_pair(Path(raw))
            # Neighbour 1: release_b diverges from release_a while copy matches release_a.
            fx["release_b"].write_bytes(fx["lab_a"].read_bytes())
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
                delta_path=str(fx["delta"]),
                dockerfile=str(fx["dockerfile"]),
                copy_dir=str(fx["copy_dir"]),
                intended_jar=str(fx["intended_jar"]),
                expected_from_stage=fx["expected_from_stage"],
                approved_container_source_path=fx["approved_container_source_path"],
            )
            self.assertNotEqual("PASS", report["verdict"])
            # RELEASE_PAIR_BYTE_IDENTICAL already fails; digest check must also FAIL.
            digest = [
                c for c in report["checks"] if c["id"] == "COPY_DIGEST_EQUALS_RELEASE_PAIR"
            ][0]
            self.assertEqual("FAIL", digest["verdict"])

        with tempfile.TemporaryDirectory() as raw:
            fx = clean_release_lab_pair(Path(raw))
            # Neighbour 2: differently named sibling holds correct release bytes;
            # intended name holds lab bytes — still REJECT (sibling must not rescue).
            (fx["copy_dir"] / "other-release.jar").write_bytes(fx["release_a"].read_bytes())
            (fx["copy_dir"] / fx["intended_jar"]).write_bytes(fx["lab_a"].read_bytes())
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
                delta_path=str(fx["delta"]),
                dockerfile=str(fx["dockerfile"]),
                copy_dir=str(fx["copy_dir"]),
                intended_jar=str(fx["intended_jar"]),
                expected_from_stage=fx["expected_from_stage"],
                approved_container_source_path=fx["approved_container_source_path"],
            )
            self.assertNotEqual("PASS", report["verdict"])
            digest = [
                c for c in report["checks"] if c["id"] == "COPY_DIGEST_EQUALS_RELEASE_PAIR"
            ][0]
            self.assertEqual("FAIL", digest["verdict"])
            self.assertTrue(
                digest["detail"].get("sibling_matches_release_but_intended_does_not"),
                digest["detail"],
            )

        with tempfile.TemporaryDirectory() as raw:
            fx = clean_release_lab_pair(Path(raw))
            # Neighbour 3: stale intended_sha256 in bindings disagrees with live copy.
            # Simulate by writing correct bytes then monkey-patching via a forged guard
            # path is hard; instead assert that after replacing copy bytes the recorded
            # binding hash from a prior PASS no longer equals the live copy (enforced
            # live: binding intended_sha256 must equal live copy_sha which must equal
            # release). Replace copy with lab; binding will record lab hash; release
            # pair still release — FAIL on digest inequality (already covered). Here
            # force a stale recorded value by rewriting binding after guard via a
            # direct helper call.
            from compare import _enforce_copy_digest_equals_release_pair
            from inventory import sha256_file

            live = sha256_file(str(fx["copy_dir"] / fx["intended_jar"]))
            stale = "0" * 64
            self.assertNotEqual(live, stale)
            check = _enforce_copy_digest_equals_release_pair(
                copy_dir=str(fx["copy_dir"]),
                intended_jar=str(fx["intended_jar"]),
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                bindings=[{"intended_sha256": stale, "path_bound": True}],
            )
            self.assertEqual("FAIL", check["verdict"])
            self.assertEqual("stale_or_invalid_intended_sha256", check["detail"]["reason"])

    def test_10_copy_variable_and_json_forms_fail_closed(self):
        var_findings = bind_copy_to_intended(
            dockerfile_text="COPY ${JAR_PATH} /app/core.jar\n",
            intended_jar_name="release.jar",
            expected_from_stage="builder",
            approved_container_source_path="/build/target/release.jar",
        )
        self.assertTrue(any(f.get("id") == "DOCKERFILE_COPY_VARIABLE" for f in var_findings), var_findings)

        json_findings = bind_copy_to_intended(
            dockerfile_text='COPY ["lab.jar", "/app/core.jar"]\n',
            intended_jar_name="release.jar",
            expected_from_stage="builder",
            approved_container_source_path="/build/target/release.jar",
        )
        self.assertTrue(
            any(f.get("id") == "DOCKERFILE_COPY_WRONG_ARCHIVE" for f in json_findings),
            json_findings,
        )

        stage_findings = bind_copy_to_intended(
            dockerfile_text="COPY --from=other /build/target/release.jar /app/core.jar\n",
            intended_jar_name="release.jar",
            expected_from_stage="builder",
            approved_container_source_path="/build/target/release.jar",
        )
        self.assertTrue(
            any(f.get("id") == "DOCKERFILE_COPY_STAGE_MISMATCH" for f in stage_findings),
            stage_findings,
        )
        self.assertTrue(
            any(f.get("severity") == "NOT_VERIFIED" for f in stage_findings),
            stage_findings,
        )

        trav_findings = bind_copy_to_intended(
            dockerfile_text="COPY --from=builder /build/../etc/release.jar /app/core.jar\n",
            intended_jar_name="release.jar",
            expected_from_stage="builder",
            approved_container_source_path="/build/target/release.jar",
        )
        self.assertTrue(
            any(f.get("id") == "DOCKERFILE_COPY_SOURCE_UNRESOLVABLE" for f in trav_findings),
            trav_findings,
        )

    # --- BC477-03: duplicate archive entries ---

    def test_11_duplicate_archive_entry_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            paths = []
            for flavour in ("release", "lab"):
                p = Path(d) / (flavour + ".jar")
                paths.append(p)
                with zipfile.ZipFile(p, "w") as z:
                    z.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
                    z.writestr("application.properties", "ordinary=true\n")
                    if flavour == "release":
                        z.writestr("application.properties", "ordinary=true\n")
            r = compare_flavours(
                release_jar=str(paths[0]),
                lab_jar=str(paths[1]),
                delta={"schema": SCHEMA, "allowed": []},
            )
            self.assertEqual("FAIL", r["verdict"], "duplicate inventory folded silently")
            self.assertTrue(
                any(c["id"] == "ARCHIVE_DUPLICATE_ENTRIES" for c in r["checks"]),
                r["checks"],
            )

        with tempfile.TemporaryDirectory() as raw:
            fx = fixture_duplicate_archive_entries(Path(raw))
            inv = inventory_jar(str(fx["release_a"]))
            self.assertEqual(["application.properties"], inv.duplicate_paths)

    # --- BC477-04: delta digest pins ---

    def test_12_provided_delta_digest_must_match(self):
        with tempfile.TemporaryDirectory() as d:
            paths = []
            for flavour in ("release", "lab"):
                p = Path(d) / (flavour + ".jar")
                paths.append(p)
                with zipfile.ZipFile(p, "w") as z:
                    z.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
                    z.writestr("application.properties", flavour)
            r = compare_flavours(
                release_jar=str(paths[0]),
                lab_jar=str(paths[1]),
                delta={
                    "schema": SCHEMA,
                    "allowed": [
                        {
                            "path": "application.properties",
                            "kind": "content_diff",
                            "reason": "test pinned delta",
                            "sha256_release": "0" * 64,
                            "sha256_lab": "0" * 64,
                        }
                    ],
                },
            )
            self.assertEqual("FAIL", r["verdict"], "reviewed delta digest was ignored")
            self.assertTrue(
                any(c["id"] == "DELTA_DIGEST_PINS" and c["verdict"] == "FAIL" for c in r["checks"]),
                r["checks"],
            )

        with tempfile.TemporaryDirectory() as raw:
            fx = fixture_delta_wrong_pins(Path(raw))
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
                delta_path=str(fx["delta"]),
            )
            self.assertEqual("FAIL", report["verdict"])
            pins = [c for c in report["checks"] if c["id"] == "DELTA_DIGEST_PINS"][0]
            self.assertEqual("FAIL", pins["verdict"])

    def test_13_unsupported_delta_kind_fails_closed(self):
        with tempfile.TemporaryDirectory() as raw:
            fx = clean_release_lab_pair(Path(raw))
            bad = Path(raw) / "bad-delta.json"
            bad.write_text(
                json.dumps(
                    {
                        "schema": SCHEMA,
                        "label": "POC / NOT_CERTIFIED",
                        "allowed": [
                            {
                                "path": "x",
                                "kind": "not_a_real_kind",
                                "reason": "should fail closed",
                            }
                        ],
                        "forbidden_in_release": [],
                    }
                ),
                encoding="utf-8",
            )
            report = run_comparison(
                release_a=str(fx["release_a"]),
                release_b=str(fx["release_b"]),
                lab_a=str(fx["lab_a"]),
                lab_b=str(fx["lab_b"]),
                delta_path=str(bad),
            )
            self.assertEqual("FAIL", report["verdict"])
            self.assertTrue(
                any(c["id"] == "DELTA_SCHEMA" and c["verdict"] == "FAIL" for c in report["checks"])
            )


if __name__ == "__main__":
    unittest.main()
