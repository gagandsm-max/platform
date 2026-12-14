#!/usr/bin/env python3
"""
Governed POC alert policy activation setup (Stage A offline replay + Stage B admin REST promotion).

1. Generates two real offline replay receipts (D04 failure+recovery & healthy-only baseline) by
   executing the candidate's real compiled Core evaluator inside a pinned socket-free Maven/Java
   container (--network none).
2. Promotes the policy DRAFT -> BACKTEST -> SHADOW -> ACTIVE strictly through Core's ordinary REST
   API as an authenticated administrator using the real SHA-256 digests of those two receipts.
   Never uses repository writes, SQL inserts, product bootstrap bypasses, or literal references.
3. Writes an append-only, timestamped, SHA-256-indexed audit trail noting limitation L-SHADOW.

Label: POC / NOT_CERTIFIED.
"""
from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import os
import re
import shutil
import ssl
import stat
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional

MAVEN_PINNED_IMAGE = "maven:3.9.9-eclipse-temurin-21-alpine@sha256:5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a"
DEFAULT_POLICY_NAME = "default-device-availability"
PROTECTED_DEV_PORTS = frozenset({23000, 25432, 26379, 28123, 28443, 28445, 29000})
ALLOWED_CORE_ORIGINS = frozenset({
    ("https", "localhost", 38443),
    ("https", "127.0.0.1", 38443),
})
MAX_HTTP_BODY = 2 * 1024 * 1024
LIMITATION_L_SHADOW = (
    "L-SHADOW: In C385 the SHADOW stage is a lifecycle label without live telemetry evaluation "
    "(Platform_22 PRD-MIA-004 gap); the POC does not claim live shadow validation and uses "
    "real pre-promotion offline evaluator replay receipts."
)


def utc_now_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def utc_stamp_micros() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def is_allowed_core_url(url: str) -> bool:
    parsed = urllib.parse.urlsplit(url)
    try:
        port = parsed.port
    except ValueError:
        return False
    if port is None or port in PROTECTED_DEV_PORTS:
        return False
    return (
        (parsed.scheme, parsed.hostname, port) in ALLOWED_CORE_ORIGINS
        and parsed.username is None
        and parsed.password is None
        and not parsed.fragment
    )


class _StrictCoreRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not is_allowed_core_url(newurl):
            raise RuntimeError("BLOCKED: Core redirect left fixed poc-lab HTTPS Core origin")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def _require_private_regular_file(path_str: str, label: str, *, require_0600: bool) -> Path:
    if not path_str:
        raise RuntimeError(f"BLOCKED: {label} is required")
    p = Path(path_str)
    try:
        info = p.lstat()
    except OSError as exc:
        raise RuntimeError(f"BLOCKED: {label} missing at {path_str}") from exc
    if stat.S_ISLNK(info.st_mode) or not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
        raise RuntimeError(f"BLOCKED: {label} must be a non-symlink singly-linked regular file")
    if require_0600 and (info.st_mode & 0o077) != 0:
        raise RuntimeError(f"BLOCKED: {label} must have private permissions (0600)")
    return p


