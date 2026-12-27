import hashlib
import inspect
import json
import os
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

POC_POLICY_DIR = Path(__file__).resolve().parent
REPO_ROOT = POC_POLICY_DIR.parents[1]
POC_LAB_DIR = REPO_ROOT / "tests" / "poc_lab"
POC_LAB_A_DIR = REPO_ROOT / "tests" / "poc_lab_a"

for _p in (str(POC_POLICY_DIR), str(POC_LAB_DIR), str(POC_LAB_A_DIR)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

import activate_alert_policy as aap  # noqa: E402
import host_controller  # noqa: E402
from clients import Blocked  # noqa: E402


COMMIT_A = "a" * 40
TREE_A = "b" * 40
COMMIT_B = "c" * 40
TREE_B = "d" * 40


def _sample_definition(*, required_true_count: int = 2) -> dict:
    return {
        "schema_version": "1.0",
        "subject_selector": {
            "scope_kind": "TENANT",
            "scope_id": None,
            "metric_ref": None,
            "monitor_ref": None,
            "include_descendants": False,
        },
        "evidence_class": "DEVICE_DOWN",
        "root_condition": {"expr_id": "r", "kind": "STATIC", "input_ref": "icmp.reachability"},
        "recovery_condition": {
            "mode": "CONSECUTIVE",
            "required_true_count": required_true_count,
            "expr": {"expr_id": "rec", "kind": "STATIC", "input_ref": "icmp.reachability"},
        },
        "severity_mapping": {"on_true": "CRITICAL", "on_false": "CLEAR", "on_unknown": "PRESERVE_ACTIVE"},
        "evaluation_cadence": {"mode": "FIXED_INTERVAL", "interval_seconds": 30, "max_staleness_seconds": 90},
        "evidence_contract_ref": "contract-device-availability-v1",
        "metadata": {},
    }


class _StubApiClient:
    def __init__(
        self,
        *,
        tenant_id: str = "01940000-0000-7000-8000-000000000001",
        pre_existing_on_page2: bool = False,
        persisted_definition: dict | None = None,
        fail_advance_to: str | None = None,
    ):
        self.calls = []
        self.tenant_id = tenant_id
        self.policy_id = "01940000-0000-7000-8000-0000000000d1"
        self.state = "DRAFT" if pre_existing_on_page2 else None
        self.version = 1 if pre_existing_on_page2 else 0
        self.definition = persisted_definition or _sample_definition(required_true_count=2)
        self.backtest_ref = None
        self.shadow_ref = None
        self.activated_at = None
        self.activated_by = None
        self.pre_existing_on_page2 = pre_existing_on_page2
        self.fail_advance_to = fail_advance_to

    def request(self, method: str, path: str, body=None, extra_headers=None):
        self.calls.append((method, path, body, extra_headers))
        if method == "GET" and "/alert-policies?" in path:
            if "page=1" in path and self.pre_existing_on_page2:
                items = [
                    {
                        "policyId": f"01940000-0000-7000-8000-{i:012x}",
                        "tenantId": self.tenant_id,
                        "name": f"other-policy-{i}",
                        "lifecycleState": "ACTIVE",
                        "currentVersionNo": 1,
                        "version": 1,
                    }
                    for i in range(200)
                ]
                return {"status": 200, "body": {"items": items, "hasMore": True}}
            if "page=2" in path and self.pre_existing_on_page2:
                return {
                    "status": 200,
                    "body": {
                        "items": [
                            {
                                "policyId": self.policy_id,
                                "tenantId": self.tenant_id,
                                "name": aap.DEFAULT_POLICY_NAME,
                                "lifecycleState": self.state,
                                "currentVersionNo": 1,
                                "version": self.version,
                            }
                        ],
                        "hasMore": False,
                    },
                }
            items = []
            if self.state is not None:
                items.append({
                    "policyId": self.policy_id,
                    "tenantId": self.tenant_id,
                    "name": aap.DEFAULT_POLICY_NAME,
                    "lifecycleState": self.state,
                    "currentVersionNo": 1,
                    "version": self.version,
                })
            return {"status": 200, "body": {"items": items, "hasMore": False}}

        if method == "POST" and path.endswith("/alert-policies"):
            self.state = "DRAFT"
            self.version = 1
            self.definition = body["definition"]
            return {
                "status": 201,
                "body": {
                    "policyId": self.policy_id,
                    "tenantId": self.tenant_id,
                    "name": body["name"],
                    "lifecycleState": "DRAFT",
                    "currentVersionNo": 1,
                    "version": 1,
                },
            }

        if method == "POST" and path.endswith(f"/alert-policies/{self.policy_id}:advance"):
            if extra_headers.get("If-Match") != f'"{self.version}"' or body["expectedVersion"] != self.version:
                return {"status": 409, "body": {"code": "STALE_VERSION"}}
            to_state = body["toState"]
            if self.fail_advance_to == to_state:
                return {"status": 422, "body": {"code": "INJECTED_ADVANCE_FAILURE", "toState": to_state}}
            if to_state == "BACKTEST":
                self.backtest_ref = body["evidenceRef"]
            elif to_state == "SHADOW":
                self.shadow_ref = body["evidenceRef"]
            elif to_state == "ACTIVE":
                self.activated_at = "2026-12-14T14:00:00Z"
                self.activated_by = "admin-poc"
            self.state = to_state
            self.version += 1
            return {
                "status": 200,
                "body": {
                    "policyId": self.policy_id,
                    "tenantId": self.tenant_id,
                    "name": aap.DEFAULT_POLICY_NAME,
                    "lifecycleState": self.state,
                    "currentVersionNo": 1,
                    "version": self.version,
                },
            }

        if method == "GET" and path.endswith(f"/alert-policies/{self.policy_id}"):
            return {
                "status": 200,
                "body": {
                    "policyId": self.policy_id,
                    "tenantId": self.tenant_id,
                    "name": aap.DEFAULT_POLICY_NAME,
                    "lifecycleState": self.state,
                    "currentVersionNo": 1,
                    "version": self.version,
                },
            }

        if method == "GET" and path.endswith(f"/alert-policies/{self.policy_id}/versions/1"):
            return {
                "status": 200,
                "body": {
                    "policyId": self.policy_id,
                    "versionNo": 1,
                    "definition": self.definition,
                    "backtestRef": self.backtest_ref,
                    "shadowRef": self.shadow_ref,
                    "activatedAt": self.activated_at,
                    "activatedBy": self.activated_by,
                },
            }

        raise AssertionError(f"Unexpected call: {method} {path}")


def _write_valid_replay_bundle(
    base: Path,
    *,
    commit: str = COMMIT_A,
    tree: str = TREE_A,
) -> Path:
    base.mkdir(parents=True, exist_ok=True)
    df = _sample_definition(required_true_count=2)
    def_bytes = (json.dumps(df, indent=2) + "\n").encode("utf-8")
    def_sha = hashlib.sha256(def_bytes).hexdigest()

    bt_ticks = [
        {"tick": 1, "outcome": "FALSE", "semantic_state": "UNKNOWN", "consecutive_clear_count": 0, "recovery_qualified": False},
        {"tick": 2, "outcome": "FALSE", "semantic_state": "UNKNOWN", "consecutive_clear_count": 0, "recovery_qualified": False},
        {"tick": 3, "outcome": "TRUE", "semantic_state": "DOWN", "consecutive_clear_count": 0, "recovery_qualified": False},
        {"tick": 4, "outcome": "FALSE", "semantic_state": "DOWN", "consecutive_clear_count": 1, "recovery_qualified": False},
        {"tick": 5, "outcome": "FALSE", "semantic_state": "DOWN", "consecutive_clear_count": 1, "recovery_qualified": False},
        {"tick": 6, "outcome": "FALSE", "semantic_state": "UP", "consecutive_clear_count": 2, "recovery_qualified": True},
    ]
    sh_ticks = (
        [{"tick": i, "snmp_reachability": 1.0, "icmp_reachability": 1.0, "outcome": "FALSE", "semantic_state": "UP"} for i in range(1, 4)]
        + [{"tick": i, "snmp_reachability": 0.0, "icmp_reachability": 1.0, "outcome": "FALSE", "semantic_state": "UP"} for i in range(4, 8)]
        + [{"tick": 8, "snmp_reachability": 1.0, "icmp_reachability": 1.0, "outcome": "FALSE", "semantic_state": "UP"}]
        + [{"tick": i, "snmp_reachability": 1.0, "icmp_reachability": 1.0, "outcome": "UNKNOWN", "semantic_state": "UNKNOWN"} for i in range(9, 12)]
    )
    bt = {
        "mode": "OFFLINE_REPLAY",
        "replay_scenario": "D04_FAILURE_AND_RECOVERY",
        "execution_engine": aap.EXECUTION_ENGINE,
        "candidate_commit": commit,
        "candidate_tree": tree,
        "policy_definition_sha256": def_sha,
        "replay_passed": True,
        "live_shadow_validation": False,
        "limitation_id": "L-SHADOW",
        "alerts_fired": 1,
        "alerts_recovered": 1,
        "tick_count": len(bt_ticks),
        "ticks": bt_ticks,
    }
    sh = {
        "mode": "OFFLINE_REPLAY",
        "replay_scenario": "HEALTHY_ONLY_BASELINE",
        "execution_engine": aap.EXECUTION_ENGINE,
        "candidate_commit": commit,
        "candidate_tree": tree,
        "policy_definition_sha256": def_sha,
        "replay_passed": True,
        "live_shadow_validation": False,
        "limitation_id": "L-SHADOW",
        "alerts_fired": 0,
        "tick_count": len(sh_ticks),
        "ticks": sh_ticks,
    }
    gen_stdout = b"PocOfflinePolicyReplayCli stdout\n"
    gen_stderr = b"PocOfflinePolicyReplayCli stderr\n"
    gen_combined = gen_stdout + gen_stderr
    gen_sha = hashlib.sha256(gen_combined).hexdigest()
    exec_rec = {
        "schema_version": "1.0",
        "candidate_commit": commit,
        "candidate_tree": tree,
        "command": [
            "docker", "run", "--rm", "--network=none", aap.MAVEN_PINNED_IMAGE,
            "sh", "-c",
            f"com.platform.core.domain.alert.PocOfflinePolicyReplayCli --out-dir /out --candidate-commit {commit} --candidate-tree {tree}",
        ],
        "exit_code": 0,
        "output_archive_file": aap.GENERATOR_OUTPUT_FILENAME,
        "stdout_byte_length": len(gen_stdout),
        "stderr_byte_length": len(gen_stderr),
        "stdout_sha256": hashlib.sha256(gen_stdout).hexdigest(),
        "stderr_sha256": hashlib.sha256(gen_stderr).hexdigest(),
        "output_sha256": gen_sha,
        "execution_engine": aap.EXECUTION_ENGINE,
        "source_export": "git-archive",
        "m2_repo_mount": "/m2-repo:ro",
    }
    (base / aap.GENERATOR_OUTPUT_FILENAME).write_bytes(gen_combined)
    (base / "default-policy-definition.json").write_bytes(def_bytes)
    (base / "backtest-replay-receipt.json").write_text(json.dumps(bt), encoding="utf-8")
    (base / "shadow-replay-receipt.json").write_text(json.dumps(sh), encoding="utf-8")
    (base / "replay-execution-receipt.json").write_text(json.dumps(exec_rec), encoding="utf-8")
    return base


class _ResponseOverrideClient(_StubApiClient):
    def __init__(self, *, mutator):
        super().__init__()
        self._mutator = mutator

    def request(self, method: str, path: str, body=None, extra_headers=None):
        resp = super().request(method, path, body=body, extra_headers=extra_headers)
        return self._mutator(method, path, body, resp)


class ActivateAlertPolicyTest(unittest.TestCase):
    def test_r465_01_rejects_arbitrary_flags_only_and_relabelled_receipts_and_removes_replay_dir(self):
        # 1. --replay-dir CLI removed cleanly before git/docker
        self.assertEqual(2, aap.main(["--dry-run", "--tenant-id", "t1", "--replay-dir", "/tmp/fake"]))

        # 2. Flags-only arbitrary JSON receipt must FAIL (Codex negative 1)
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            _write_valid_replay_bundle(d, commit=COMMIT_A, tree=TREE_A)
            (d / "backtest-replay-receipt.json").write_text(json.dumps({
                "mode": "OFFLINE_REPLAY", "replay_passed": True, "live_shadow_validation": False, "nonce": 1,
            }))
            (d / "shadow-replay-receipt.json").write_text(json.dumps({
                "mode": "OFFLINE_REPLAY", "replay_passed": True, "live_shadow_validation": False, "nonce": 2,
            }))
            (d / "default-policy-definition.json").write_text("{}")
            with self.assertRaises(ValueError):
                aap.verify_generated_replay_bundle(d, expected_commit=COMMIT_A, expected_tree=TREE_A)

        # 3. Real receipts relabelled to another candidate commit/tree must FAIL (Codex negative 2)
        with tempfile.TemporaryDirectory() as tmp:
            d = _write_valid_replay_bundle(Path(tmp) / "replays", commit=COMMIT_A, tree=TREE_A)
            with self.assertRaises(ValueError):
                aap.verify_generated_replay_bundle(d, expected_commit=COMMIT_B, expected_tree=TREE_B)

    def test_r465_01_dirty_tree_or_existing_target_refused_and_archive_mounts_m2_repo_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()
            subprocess.run(["git", "-C", str(repo), "init", "-q"], check=True)
            (repo / "core").mkdir()
            (repo / "core" / "pom.xml").write_text("<project/>")
            subprocess.run(["git", "-C", str(repo), "add", "."], check=True)
            subprocess.run(
                ["git", "-C", str(repo), "-c", "user.name=t", "-c", "user.email=t@e.invalid", "commit", "-qm", "init"],
                check=True,
            )

            # Untracked file inside core -> refused
            (repo / "core" / "dirty.txt").write_text("dirty")
            with self.assertRaises(RuntimeError):
                aap._git_clean_head_and_tree(repo)
            (repo / "core" / "dirty.txt").unlink()

            # Pre-existing target -> refused
            (repo / "core" / "target").mkdir()
            with self.assertRaises(RuntimeError):
                aap._git_clean_head_and_tree(repo)

        src = inspect.getsource(aap.generate_replays_in_pinned_container)
        self.assertIn("git", src)
        self.assertIn("archive", src)
        self.assertIn(":/m2-repo:ro", src)
        self.assertIn("CanonicalLock", src)

    def test_r465_02_promotes_with_definition_match_and_refuses_drift_preserving_partial_audit(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            replay_dir = _write_valid_replay_bundle(root / "replays")
            bundle = aap.verify_generated_replay_bundle(replay_dir, expected_commit=COMMIT_A, expected_tree=TREE_A)

            client = _StubApiClient()
            res = aap.activate_policy(
                client=client,
                tenant_id="01940000-0000-7000-8000-000000000001",
                policy_name=aap.DEFAULT_POLICY_NAME,
                replay_bundle=bundle,
                audit_root=str(root / "audit"),
                candidate_commit=COMMIT_A,
                candidate_tree=TREE_A,
            )
            self.assertEqual("ACTIVE", res["final_state"])
            audit_dir = Path(res["audit_dir"])
            audit = json.loads((audit_dir / "policy-activation-audit.json").read_text(encoding="utf-8"))
            self.assertEqual(
                ["CREATE", "VERIFY_PRE_ADVANCE", "BACKTEST", "SHADOW", "ACTIVE", "VERIFY_READBACK"],
                [s["step"] for s in audit["steps"]],
            )
            chk = subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=audit_dir, capture_output=True, text=True, check=False)
            self.assertEqual(0, chk.returncode, chk.stdout + chk.stderr)

            # Codex negative: pre-existing DRAFT whose persisted requiredTrueCount drifted 2 -> 1 must FAIL before advance
            drifted_client = _StubApiClient(
                pre_existing_on_page2=True,
                persisted_definition=_sample_definition(required_true_count=1),
            )
            with self.assertRaises(RuntimeError) as ctx:
                aap.activate_policy(
                    client=drifted_client,
                    tenant_id="01940000-0000-7000-8000-000000000001",
                    policy_name=aap.DEFAULT_POLICY_NAME,
                    replay_bundle=bundle,
                    audit_root=str(root / "audit-drift"),
                    candidate_commit=COMMIT_A,
                    candidate_tree=TREE_A,
                )
            self.assertIn("drift", str(ctx.exception))
            self.assertFalse(any(m == "POST" and ":advance" in p for m, p, _, _ in drifted_client.calls))

            # Partial failure at SHADOW preserves failed step response in completed audit bundle
            fail_client = _StubApiClient(fail_advance_to="SHADOW")
            with self.assertRaises(RuntimeError):
                aap.activate_policy(
                    client=fail_client,
                    tenant_id="01940000-0000-7000-8000-000000000001",
                    policy_name=aap.DEFAULT_POLICY_NAME,
                    replay_bundle=bundle,
                    audit_root=str(root / "audit-partial"),
                    candidate_commit=COMMIT_A,
                    candidate_tree=TREE_A,
                )
            partial_audits = list((root / "audit-partial").rglob("policy-activation-audit.json"))
            self.assertEqual(1, len(partial_audits))
            partial = json.loads(partial_audits[0].read_text(encoding="utf-8"))
            self.assertEqual("FAILED", partial["final_state"])
            self.assertEqual(422, partial["steps"][-1]["status"])
            self.assertIn("INJECTED_ADVANCE_FAILURE", json.dumps(partial["steps"][-1]["error_body"]))

    def test_r465_03_direct_live_removed_and_session_contained_case_stays_hard_off(self):
        # 1. Direct --live refuses before files/Git/Docker
        self.assertEqual(2, aap.main(["--live", "--tenant-id", "t1"]))
        self.assertFalse(aap.LIVE_ACTIVATION_ENABLED)

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            priv = root / "priv"
            certs = priv / "certs"
            certs.mkdir(parents=True, mode=0o700)
            ca = certs / "ca.crt"
            ca.write_text("public-ca")
            ca.chmod(0o600)
            tok = root / "admin.token"
            tok.write_text("secret-token\n")
            tok.chmod(0o600)

            labels = {host_controller.OWNER: "poc-lab", host_controller.RUN: "r465", "com.docker.compose.project": "poc-lab"}
            net_row = {"kind": "network", "name": "poc-lab-r465-platform-net", "labels": labels, "consumers": []}
            binding = Mock()
            binding.harness_root = host_controller.REPO
            backend = Mock()
            backend.inventory.return_value = [net_row]
            session = SimpleNamespace(
                run="r465",
                private_root=priv,
                source_binding=binding,
                config={"networks": {"platform_net": {"name": net_row["name"]}}},
                backend=backend,
            )

            with patch.object(aap.launcher_host, "require_session"), \
                 patch.object(aap.launcher_host, "REPO", Path("/owned/harness")):
                session.source_binding.harness_root = Path("/owned/harness")
                # Contained case refuses while LIVE_ACTIVATION_ENABLED=False
                with self.assertRaises(Blocked):
                    aap.run_admitted_policy_activation_case(
                        session=session,
                        ca_file=ca,
                        token_file=tok,
                        tenant_id="01940000-0000-7000-8000-000000000001",
                    )

                cmd = aap.build_contained_policy_activation_argv(
                    session=session,
                    ca_file=ca,
                    token_file=tok,
                    tenant_id="01940000-0000-7000-8000-000000000001",
                    policy_name=aap.DEFAULT_POLICY_NAME,
                    name="poc-lab-r465-policy-1",
                )
                joined = " ".join(cmd)
                self.assertIn("--network poc-lab-r465-platform-net", joined)
                self.assertIn(f"{ca}:/poc/ca.crt:ro", joined)
                self.assertIn(f"{tok}:/poc/admin.token:ro", joined)
                self.assertIn("--core-url https://core:38443", joined)
                self.assertIn("--contained-session", joined)
                self.assertIn("--read-only", joined)
                self.assertIn("--cap-drop ALL", joined)
                self.assertNotIn("docker.sock", joined)
                self.assertNotIn("ca.key", joined)
                self.assertNotIn(f"{priv}:", joined)

    def test_dry_run_uses_clean_generator_and_writes_verifiable_bundle(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            repo.mkdir()
            subprocess.run(["git", "-C", str(repo), "init", "-q"], check=True)
            (repo / "x.txt").write_text("x")
            subprocess.run(["git", "-C", str(repo), "add", "."], check=True)
            subprocess.run(
                ["git", "-C", str(repo), "-c", "user.name=t", "-c", "user.email=t@e.invalid", "commit", "-qm", "init"],
                check=True,
            )
            commit = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD"], text=True).strip()
            tree = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD^{tree}"], text=True).strip()

            def _fake_gen(*, repo_root, out_dir, m2_dir):
                _write_valid_replay_bundle(out_dir, commit=commit, tree=tree)
                return json.loads((out_dir / "replay-execution-receipt.json").read_text())

            dry = aap.run_dry_run(
                repo_root=repo,
                audit_root=str(root / "dry-audit"),
                tenant_id="01940000-0000-7000-8000-000000000001",
                policy_name=aap.DEFAULT_POLICY_NAME,
                generator=_fake_gen,
            )
            self.assertEqual("DRY_RUN", dry["mode"])
            self.assertEqual(commit, dry["candidate_commit"])
            self.assertEqual(tree, dry["candidate_tree"])
            self.assertEqual(6, len(dry["planned_api_steps"]))

            src = (POC_POLICY_DIR / "activate_alert_policy.py").read_text(encoding="utf-8")
            self.assertNotIn("AlertPolicyRepository", src)
            self.assertNotIn("INSERT INTO", src)
            self.assertNotIn("ssl.CERT_NONE", src)

    def test_r465_01_activation_revalidates_bundle_bytes_and_refuses_mismatch_with_zero_mutations(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            replay_dir = _write_valid_replay_bundle(root / "replays", commit=COMMIT_A, tree=TREE_A)
            bundle = aap.verify_generated_replay_bundle(replay_dir, expected_commit=COMMIT_A, expected_tree=TREE_A)

            # 1. Valid bundle A passed with candidate B -> zero API calls, truthful failure audit
            client = _StubApiClient()
            with self.assertRaises(ValueError):
                aap.activate_policy(
                    client=client,
                    tenant_id="01940000-0000-7000-8000-000000000001",
                    policy_name=aap.DEFAULT_POLICY_NAME,
                    replay_bundle=bundle,
                    audit_root=str(root / "audit-mismatch"),
                    candidate_commit=COMMIT_B,
                    candidate_tree=TREE_B,
                )
            self.assertEqual([], client.calls)
            audits = list((root / "audit-mismatch").rglob("policy-activation-audit.json"))
            self.assertEqual(1, len(audits))
            failed = json.loads(audits[0].read_text(encoding="utf-8"))
            self.assertEqual("FAILED", failed["final_state"])
            self.assertEqual([], failed["steps"])
            self.assertEqual(COMMIT_B, failed["claimed_candidate_commit"])
            self.assertEqual(TREE_B, failed["claimed_candidate_tree"])
            self.assertEqual(COMMIT_A, failed["candidate_commit"])
            self.assertEqual(TREE_A, failed["candidate_tree"])
            self.assertEqual(COMMIT_A, failed["bundle_verified_identity"]["execution_candidate_commit"])
            chk = subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=audits[0].parent, capture_output=True, text=True, check=False)
            self.assertEqual(0, chk.returncode, chk.stdout + chk.stderr)

            # 2. Tampering mutable dict summary or raw bytes also refuses with zero API calls
            tampered_dict = dict(bundle)
            tampered_dict["candidate_commit"] = COMMIT_B
            client2 = _StubApiClient()
            with self.assertRaises(ValueError):
                aap.activate_policy(
                    client=client2,
                    tenant_id="01940000-0000-7000-8000-000000000001",
                    policy_name=aap.DEFAULT_POLICY_NAME,
                    replay_bundle=tampered_dict,
                    audit_root=str(root / "audit-tamper"),
                    candidate_commit=COMMIT_A,
                    candidate_tree=TREE_A,
                )
            self.assertEqual([], client2.calls)

    def test_r465_02_rejects_version_drift_and_wrong_policy_id_on_readback_and_advance(self):
        tenant = "01940000-0000-7000-8000-000000000001"
        wrong_id = "01940000-0000-7000-8000-00000000dead"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            replay_dir = _write_valid_replay_bundle(root / "replays", commit=COMMIT_A, tree=TREE_A)
            bundle = aap.verify_generated_replay_bundle(replay_dir, expected_commit=COMMIT_A, expected_tree=TREE_A)

            # 1. Read-back concurrent version drift (version 1 -> 2 with same definition/refs)
            def _version_drift(method, path, body, resp):
                if method == "GET" and path.endswith(f"/alert-policies/{_StubApiClient().policy_id}"):
                    resp["body"]["currentVersionNo"] = 2
                return resp

            c_ver = _ResponseOverrideClient(mutator=_version_drift)
            with self.assertRaises(RuntimeError) as ctx1:
                aap.activate_policy(
                    client=c_ver,
                    tenant_id=tenant,
                    policy_name=aap.DEFAULT_POLICY_NAME,
                    replay_bundle=bundle,
                    audit_root=str(root / "audit-ver-drift"),
                    candidate_commit=COMMIT_A,
                    candidate_tree=TREE_A,
                )
            self.assertIn("currentVersionNo drift", str(ctx1.exception))
            ver_audit = json.loads(next((root / "audit-ver-drift").rglob("policy-activation-audit.json")).read_text())
            self.assertEqual("FAILED", ver_audit["final_state"])
            self.assertEqual(1, ver_audit["version_no"])
            self.assertEqual(c_ver.policy_id, ver_audit["policy_id"])

            # 2. Read-back wrong policyId with matching tenant/name/definition/refs
            def _wrong_policy(method, path, body, resp):
                if method == "GET" and path.endswith(f"/alert-policies/{_StubApiClient().policy_id}"):
                    resp["body"]["policyId"] = wrong_id
                return resp

            c_pid = _ResponseOverrideClient(mutator=_wrong_policy)
            with self.assertRaises(RuntimeError) as ctx2:
                aap.activate_policy(
                    client=c_pid,
                    tenant_id=tenant,
                    policy_name=aap.DEFAULT_POLICY_NAME,
                    replay_bundle=bundle,
                    audit_root=str(root / "audit-pid-drift"),
                    candidate_commit=COMMIT_A,
                    candidate_tree=TREE_A,
                )
            self.assertIn("policyId drift", str(ctx2.exception))
            pid_audit = json.loads(next((root / "audit-pid-drift").rglob("policy-activation-audit.json")).read_text())
            self.assertEqual("FAILED", pid_audit["final_state"])
            self.assertEqual(c_pid.policy_id, pid_audit["policy_id"])

            # 3. Advance response drifting versionNo -> stops before next transition and preserves FAILED audit
            def _advance_drift(method, path, body, resp):
                if method == "POST" and path.endswith(":advance") and body and body.get("toState") == "BACKTEST":
                    resp["body"]["currentVersionNo"] = 2
                return resp

            c_adv = _ResponseOverrideClient(mutator=_advance_drift)
            with self.assertRaises(RuntimeError) as ctx3:
                aap.activate_policy(
                    client=c_adv,
                    tenant_id=tenant,
                    policy_name=aap.DEFAULT_POLICY_NAME,
                    replay_bundle=bundle,
                    audit_root=str(root / "audit-adv-drift"),
                    candidate_commit=COMMIT_A,
                    candidate_tree=TREE_A,
                )
            self.assertIn("currentVersionNo drift", str(ctx3.exception))
            self.assertFalse(any(m == "POST" and body and body.get("toState") == "SHADOW" for m, _, body, _ in c_adv.calls))

            # 4. Version endpoint response returning mismatched versionNo -> rejected
            def _version_body_drift(method, path, body, resp):
                if method == "GET" and "/versions/1" in path and resp["body"]["backtestRef"] is not None:
                    resp["body"]["versionNo"] = 2
                return resp

            c_vbody = _ResponseOverrideClient(mutator=_version_body_drift)
            with self.assertRaises(RuntimeError) as ctx4:
                aap.activate_policy(
                    client=c_vbody,
                    tenant_id=tenant,
                    policy_name=aap.DEFAULT_POLICY_NAME,
                    replay_bundle=bundle,
                    audit_root=str(root / "audit-vbody-drift"),
                    candidate_commit=COMMIT_A,
                    candidate_tree=TREE_A,
                )
            self.assertIn("version response identity/version drift", str(ctx4.exception))

    def test_r465_01_archives_true_generator_output_bytes_and_recomputes_receipt_from_audit_bundle(self):
        from contextlib import nullcontext

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            repo.mkdir()
            (repo / "core").mkdir()
            (repo / "core" / "pom.xml").write_text("<project/>")
            subprocess.run(["git", "-C", str(repo), "init", "-q"], check=True)
            subprocess.run(["git", "-C", str(repo), "add", "."], check=True)
            subprocess.run(
                ["git", "-C", str(repo), "-c", "user.name=t", "-c", "user.email=t@e.invalid", "commit", "-qm", "init"],
                check=True,
            )
            commit = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD"], text=True).strip()
            tree = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD^{tree}"], text=True).strip()
            m2 = root / "m2"
            (m2 / "repository").mkdir(parents=True)
            real_run = subprocess.run

            def _gen_with_real_archive(*, repo_root, out_dir, m2_dir):
                def _fake_docker_run(cmd, *args, **kwargs):
                    if cmd[0] == "docker":
                        _write_valid_replay_bundle(out_dir, commit=commit, tree=tree)
                        # Remove stub generator output & receipt so generate_replays_in_pinned_container writes real ones
                        (out_dir / aap.GENERATOR_OUTPUT_FILENAME).unlink()
                        (out_dir / "replay-execution-receipt.json").unlink()
                        return SimpleNamespace(returncode=0, stdout=b"REAL_GEN_STDOUT\n", stderr=b"REAL_GEN_STDERR\n")
                    return real_run(cmd, *args, **kwargs)

                with patch.object(aap.subprocess, "run", side_effect=_fake_docker_run):
                    return aap.generate_replays_in_pinned_container(
                        repo_root=repo_root, out_dir=out_dir, m2_dir=m2_dir, lock_factory=nullcontext
                    )

            dry = aap.run_dry_run(
                repo_root=repo,
                audit_root=str(root / "dry-audit"),
                tenant_id="01940000-0000-7000-8000-000000000001",
                policy_name=aap.DEFAULT_POLICY_NAME,
                m2_dir=m2,
                generator=_gen_with_real_archive,
            )
            audit_dir = Path(dry["audit_dir"])
            archived_bytes = (audit_dir / aap.GENERATOR_OUTPUT_FILENAME).read_bytes()
            exec_rec = json.loads((audit_dir / "replay-execution-receipt.json").read_text(encoding="utf-8"))
            self.assertEqual(b"REAL_GEN_STDOUT\nREAL_GEN_STDERR\n", archived_bytes)
            self.assertEqual(hashlib.sha256(archived_bytes).hexdigest(), exec_rec["output_sha256"])
            self.assertEqual(exec_rec["output_sha256"], dry["generator_output_sha256"])
            out_len = exec_rec["stdout_byte_length"]
            self.assertEqual(hashlib.sha256(archived_bytes[:out_len]).hexdigest(), exec_rec["stdout_sha256"])
            self.assertEqual(hashlib.sha256(archived_bytes[out_len:]).hexdigest(), exec_rec["stderr_sha256"])
            chk = subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=audit_dir, capture_output=True, text=True, check=False)
            self.assertEqual(0, chk.returncode, chk.stdout + chk.stderr)

            # Tampering archived output bytes must fail verification
            tamper_dir = root / "tamper-replay"
            _write_valid_replay_bundle(tamper_dir, commit=commit, tree=tree)
            (tamper_dir / aap.GENERATOR_OUTPUT_FILENAME).write_bytes(b"TAMPERED")
            with self.assertRaises(ValueError):
                aap.verify_generated_replay_bundle(tamper_dir, expected_commit=commit, expected_tree=tree)


if __name__ == "__main__":
    unittest.main()
