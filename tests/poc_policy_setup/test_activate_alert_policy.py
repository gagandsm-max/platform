import hashlib
import json
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from activate_alert_policy import (  # noqa: E402
    DEFAULT_POLICY_NAME,
    PromoteClient,
    activate_policy,
    load_verified_replay_bundle,
    run_dry_run,
)


class _StubApiClient:
    def __init__(self, *, pre_existing_on_page2: bool = False):
        self.calls = []
        self.policy_id = "01940000-0000-7000-8000-0000000000d1"
        self.state = "DRAFT" if pre_existing_on_page2 else None
        self.version = 1 if pre_existing_on_page2 else 0
        self.backtest_ref = None
        self.shadow_ref = None
        self.activated_at = None
        self.activated_by = None
        self.pre_existing_on_page2 = pre_existing_on_page2

    def request(self, method: str, path: str, body=None, extra_headers=None):
        self.calls.append((method, path, body, extra_headers))
        if method == "GET" and "/alert-policies?" in path:
            if "page=1" in path and self.pre_existing_on_page2:
                items = [
                    {
                        "policyId": f"01940000-0000-7000-8000-{i:012x}",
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
                                "name": DEFAULT_POLICY_NAME,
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
                items.append(
                    {
                        "policyId": self.policy_id,
                        "name": DEFAULT_POLICY_NAME,
                        "lifecycleState": self.state,
                        "currentVersionNo": 1,
                        "version": self.version,
                    }
                )
            return {"status": 200, "body": {"items": items, "hasMore": False}}

        if method == "POST" and path.endswith("/alert-policies"):
            self.state = "DRAFT"
            self.version = 1
            return {
                "status": 201,
                "body": {
                    "policyId": self.policy_id,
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
            if to_state == "BACKTEST":
                assert self.state == "DRAFT"
                self.backtest_ref = body["evidenceRef"]
            elif to_state == "SHADOW":
                assert self.state == "BACKTEST"
                assert self.backtest_ref
                self.shadow_ref = body["evidenceRef"]
            elif to_state == "ACTIVE":
                assert self.state == "SHADOW"
                assert self.backtest_ref and self.shadow_ref
                self.activated_at = "2026-12-14T14:00:00Z"
                self.activated_by = "admin-poc"
            else:
                return {"status": 400, "body": {"code": "INVALID_TRANSITION"}}
            self.state = to_state
            self.version += 1
            return {
                "status": 200,
                "body": {
                    "policyId": self.policy_id,
                    "name": DEFAULT_POLICY_NAME,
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
                    "name": DEFAULT_POLICY_NAME,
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
                    "backtestRef": self.backtest_ref,
                    "shadowRef": self.shadow_ref,
                    "activatedAt": self.activated_at,
                    "activatedBy": self.activated_by,
                },
            }

        raise AssertionError(f"Unexpected call: {method} {path}")


def _write_replay_bundle(base: Path) -> Path:
    base.mkdir(parents=True, exist_ok=True)
    bt = {
        "mode": "OFFLINE_REPLAY",
        "replay_scenario": "D04_FAILURE_AND_RECOVERY",
        "replay_passed": True,
        "live_shadow_validation": False,
        "limitation_id": "L-SHADOW",
    }
    sh = {
        "mode": "OFFLINE_REPLAY",
        "replay_scenario": "HEALTHY_ONLY_BASELINE",
        "replay_passed": True,
        "live_shadow_validation": False,
        "limitation_id": "L-SHADOW",
    }
    df = {
        "schema_version": "1.0",
        "subject_selector": {"scope_kind": "TENANT", "scope_id": None, "metric_filter": None, "tag_filter": None, "include_inactive": False},
        "evidence_class": "DEVICE_DOWN",
        "root_condition": {"expr_id": "r", "kind": "STATIC", "input_ref": "icmp.reachability"},
        "recovery_condition": None,
        "severity_mapping": {"on_true": "CRITICAL", "on_false": "CLEAR", "on_unknown": "PRESERVE_ACTIVE"},
        "evaluation_cadence": {"mode": "FIXED_INTERVAL", "interval_seconds": 30, "max_staleness_seconds": 90},
        "evidence_contract_ref": "contract-device-availability-v1",
        "annotations": {},
    }
    (base / "backtest-replay-receipt.json").write_text(json.dumps(bt), encoding="utf-8")
    (base / "shadow-replay-receipt.json").write_text(json.dumps(sh), encoding="utf-8")
    (base / "default-policy-definition.json").write_text(json.dumps(df), encoding="utf-8")
    return base


class ActivateAlertPolicyTest(unittest.TestCase):
    def test_promotes_draft_backtest_shadow_active_with_real_sha256_and_audit(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            replay_dir = _write_replay_bundle(root / "replays")
            bundle = load_verified_replay_bundle(replay_dir)
            self.assertNotEqual(bundle["backtest_sha256"], bundle["shadow_sha256"])

            client = _StubApiClient()
            audit_root = root / "audit"
            res = activate_policy(
                client=client,
                tenant_id="01940000-0000-7000-8000-000000000001",
                policy_name=DEFAULT_POLICY_NAME,
                replay_bundle=bundle,
                audit_root=str(audit_root),
                candidate_commit="a" * 40,
                candidate_tree="b" * 40,
            )
            self.assertEqual("ACTIVE", res["final_state"])
            self.assertEqual(bundle["backtest_sha256"], client.backtest_ref)
            self.assertEqual(bundle["shadow_sha256"], client.shadow_ref)

            audit_dir = Path(res["audit_dir"])
            audit = json.loads((audit_dir / "policy-activation-audit.json").read_text(encoding="utf-8"))
            self.assertEqual(["CREATE", "BACKTEST", "SHADOW", "ACTIVE", "VERIFY"], [s["step"] for s in audit["steps"]])
            self.assertEqual("L-SHADOW", audit["limitation_id"])
            chk = subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=audit_dir, capture_output=True, text=True, check=False)
            self.assertEqual(0, chk.returncode, chk.stdout + chk.stderr)

    def test_finds_existing_draft_on_page_two_and_rejects_identical_receipt_digests(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            replay_dir = _write_replay_bundle(root / "replays")
            bundle = load_verified_replay_bundle(replay_dir)

            client = _StubApiClient(pre_existing_on_page2=True)
            res = activate_policy(
                client=client,
                tenant_id="01940000-0000-7000-8000-000000000001",
                policy_name=DEFAULT_POLICY_NAME,
                replay_bundle=bundle,
                audit_root=str(root / "audit"),
                candidate_commit="a" * 40,
                candidate_tree="b" * 40,
            )
            self.assertEqual("ACTIVE", res["final_state"])
            self.assertFalse(any(m == "POST" and p.endswith("/alert-policies") for m, p, _, _ in client.calls))

            # Identical digests must fail closed
            (replay_dir / "shadow-replay-receipt.json").write_bytes((replay_dir / "backtest-replay-receipt.json").read_bytes())
            with self.assertRaises(ValueError):
                load_verified_replay_bundle(replay_dir)

    def test_strict_transport_and_dry_run_no_repo_writes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ca = root / "ca.crt"
            tok = root / "admin.token"
            ca.write_text("dummy", encoding="utf-8")
            tok.write_text("tok-secret\n", encoding="utf-8")
            os.chmod(tok, 0o600)

            with self.assertRaises(RuntimeError):
                PromoteClient("http://localhost:38443", str(ca), str(tok))
            with self.assertRaises(RuntimeError):
                PromoteClient("https://localhost:28443", str(ca), str(tok))
            os.chmod(tok, 0o644)
            with self.assertRaises(RuntimeError):
                PromoteClient("https://localhost:38443", str(ca), str(tok))

            replay_dir = _write_replay_bundle(root / "replays")
            dry = run_dry_run(
                replay_dir=str(replay_dir),
                audit_root=str(root / "dry-audit"),
                tenant_id="01940000-0000-7000-8000-000000000001",
                policy_name=DEFAULT_POLICY_NAME,
                candidate_commit="a" * 40,
                candidate_tree="b" * 40,
            )
            self.assertEqual("DRY_RUN", dry["mode"])
            self.assertEqual(len(dry["planned_api_steps"]), 5)

        src = Path(__file__).resolve().parent.joinpath("activate_alert_policy.py").read_text(encoding="utf-8")
        self.assertNotIn("AlertPolicyRepository", src)
        self.assertNotIn("INSERT INTO", src)
        self.assertNotIn("ssl.CERT_NONE", src)


if __name__ == "__main__":
    unittest.main()