class PromoteClient:
    """Strict HTTPS-only Core admin API client for ordinary alert-policy creation and advancement."""

    def __init__(self, core_url: str, ca_cert_path: str, token_file_path: str) -> None:
        self.core_url = core_url.rstrip("/")
        if not is_allowed_core_url(self.core_url):
            raise RuntimeError("BLOCKED: core_url must target fixed poc-lab HTTPS Core origin (https://localhost:38443)")
        ca_file = _require_private_regular_file(ca_cert_path, "--ca-cert", require_0600=False)
        token_file = _require_private_regular_file(token_file_path, "--token-file", require_0600=True)
        token = token_file.read_text(encoding="utf-8").strip()
        if not token or any(ch in token for ch in ("\r", "\n")):
            raise RuntimeError("BLOCKED: --token-file must contain a single non-empty bearer token")
        self._token = token

        ctx = ssl.create_default_context(cafile=str(ca_file))
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.check_hostname = True
        ctx.verify_mode = ssl.CERT_REQUIRED
        self._ssl_ctx = ctx

    def request(
        self,
        method: str,
        path: str,
        body: Optional[Dict[str, Any]] = None,
        extra_headers: Optional[Dict[str, str]] = None,
    ) -> Dict[str, Any]:
        if not path.startswith("/api/v1/"):
            raise RuntimeError("BLOCKED: Core path must start with /api/v1/")
        url = f"{self.core_url}{path}"
        if not is_allowed_core_url(url):
            raise RuntimeError("BLOCKED: target URL left fixed poc-lab HTTPS Core origin")
        headers = {
            "Accept": "application/json",
            "Authorization": f"Bearer {self._token}",
        }
        if extra_headers:
            headers.update(extra_headers)
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        opener = urllib.request.build_opener(
            _StrictCoreRedirectHandler(),
            urllib.request.HTTPSHandler(context=self._ssl_ctx),
        )
        try:
            with opener.open(req, timeout=20) as resp:
                raw_bytes = resp.read(MAX_HTTP_BODY + 1)
                if len(raw_bytes) > MAX_HTTP_BODY or not is_allowed_core_url(resp.url):
                    raise RuntimeError("BLOCKED: Core response exceeded bounds or left fixed origin")
                raw = raw_bytes.decode("utf-8", errors="replace")
                return {"status": resp.status, "body": json.loads(raw) if raw.strip() else None}
        except urllib.error.HTTPError as err:
            raw_bytes = err.read(MAX_HTTP_BODY + 1)
            raw = raw_bytes.decode("utf-8", errors="replace")
            parsed = None
            try:
                parsed = json.loads(raw) if raw.strip() else None
            except json.JSONDecodeError:
                parsed = {"raw": raw}
            return {"status": err.code, "body": parsed}
        except (urllib.error.URLError, TimeoutError, OSError):
            raise RuntimeError("BLOCKED: Core transport error (credentials/URL details suppressed)") from None


def _assert_safe_audit_root(audit_root: str) -> Path:
    root = Path(audit_root).resolve()
    repo_root = Path(__file__).resolve().parents[2].resolve()
    for protected in (repo_root, Path("/home/gagan/nms").resolve(), Path("/home/gagan/amrudai-evidence/runtime").resolve()):
        if root == protected or root.is_relative_to(protected):
            raise ValueError(f"Audit root {root} lies inside protected source/runtime path {protected}")
    return root


def _write_exclusive(path: Path, data: bytes) -> None:
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data)


def generate_replays_in_pinned_container(
    *,
    repo_root: Path,
    out_dir: Path,
    candidate_commit: str,
    candidate_tree: str,
    m2_dir: Path = Path("/home/gagan/.m2"),
) -> Path:
    """Compile candidate Core and execute PocOfflinePolicyReplayCli inside pinned Maven 21 container (--network none)."""
    out_dir.mkdir(parents=True, exist_ok=True)
    core_dir = (repo_root / "core").resolve()
    if not core_dir.is_dir():
        raise RuntimeError(f"Core directory not found at {core_dir}")
    if not (m2_dir / "repository").is_dir():
        raise RuntimeError(f"Offline Maven cache repository missing at {m2_dir / 'repository'}")

    inner_cmd = (
        "cp -r /m2-ro /tmp/m2 && cp -r /src /tmp/build && cd /tmp/build && "
        "mvn -B -o -Dmaven.repo.local=/tmp/m2/repository -DskipTests compile "
        "dependency:build-classpath -Dmdep.outputFile=/tmp/cp.txt && "
        'java -cp "/tmp/build/target/classes:$(cat /tmp/cp.txt)" '
        "com.platform.core.domain.alert.PocOfflinePolicyReplayCli "
        f"--out-dir /out --candidate-commit {candidate_commit} --candidate-tree {candidate_tree}"
    )
    argv = [
        "docker", "run", "--rm", "--network=none", "--cpus=2", "--memory=2g",
        "-v", f"{core_dir}:/src:ro",
        "-v", f"{m2_dir.resolve()}:/m2-ro:ro",
        "-v", f"{out_dir.resolve()}:/out:rw",
        MAVEN_PINNED_IMAGE,
        "sh", "-c", inner_cmd,
    ]
    proc = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=300)
    if proc.returncode != 0:
        raise RuntimeError(f"Offline replay container failed (rc={proc.returncode}): {proc.stderr[-1000:]}")
    return out_dir


def load_verified_replay_bundle(replay_dir: Path) -> Dict[str, Any]:
    bt_path = Path(replay_dir) / "backtest-replay-receipt.json"
    sh_path = Path(replay_dir) / "shadow-replay-receipt.json"
    def_path = Path(replay_dir) / "default-policy-definition.json"
    for p in (bt_path, sh_path, def_path):
        if not p.is_file():
            raise ValueError(f"Missing replay artifact: {p}")

    bt_bytes = bt_path.read_bytes()
    sh_bytes = sh_path.read_bytes()
    def_bytes = def_path.read_bytes()

    bt = json.loads(bt_bytes)
    sh = json.loads(sh_bytes)
    definition = json.loads(def_bytes)

    if bt.get("mode") != "OFFLINE_REPLAY" or bt.get("replay_passed") is not True or bt.get("live_shadow_validation") is not False:
        raise ValueError("Backtest receipt failed offline replay verification")
    if sh.get("mode") != "OFFLINE_REPLAY" or sh.get("replay_passed") is not True or sh.get("live_shadow_validation") is not False:
        raise ValueError("Shadow receipt failed offline replay verification")

    bt_sha = sha256_bytes(bt_bytes)
    sh_sha = sha256_bytes(sh_bytes)
    if not re.fullmatch(r"[0-9a-f]{64}", bt_sha) or not re.fullmatch(r"[0-9a-f]{64}", sh_sha):
        raise ValueError("Invalid SHA-256 digest on offline replay receipt")
    if bt_sha == sh_sha:
        raise ValueError("backtestRef and shadowRef must reference distinct replay receipts")

    return {
        "backtest_path": str(bt_path),
        "backtest_bytes": bt_bytes,
        "backtest_sha256": bt_sha,
        "shadow_path": str(sh_path),
        "shadow_bytes": sh_bytes,
        "shadow_sha256": sh_sha,
        "definition_path": str(def_path),
        "definition_bytes": def_bytes,
        "definition": definition,
        "definition_sha256": sha256_bytes(def_bytes),
    }


def _find_policy_across_pages(client: Any, tenant_id: str, policy_name: str) -> Optional[Dict[str, Any]]:
    page = 1
    limit = 200
    while True:
        resp = client.request("GET", f"/api/v1/tenants/{tenant_id}/alert-policies?limit={limit}&page={page}")
        if resp["status"] != 200:
            raise RuntimeError(f"List alert policies failed HTTP {resp['status']}: {resp['body']}")
        body = resp["body"] or {}
        items = body.get("items") or []
        for item in items:
            if item.get("name") == policy_name:
                return item
        if len(items) < limit or not body.get("hasMore"):
            return None
        page += 1


def activate_policy(
    *,
    client: Any,
    tenant_id: str,
    policy_name: str,
    replay_bundle: Dict[str, Any],
    audit_root: str,
    candidate_commit: str,
    candidate_tree: str,
) -> Dict[str, Any]:
    """Create (if absent) and promote policy DRAFT -> BACKTEST -> SHADOW -> ACTIVE via REST API only."""
    safe_root = _assert_safe_audit_root(audit_root)
    stamp = utc_stamp_micros()
    audit_dir = safe_root / policy_name / stamp
    audit_dir.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    audit_dir.mkdir(mode=0o700, exist_ok=False)

    started_utc = utc_now_iso()
    steps: List[Dict[str, Any]] = []

    policy = _find_policy_across_pages(client, tenant_id, policy_name)
    if policy is None:
        create_path = f"/api/v1/tenants/{tenant_id}/alert-policies"
        create_body = {
            "name": policy_name,
            "scope": {"scopeKind": "TENANT"},
            "definition": replay_bundle["definition"],
        }
        create_resp = client.request("POST", create_path, body=create_body)
        if create_resp["status"] != 201 or not isinstance(create_resp["body"], dict):
            raise RuntimeError(f"Create policy DRAFT failed HTTP {create_resp['status']}: {create_resp['body']}")
        policy = create_resp["body"]
        steps.append({
            "step": "CREATE",
            "timestamp_utc": utc_now_iso(),
            "method": "POST",
            "path": create_path,
            "status": create_resp["status"],
            "policy_id": policy["policyId"],
            "version_no": policy["currentVersionNo"],
            "new_version": policy["version"],
            "lifecycle_state": policy["lifecycleState"],
        })

    policy_id = policy["policyId"]
    version_no = int(policy["currentVersionNo"])

    transitions = [
        ("DRAFT", "BACKTEST", replay_bundle["backtest_sha256"]),
        ("BACKTEST", "SHADOW", replay_bundle["shadow_sha256"]),
        ("SHADOW", "ACTIVE", replay_bundle["shadow_sha256"]),
    ]
    for expected_from, to_state, evidence_ref in transitions:
        cur_state = policy["lifecycleState"]
        if cur_state == "ACTIVE":
            break
        if cur_state != expected_from:
            continue
        cur_ver = int(policy["version"])
        adv_path = f"/api/v1/tenants/{tenant_id}/alert-policies/{policy_id}:advance"
        adv_body = {
            "versionNo": version_no,
            "toState": to_state,
            "evidenceRef": evidence_ref,
            "expectedVersion": cur_ver,
        }
        adv_resp = client.request(
            "POST", adv_path, body=adv_body, extra_headers={"If-Match": f'"{cur_ver}"'},
        )
        if adv_resp["status"] != 200 or not isinstance(adv_resp["body"], dict):
            raise RuntimeError(f"Advance to {to_state} failed HTTP {adv_resp['status']}: {adv_resp['body']}")
        policy = adv_resp["body"]
        if policy.get("lifecycleState") != to_state:
            raise RuntimeError(f"Expected lifecycleState {to_state}, got {policy.get('lifecycleState')}")
        steps.append({
            "step": to_state,
            "timestamp_utc": utc_now_iso(),
            "method": "POST",
            "path": adv_path,
            "status": adv_resp["status"],
            "policy_id": policy_id,
            "version_no": version_no,
            "expected_version": cur_ver,
            "new_version": policy["version"],
            "evidence_ref": evidence_ref,
            "lifecycle_state": policy["lifecycleState"],
        })

    # Authoritative API read-back verification
    get_policy = client.request("GET", f"/api/v1/tenants/{tenant_id}/alert-policies/{policy_id}")
    get_ver = client.request("GET", f"/api/v1/tenants/{tenant_id}/alert-policies/{policy_id}/versions/{version_no}")
    if get_policy["status"] != 200 or get_ver["status"] != 200:
        raise RuntimeError(f"Verification read-back failed: policy={get_policy['status']} version={get_ver['status']}")
    p_body = get_policy["body"]
    v_body = get_ver["body"]
    if p_body.get("lifecycleState") != "ACTIVE":
        raise RuntimeError(f"Final lifecycleState is {p_body.get('lifecycleState')}, expected ACTIVE")
    if v_body.get("backtestRef") != replay_bundle["backtest_sha256"] or v_body.get("shadowRef") != replay_bundle["shadow_sha256"]:
        raise RuntimeError("Persisted backtestRef/shadowRef mismatch against generated replay SHA-256 receipts")

    steps.append({
        "step": "VERIFY",
        "timestamp_utc": utc_now_iso(),
        "method": "GET",
        "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{policy_id}/versions/{version_no}",
        "status": 200,
        "policy_id": policy_id,
        "version_no": version_no,
        "lifecycle_state": p_body["lifecycleState"],
        "activated_by": v_body.get("activatedBy"),
        "activated_at": v_body.get("activatedAt"),
    })

    audit_payload = {
        "schema_version": "1.0",
        "label": "POC / NOT_CERTIFIED",
        "mode": "API_PROMOTION",
        "started_utc": started_utc,
        "completed_utc": utc_now_iso(),
        "tenant_id": tenant_id,
        "policy_name": policy_name,
        "policy_id": policy_id,
        "version_no": version_no,
        "final_state": p_body["lifecycleState"],
        "backtest_receipt_sha256": replay_bundle["backtest_sha256"],
        "shadow_receipt_sha256": replay_bundle["shadow_sha256"],
        "definition_sha256": replay_bundle["definition_sha256"],
        "limitation_id": "L-SHADOW",
        "limitation_note": LIMITATION_L_SHADOW,
        "candidate_commit": candidate_commit,
        "candidate_tree": candidate_tree,
        "steps": steps,
    }
    _write_audit_bundle(audit_dir, replay_bundle, "policy-activation-audit.json", audit_payload)
    return {"final_state": p_body["lifecycleState"], "policy_id": policy_id, "audit_dir": str(audit_dir)}


def run_dry_run(
    *,
    replay_dir: str,
    audit_root: str,
    tenant_id: str,
    policy_name: str,
    candidate_commit: str,
    candidate_tree: str,
) -> Dict[str, Any]:
    replay_bundle = load_verified_replay_bundle(Path(replay_dir))
    safe_root = _assert_safe_audit_root(audit_root)
    stamp = utc_stamp_micros()
    audit_dir = safe_root / f"{policy_name}-dryrun" / stamp
    audit_dir.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    audit_dir.mkdir(mode=0o700, exist_ok=False)

    planned = [
        {"step": "CREATE_IF_ABSENT", "method": "POST", "path": f"/api/v1/tenants/{tenant_id}/alert-policies", "target_state": "DRAFT"},
        {"step": "BACKTEST", "method": "POST", "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{{policyId}}:advance", "evidence_ref": replay_bundle["backtest_sha256"]},
        {"step": "SHADOW", "method": "POST", "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{{policyId}}:advance", "evidence_ref": replay_bundle["shadow_sha256"]},
        {"step": "ACTIVE", "method": "POST", "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{{policyId}}:advance", "evidence_ref": replay_bundle["shadow_sha256"]},
        {"step": "VERIFY", "method": "GET", "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{{policyId}}/versions/{{versionNo}}"},
    ]
    payload = {
        "schema_version": "1.0",
        "label": "POC / NOT_CERTIFIED",
        "mode": "DRY_RUN",
        "started_utc": utc_now_iso(),
        "tenant_id": tenant_id,
        "policy_name": policy_name,
        "backtest_receipt_sha256": replay_bundle["backtest_sha256"],
        "shadow_receipt_sha256": replay_bundle["shadow_sha256"],
        "definition_sha256": replay_bundle["definition_sha256"],
        "limitation_id": "L-SHADOW",
        "limitation_note": LIMITATION_L_SHADOW,
        "candidate_commit": candidate_commit,
        "candidate_tree": candidate_tree,
        "planned_api_steps": planned,
    }
    _write_audit_bundle(audit_dir, replay_bundle, "dry-run-audit.json", payload)
    return {**payload, "audit_dir": str(audit_dir)}


def _write_audit_bundle(
    audit_dir: Path,
    replay_bundle: Dict[str, Any],
    audit_filename: str,
    audit_payload: Dict[str, Any],
) -> None:
    files = {
        "backtest-replay-receipt.json": replay_bundle["backtest_bytes"],
        "shadow-replay-receipt.json": replay_bundle["shadow_bytes"],
        "default-policy-definition.json": replay_bundle["definition_bytes"],
        audit_filename: (json.dumps(audit_payload, indent=2) + "\n").encode("utf-8"),
    }
    for name, content in files.items():
        _write_exclusive(audit_dir / name, content)
    sums = "".join(f"{sha256_bytes(files[name])}  {name}\n" for name in sorted(files))
    _write_exclusive(audit_dir / "SHA256SUMS", sums.encode("utf-8"))


def _git_head_and_tree(repo_root: Path) -> tuple[str, str]:
    sha = subprocess.check_output(["git", "-C", str(repo_root), "rev-parse", "HEAD"], text=True).strip()
    tree = subprocess.check_output(["git", "-C", str(repo_root), "rev-parse", "HEAD^{tree}"], text=True).strip()
    return sha, tree


def main() -> int:
    parser = argparse.ArgumentParser(description="POC alert policy replay and API activation setup")
    parser.add_argument("--dry-run", action="store_true", help="Generate/verify real offline replay receipts & plan API calls without live Core writes")
    parser.add_argument("--live", action="store_true", help="Execute authenticated admin API promotion against fixed poc-lab HTTPS Core origin")
    parser.add_argument("--tenant-id", required=True, help="Target tenant UUID")
    parser.add_argument("--policy-name", default=DEFAULT_POLICY_NAME)
    parser.add_argument("--replay-dir", default="", help="Optional existing replay directory; when omitted, generates via pinned Maven container")
    parser.add_argument("--audit-root", default="/home/gagan/amrudai-evidence/poc/antigravity/evidence/POC-POLICY-SETUP")
    parser.add_argument("--core-url", default="")
    parser.add_argument("--ca-cert", default="")
    parser.add_argument("--token-file", default="")
    parser.add_argument("--m2-dir", default="/home/gagan/.m2")
    args = parser.parse_args()

    repo_root = Path(__file__).resolve().parents[2]
    commit_sha, tree_sha = _git_head_and_tree(repo_root)

    if args.dry_run and args.live:
        print("BLOCKED: specify either --dry-run or --live, not both", file=sys.stderr)
        return 2
    if not args.dry_run and not args.live:
        print("BLOCKED: specify --dry-run (Stage A) or --live (Stage B)", file=sys.stderr)
        return 2

    if args.replay_dir:
        replay_dir = Path(args.replay_dir)
        tmp_ctx = None
    else:
        tmp_ctx = tempfile.TemporaryDirectory(prefix="poc-policy-replay-")
        replay_dir = generate_replays_in_pinned_container(
            repo_root=repo_root,
            out_dir=Path(tmp_ctx.name),
            candidate_commit=commit_sha,
            candidate_tree=tree_sha,
            m2_dir=Path(args.m2_dir),
        )

    try:
        if args.dry_run:
            res = run_dry_run(
                replay_dir=str(replay_dir),
                audit_root=args.audit_root,
                tenant_id=args.tenant_id,
                policy_name=args.policy_name,
                candidate_commit=commit_sha,
                candidate_tree=tree_sha,
            )
            print(json.dumps(res, indent=2))
            return 0

        client = PromoteClient(args.core_url, args.ca_cert, args.token_file)
        bundle = load_verified_replay_bundle(replay_dir)
        res = activate_policy(
            client=client,
            tenant_id=args.tenant_id,
            policy_name=args.policy_name,
            replay_bundle=bundle,
            audit_root=args.audit_root,
            candidate_commit=commit_sha,
            candidate_tree=tree_sha,
        )
        print(json.dumps(res, indent=2))
        return 0
    finally:
        if tmp_ctx is not None:
            tmp_ctx.cleanup()


if __name__ == "__main__":
    sys.exit(main())
