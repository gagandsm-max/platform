#!/usr/bin/env python3
"""
Governed POC alert policy activation setup (Stage A offline replay + #467 session live case, live OFF).

1. Generates two real offline replay receipts (D04 failure+recovery & healthy+debounce-negative baseline)
   by exporting a clean exact commit via `git archive` (no dirty tree, no stale `core/target`),
   acquiring the canonical host lease (`CanonicalLock`), mounting ONLY `.m2/repository` read-only inside
   a pinned `--network=none` Maven/Java container, and executing `PocOfflinePolicyReplayCli`.
2. Binds both receipts strictly to `execution_receipt` (commit, tree, definition SHA-256, scenario,
   engine, tick counts, command, exit code). No unverified `--replay-dir` import path exists.
3. Compares the installed Core policy's canonical definition, version, tenant, and policy identity
   before any lifecycle transition and again on read-back; writes complete audit bundles even on
   partial transition failures.
4. No direct `--live` CLI entry path exists: live activation moves inside `#467`'s admitted session
   through `build_contained_policy_activation_argv` and remains hard OFF (`LIVE_ACTIVATION_ENABLED=False`)
   until exact-head approval and Lead `STAGE B GO`.

Label: POC / NOT_CERTIFIED.
"""
from __future__ import annotations

import argparse
from contextlib import nullcontext
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import ssl
import stat
import subprocess
import sys
import tempfile
from typing import Any, Callable, Dict, List, Optional
import urllib.error
import urllib.parse
import urllib.request

POC_LAB_DIR = Path(__file__).resolve().parents[1] / "poc_lab"
POC_LAB_A_DIR = Path(__file__).resolve().parents[1] / "poc_lab_a"
for _p in (str(POC_LAB_DIR), str(POC_LAB_A_DIR)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

from clients import Blocked, private_file  # noqa: E402
from guard import CanonicalLock, OWNER, PROJECT, RUN, Refused, require_run  # noqa: E402
import host_controller as launcher_host  # noqa: E402

LIVE_ACTIVATION_ENABLED = False
MAVEN_PINNED_IMAGE = (
    "maven:3.9.9-eclipse-temurin-21-alpine@sha256:"
    "5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a"
)
DEFAULT_POLICY_NAME = "default-device-availability"
EXECUTION_ENGINE = "com.platform.core.domain.alert.ThresholdEvaluator"
PROTECTED_DEV_PORTS = frozenset({23000, 25432, 26379, 28123, 28443, 28445, 29000})
ALLOWED_CORE_ORIGINS = frozenset({
    ("https", "localhost", 38443),
    ("https", "127.0.0.1", 38443),
    ("https", "core", 38443),
})
MAX_HTTP_BODY = 2 * 1024 * 1024
HEX40_RE = re.compile(r"[0-9a-f]{40}")
HEX64_RE = re.compile(r"[0-9a-f]{64}")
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


def canonical_json_bytes(obj: Any) -> bytes:
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")


def canonical_sha256(obj: Any) -> str:
    return sha256_bytes(canonical_json_bytes(obj))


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
                parsed = {"raw": raw[:512]}
            return {"status": err.code, "body": parsed}
        except (urllib.error.URLError, TimeoutError, OSError):
            raise RuntimeError("BLOCKED: Core transport error (credentials/URL details suppressed)") from None


def _assert_safe_audit_root(audit_root: str) -> Path:
    root = Path(audit_root).resolve()
    repo_root = Path(__file__).resolve().parents[2].resolve()
    for protected in (repo_root, Path("/home/gagan/nms").resolve(), Path("/home/gagan/amrudai-evidence/runtime").resolve()):
        if root == protected or root.is_relative_to(protected) or protected.is_relative_to(root):
            raise ValueError(f"Audit root {root} overlaps protected source/runtime path {protected}")
    return root


def _write_exclusive(path: Path, data: bytes) -> None:
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data)


def _git_clean_head_and_tree(repo_root: Path) -> tuple[str, str]:
    repo_root = Path(repo_root).resolve()
    status = subprocess.check_output(
        ["git", "-C", str(repo_root), "status", "--porcelain", "--untracked-files=all"],
        text=True,
    )
    if status.strip():
        raise RuntimeError("BLOCKED: dirty or untracked checkout refused; clean checkout required")
    if (repo_root / "core" / "target").exists():
        raise RuntimeError("BLOCKED: pre-existing core/target refused; clean checkout without stale build artifacts required")
    sha = subprocess.check_output(["git", "-C", str(repo_root), "rev-parse", "HEAD"], text=True).strip()
    tree = subprocess.check_output(["git", "-C", str(repo_root), "rev-parse", "HEAD^{tree}"], text=True).strip()
    if not HEX40_RE.fullmatch(sha) or not HEX40_RE.fullmatch(tree):
        raise RuntimeError("BLOCKED: expected full 40-char hex git HEAD and tree SHA")
    return sha, tree


def generate_replays_in_pinned_container(
    *,
    repo_root: Path,
    out_dir: Path,
    m2_dir: Path = Path("/home/gagan/.m2"),
    lock_factory: Optional[Callable[[], Any]] = None,
) -> Dict[str, Any]:
    """Export clean core source via git archive and execute PocOfflinePolicyReplayCli under canonical lock."""
    commit_sha, tree_sha = _git_clean_head_and_tree(repo_root)
    m2_repo = (Path(m2_dir) / "repository").resolve()
    if not m2_repo.is_dir():
        raise RuntimeError(f"Offline Maven cache repository missing at {m2_repo}")

    out_dir = Path(out_dir).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    lock_cm = lock_factory() if lock_factory is not None else CanonicalLock()

    with tempfile.TemporaryDirectory(prefix="poc-policy-archive-") as arc_tmp:
        archive_dir = Path(arc_tmp)
        core_tar = archive_dir / "core.tar"
        subprocess.run(
            ["git", "-C", str(repo_root), "archive", "--format=tar", "-o", str(core_tar), commit_sha, "--", "core"],
            check=True,
            capture_output=True,
        )
        core_tar.chmod(0o600)
        inner_cmd = (
            "mkdir -p /tmp/build && tar -xf /src-archive/core.tar -C /tmp/build && "
            "cp -r /m2-repo /tmp/m2-repo && cd /tmp/build/core && "
            "mvn -B -o -Dmaven.repo.local=/tmp/m2-repo -DskipTests compile "
            "dependency:build-classpath -Dmdep.outputFile=/tmp/cp.txt && "
            'java -cp "/tmp/build/core/target/classes:$(cat /tmp/cp.txt)" '
            "com.platform.core.domain.alert.PocOfflinePolicyReplayCli "
            f"--out-dir /out --candidate-commit {commit_sha} --candidate-tree {tree_sha}"
        )
        argv = [
            "docker", "run", "--rm", "--network=none", "--cap-drop=ALL",
            "--security-opt=no-new-privileges:true",
            "--user", f"{os.getuid()}:{os.getgid()}",
            "--cpus=2", "--memory=2g",
            "-v", f"{archive_dir}:/src-archive:ro",
            "-v", f"{m2_repo}:/m2-repo:ro",
            "-v", f"{out_dir}:/out:rw",
            MAVEN_PINNED_IMAGE,
            "sh", "-c", inner_cmd,
        ]
        started = utc_now_iso()
        with lock_cm:
            proc = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=300)
        ended = utc_now_iso()

    combined = proc.stdout + proc.stderr
    receipt = {
        "schema_version": "1.0",
        "candidate_commit": commit_sha,
        "candidate_tree": tree_sha,
        "command": argv,
        "started_utc": started,
        "ended_utc": ended,
        "exit_code": proc.returncode,
        "output_sha256": sha256_bytes(combined),
        "execution_engine": EXECUTION_ENGINE,
        "source_export": "git-archive",
        "m2_repo_mount": "/m2-repo:ro",
    }
    _write_exclusive(out_dir / "replay-execution-receipt.json", (json.dumps(receipt, indent=2) + "\n").encode("utf-8"))
    if proc.returncode != 0:
        raise RuntimeError(f"Offline replay container failed (rc={proc.returncode}): {proc.stderr.decode('utf-8', 'replace')[-1000:]}")
    return receipt


def _read_regular_file(path: Path) -> bytes:
    info = path.lstat()
    if stat.S_ISLNK(info.st_mode) or not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > MAX_HTTP_BODY:
        raise ValueError(f"Artifact must be a bounded non-symlink singly-linked regular file: {path}")
    return path.read_bytes()


def verify_generated_replay_bundle(
    replay_dir: Path,
    *,
    expected_commit: str,
    expected_tree: str,
) -> Dict[str, Any]:
    """Verify receipts against execution provenance, candidate identity, definition hash, engine, and scenarios."""
    if not HEX40_RE.fullmatch(expected_commit or "") or not HEX40_RE.fullmatch(expected_tree or ""):
        raise ValueError("Invalid expected candidate commit or tree SHA")

    replay_dir = Path(replay_dir)
    exec_path = replay_dir / "replay-execution-receipt.json"
    bt_path = replay_dir / "backtest-replay-receipt.json"
    sh_path = replay_dir / "shadow-replay-receipt.json"
    def_path = replay_dir / "default-policy-definition.json"

    exec_bytes = _read_regular_file(exec_path)
    bt_bytes = _read_regular_file(bt_path)
    sh_bytes = _read_regular_file(sh_path)
    def_bytes = _read_regular_file(def_path)

    exec_rec = json.loads(exec_bytes)
    bt = json.loads(bt_bytes)
    sh = json.loads(sh_bytes)
    definition = json.loads(def_bytes)

    if exec_rec.get("exit_code") != 0 or not HEX64_RE.fullmatch(str(exec_rec.get("output_sha256", ""))):
        raise ValueError("Replay execution receipt failed or lacks output digest")
    if exec_rec.get("candidate_commit") != expected_commit or exec_rec.get("candidate_tree") != expected_tree:
        raise ValueError("Replay execution receipt candidate commit/tree mismatch")
    if exec_rec.get("source_export") != "git-archive" or exec_rec.get("m2_repo_mount") != "/m2-repo:ro":
        raise ValueError("Replay execution receipt lacks clean git-archive / m2-repo provenance")
    cmd = exec_rec.get("command")
    cmd_str = " ".join(cmd) if isinstance(cmd, list) else ""
    if (
        not isinstance(cmd, list)
        or MAVEN_PINNED_IMAGE not in cmd
        or "com.platform.core.domain.alert.PocOfflinePolicyReplayCli" not in cmd_str
        or f"--candidate-commit {expected_commit}" not in cmd_str
        or f"--candidate-tree {expected_tree}" not in cmd_str
    ):
        raise ValueError("Replay execution command mismatch against expected candidate/CLI")

    if not isinstance(definition, dict) or not definition.get("root_condition") or not definition.get("evidence_class"):
        raise ValueError("Policy definition artifact is empty or invalid")
    def_raw_sha = sha256_bytes(def_bytes)
    def_canon_sha = canonical_sha256(definition)

    for label, rec, scenario in (
        ("Backtest", bt, "D04_FAILURE_AND_RECOVERY"),
        ("Shadow", sh, "HEALTHY_ONLY_BASELINE"),
    ):
        if rec.get("mode") != "OFFLINE_REPLAY" or rec.get("replay_passed") is not True or rec.get("live_shadow_validation") is not False:
            raise ValueError(f"{label} receipt failed offline replay flags check")
        if rec.get("candidate_commit") != expected_commit or rec.get("candidate_tree") != expected_tree:
            raise ValueError(f"{label} receipt candidate_commit/candidate_tree mismatch")
        if rec.get("policy_definition_sha256") != def_raw_sha:
            raise ValueError(f"{label} receipt policy_definition_sha256 mismatch")
        if rec.get("replay_scenario") != scenario:
            raise ValueError(f"{label} receipt scenario mismatch: expected {scenario}")
        if rec.get("execution_engine") != EXECUTION_ENGINE:
            raise ValueError(f"{label} receipt execution_engine mismatch")
        ticks = rec.get("ticks")
        if not isinstance(ticks, list) or type(rec.get("tick_count")) is not int or rec["tick_count"] != len(ticks):
            raise ValueError(f"{label} receipt tick_count/ticks mismatch")

    bt_ticks = bt["ticks"]
    if len(bt_ticks) < 6 or bt.get("alerts_fired") != 1 or bt.get("alerts_recovered") != 1:
        raise ValueError("Backtest receipt lacks required failure+recovery tick proof")
    if bt_ticks[4].get("consecutive_clear_count") != 1 or bt_ticks[5].get("recovery_qualified") is not True:
        raise ValueError("Backtest receipt failed P-05 replay watermark or recovery tick assertion")

    sh_ticks = sh["ticks"]
    if len(sh_ticks) < 11 or sh.get("alerts_fired") != 0 or sh.get("limitation_id") != "L-SHADOW":
        raise ValueError("Shadow receipt lacks L-SHADOW healthy+debounce baseline proof")
    if any(t.get("semantic_state") == "DOWN" or t.get("outcome") == "TRUE" for t in sh_ticks):
        raise ValueError("Shadow receipt falsely fired DOWN in healthy-negative baseline")
    streak = 0
    max_streak = 0
    for t in sh_ticks:
        if t.get("snmp_reachability") == 0.0 and t.get("icmp_reachability") == 1.0:
            streak += 1
            max_streak = max(max_streak, streak)
        else:
            streak = 0
    if max_streak < 4:
        raise ValueError("Shadow receipt must exercise SNMP-only non-firing across >= 3-cycle debounce")

    bt_sha = sha256_bytes(bt_bytes)
    sh_sha = sha256_bytes(sh_bytes)
    if bt_sha == sh_sha:
        raise ValueError("backtestRef and shadowRef must reference distinct replay receipts")

    return {
        "execution_receipt_bytes": exec_bytes,
        "execution_receipt": exec_rec,
        "backtest_path": str(bt_path),
        "backtest_bytes": bt_bytes,
        "backtest_sha256": bt_sha,
        "shadow_path": str(sh_path),
        "shadow_bytes": sh_bytes,
        "shadow_sha256": sh_sha,
        "definition_path": str(def_path),
        "definition_bytes": def_bytes,
        "definition": definition,
        "definition_sha256": def_raw_sha,
        "canonical_definition_sha256": def_canon_sha,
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


def _verify_installed_policy_version(
    client: Any,
    *,
    tenant_id: str,
    policy_name: str,
    policy: Dict[str, Any],
    replay_bundle: Dict[str, Any],
    steps: List[Dict[str, Any]],
    step_label: str,
) -> Dict[str, Any]:
    policy_id = policy.get("policyId")
    version_no = policy.get("currentVersionNo")
    if not policy_id or type(version_no) is not int or version_no < 1:
        raise RuntimeError(f"Installed policy identity/version invalid: {policy}")
    if policy.get("tenantId") != tenant_id:
        raise RuntimeError(f"Installed policy tenantId mismatch: expected {tenant_id}, got {policy.get('tenantId')}")
    if policy.get("name") != policy_name:
        raise RuntimeError(f"Installed policy name mismatch: expected {policy_name}, got {policy.get('name')}")

    ver_path = f"/api/v1/tenants/{tenant_id}/alert-policies/{policy_id}/versions/{version_no}"
    get_ver = client.request("GET", ver_path)
    steps.append({
        "step": step_label,
        "timestamp_utc": utc_now_iso(),
        "method": "GET",
        "path": ver_path,
        "status": get_ver["status"],
        "policy_id": policy_id,
        "version_no": version_no,
    })
    if get_ver["status"] != 200 or not isinstance(get_ver["body"], dict):
        steps[-1]["error_body"] = get_ver.get("body")
        raise RuntimeError(f"Read installed policy version failed HTTP {get_ver['status']}: {get_ver['body']}")

    v_body = get_ver["body"]
    if v_body.get("policyId") != policy_id or v_body.get("versionNo") != version_no:
        raise RuntimeError("Installed policy version response policyId/versionNo mismatch")
    installed_def = v_body.get("definition")
    if not isinstance(installed_def, dict):
        raise RuntimeError("Installed policy version missing persisted definition payload (R465-02)")
    installed_sha = canonical_sha256(installed_def)
    if installed_sha != replay_bundle["canonical_definition_sha256"]:
        raise RuntimeError(
            f"Installed policy definition drift (R465-02): expected canonical sha256 "
            f"{replay_bundle['canonical_definition_sha256']}, got {installed_sha}"
        )
    return v_body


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
    """Create (if absent), verify definition binding, and promote policy via REST API only; preserves failed-step bundles."""
    safe_root = _assert_safe_audit_root(audit_root)
    stamp = utc_stamp_micros()
    audit_dir = safe_root / policy_name / stamp
    audit_dir.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    audit_dir.mkdir(mode=0o700, exist_ok=False)

    started_utc = utc_now_iso()
    steps: List[Dict[str, Any]] = []
    policy_id: Optional[str] = None
    version_no: Optional[int] = None
    final_state = "FAILED"

    try:
        policy = _find_policy_across_pages(client, tenant_id, policy_name)
        if policy is None:
            create_path = f"/api/v1/tenants/{tenant_id}/alert-policies"
            create_body = {
                "name": policy_name,
                "scope": {"scopeKind": "TENANT"},
                "definition": replay_bundle["definition"],
            }
            create_resp = client.request("POST", create_path, body=create_body)
            steps.append({
                "step": "CREATE",
                "timestamp_utc": utc_now_iso(),
                "method": "POST",
                "path": create_path,
                "status": create_resp["status"],
            })
            if create_resp["status"] != 201 or not isinstance(create_resp["body"], dict):
                steps[-1]["error_body"] = create_resp.get("body")
                raise RuntimeError(f"Create policy DRAFT failed HTTP {create_resp['status']}: {create_resp['body']}")
            policy = create_resp["body"]
            steps[-1].update({
                "policy_id": policy.get("policyId"),
                "version_no": policy.get("currentVersionNo"),
                "new_version": policy.get("version"),
                "lifecycle_state": policy.get("lifecycleState"),
            })

        # R465-02: Verify canonical definition, version, tenant, and policy ID BEFORE any advance.
        _verify_installed_policy_version(
            client,
            tenant_id=tenant_id,
            policy_name=policy_name,
            policy=policy,
            replay_bundle=replay_bundle,
            steps=steps,
            step_label="VERIFY_PRE_ADVANCE",
        )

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
            step_entry: Dict[str, Any] = {
                "step": to_state,
                "timestamp_utc": utc_now_iso(),
                "method": "POST",
                "path": adv_path,
                "status": adv_resp["status"],
                "policy_id": policy_id,
                "version_no": version_no,
                "expected_version": cur_ver,
                "evidence_ref": evidence_ref,
            }
            steps.append(step_entry)
            if adv_resp["status"] != 200 or not isinstance(adv_resp["body"], dict):
                step_entry["error_body"] = adv_resp.get("body")
                raise RuntimeError(f"Advance to {to_state} failed HTTP {adv_resp['status']}: {adv_resp['body']}")
            policy = adv_resp["body"]
            step_entry["new_version"] = policy.get("version")
            step_entry["lifecycle_state"] = policy.get("lifecycleState")
            if policy.get("lifecycleState") != to_state:
                raise RuntimeError(f"Expected lifecycleState {to_state}, got {policy.get('lifecycleState')}")

        # Authoritative API read-back verification (R465-02 read-back identity + definition check)
        get_policy = client.request("GET", f"/api/v1/tenants/{tenant_id}/alert-policies/{policy_id}")
        if get_policy["status"] != 200 or not isinstance(get_policy["body"], dict):
            steps.append({
                "step": "VERIFY_READBACK_POLICY",
                "timestamp_utc": utc_now_iso(),
                "method": "GET",
                "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{policy_id}",
                "status": get_policy["status"],
                "error_body": get_policy.get("body"),
            })
            raise RuntimeError(f"Verification policy read-back failed: {get_policy['status']}")
        p_body = get_policy["body"]
        v_body = _verify_installed_policy_version(
            client,
            tenant_id=tenant_id,
            policy_name=policy_name,
            policy=p_body,
            replay_bundle=replay_bundle,
            steps=steps,
            step_label="VERIFY_READBACK",
        )
        if p_body.get("lifecycleState") != "ACTIVE":
            raise RuntimeError(f"Final lifecycleState is {p_body.get('lifecycleState')}, expected ACTIVE")
        if v_body.get("backtestRef") != replay_bundle["backtest_sha256"] or v_body.get("shadowRef") != replay_bundle["shadow_sha256"]:
            raise RuntimeError("Persisted backtestRef/shadowRef mismatch against generated replay SHA-256 receipts")

        steps[-1]["lifecycle_state"] = p_body["lifecycleState"]
        steps[-1]["activated_by"] = v_body.get("activatedBy")
        steps[-1]["activated_at"] = v_body.get("activatedAt")
        final_state = p_body["lifecycleState"]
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
            "final_state": final_state,
            "backtest_receipt_sha256": replay_bundle["backtest_sha256"],
            "shadow_receipt_sha256": replay_bundle["shadow_sha256"],
            "definition_sha256": replay_bundle["definition_sha256"],
            "canonical_definition_sha256": replay_bundle["canonical_definition_sha256"],
            "limitation_id": "L-SHADOW",
            "limitation_note": LIMITATION_L_SHADOW,
            "candidate_commit": candidate_commit,
            "candidate_tree": candidate_tree,
            "steps": steps,
        }
        _write_audit_bundle(audit_dir, replay_bundle, "policy-activation-audit.json", audit_payload)
        return {"final_state": final_state, "policy_id": policy_id, "audit_dir": str(audit_dir)}
    except Exception as exc:
        failure_payload = {
            "schema_version": "1.0",
            "label": "POC / NOT_CERTIFIED",
            "mode": "API_PROMOTION",
            "started_utc": started_utc,
            "completed_utc": utc_now_iso(),
            "tenant_id": tenant_id,
            "policy_name": policy_name,
            "policy_id": policy_id,
            "version_no": version_no,
            "final_state": "FAILED",
            "error": str(exc),
            "backtest_receipt_sha256": replay_bundle["backtest_sha256"],
            "shadow_receipt_sha256": replay_bundle["shadow_sha256"],
            "definition_sha256": replay_bundle["definition_sha256"],
            "canonical_definition_sha256": replay_bundle["canonical_definition_sha256"],
            "limitation_id": "L-SHADOW",
            "limitation_note": LIMITATION_L_SHADOW,
            "candidate_commit": candidate_commit,
            "candidate_tree": candidate_tree,
            "steps": steps,
        }
        _write_audit_bundle(audit_dir, replay_bundle, "policy-activation-audit.json", failure_payload)
        raise


def run_dry_run(
    *,
    repo_root: Path,
    audit_root: str,
    tenant_id: str,
    policy_name: str,
    m2_dir: Path = Path("/home/gagan/.m2"),
    generator: Callable[..., Dict[str, Any]] = generate_replays_in_pinned_container,
) -> Dict[str, Any]:
    """Generate fresh offline replays from clean git archive commit inside pinned container and write DRY_RUN audit."""
    commit_sha, tree_sha = _git_clean_head_and_tree(repo_root)
    safe_root = _assert_safe_audit_root(audit_root)
    with tempfile.TemporaryDirectory(prefix="poc-policy-replay-") as tmp_dir:
        replay_dir = Path(tmp_dir)
        generator(repo_root=repo_root, out_dir=replay_dir, m2_dir=m2_dir)
        replay_bundle = verify_generated_replay_bundle(
            replay_dir,
            expected_commit=commit_sha,
            expected_tree=tree_sha,
        )

    stamp = utc_stamp_micros()
    audit_dir = safe_root / f"{policy_name}-dryrun" / stamp
    audit_dir.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    audit_dir.mkdir(mode=0o700, exist_ok=False)

    planned = [
        {"step": "CREATE_IF_ABSENT", "method": "POST", "path": f"/api/v1/tenants/{tenant_id}/alert-policies", "target_state": "DRAFT"},
        {"step": "VERIFY_PRE_ADVANCE", "method": "GET", "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{{policyId}}/versions/{{versionNo}}"},
        {"step": "BACKTEST", "method": "POST", "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{{policyId}}:advance", "evidence_ref": replay_bundle["backtest_sha256"]},
        {"step": "SHADOW", "method": "POST", "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{{policyId}}:advance", "evidence_ref": replay_bundle["shadow_sha256"]},
        {"step": "ACTIVE", "method": "POST", "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{{policyId}}:advance", "evidence_ref": replay_bundle["shadow_sha256"]},
        {"step": "VERIFY_READBACK", "method": "GET", "path": f"/api/v1/tenants/{tenant_id}/alert-policies/{{policyId}}/versions/{{versionNo}}"},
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
        "canonical_definition_sha256": replay_bundle["canonical_definition_sha256"],
        "limitation_id": "L-SHADOW",
        "limitation_note": LIMITATION_L_SHADOW,
        "candidate_commit": commit_sha,
        "candidate_tree": tree_sha,
        "planned_api_steps": planned,
    }
    _write_audit_bundle(audit_dir, replay_bundle, "dry-run-audit.json", payload)
    return {**payload, "audit_dir": str(audit_dir)}


def build_contained_policy_activation_argv(
    *,
    session: Any,
    ca_file: Path,
    token_file: Path,
    tenant_id: str,
    policy_name: str,
    name: str,
) -> List[str]:
    """Build hardened child container argv for policy activation inside #467's admitted session bridge."""
    launcher_host.require_session(session)
    require_run(session.run)
    binding = getattr(session, "source_binding", None)
    if binding is None:
        raise Blocked("BLOCKED: #467 source_binding required for admitted policy activation")
    binding.verify()
    if binding.harness_root != launcher_host.REPO:
        raise Blocked("BLOCKED: source harness differs from pinned #467 harness")

    ca = Path(ca_file)
    expected_ca = getattr(session, "private_root", Path("/invalid")) / "certs/ca.crt"
    if ca.resolve() != expected_ca:
        raise Blocked("BLOCKED: CA must be the admitted session canonical public CA")
    private_file(ca)
    tok = private_file(Path(token_file))

    network = session.config.get("networks", {}).get("platform_net", {}).get("name")
    if not isinstance(network, str) or not network.startswith(f"{PROJECT}-{session.run}-"):
        raise Blocked("BLOCKED: fixed run-owned bridge network required")
    rows = [r for r in session.backend.inventory() if r.get("kind") == "network" and r.get("name") == network]
    if len(rows) != 1 or any(
        rows[0].get("labels", {}).get(k) != v
        for k, v in ((OWNER, PROJECT), (RUN, session.run), ("com.docker.compose.project", PROJECT))
    ):
        raise Blocked("BLOCKED: transport network ownership not positively established")
    consumers = rows[0].get("consumers")
    if not isinstance(consumers, list) or any(
        any(
            c.get("labels", {}).get(k) != v
            for k, v in ((OWNER, PROJECT), (RUN, session.run), ("com.docker.compose.project", PROJECT))
        )
        for c in consumers
    ):
        raise Blocked("BLOCKED: transport network has foreign or unknown consumers")

    base = launcher_host.argv(launcher_host.REPO, name, session.run)
    base[base.index("--network") + 1] = network
    img_idx = base.index(launcher_host.IMAGE)
    return base[:img_idx] + [
        "--volume", f"{ca}:/poc/ca.crt:ro",
        "--volume", f"{tok}:/poc/admin.token:ro",
        "--workdir", "/src/tests/poc_policy_setup",
        "--env", "HTTP_PROXY=",
        "--env", "HTTPS_PROXY=",
        "--env", "ALL_PROXY=",
        launcher_host.IMAGE,
        "python3", "/src/tests/poc_policy_setup/activate_alert_policy.py",
        "--contained-session",
        "--tenant-id", tenant_id,
        "--policy-name", policy_name,
        "--core-url", "https://core:38443",
        "--ca-cert", "/poc/ca.crt",
        "--token-file", "/poc/admin.token",
    ]


def run_admitted_policy_activation_case(
    *,
    session: Any,
    ca_file: Path,
    token_file: Path,
    tenant_id: str,
    policy_name: str = DEFAULT_POLICY_NAME,
) -> Dict[str, Any]:
    """Admitted #467 session case entry; remains hard OFF until exact-head approval and Lead STAGE B GO."""
    launcher_host.require_session(session)
    require_run(session.run)
    binding = getattr(session, "source_binding", None)
    if binding is None:
        raise Blocked("BLOCKED: #467 source_binding required on admitted session")
    binding.verify()
    if not LIVE_ACTIVATION_ENABLED:
        raise Blocked(
            "BLOCKED: live alert policy activation stays disabled in Stage A pending #465 review and STAGE B GO; "
            f"policy={policy_name} tenant={tenant_id}"
        )
    raise Blocked("BLOCKED: Stage A refuses live policy activation")


def _write_audit_bundle(
    audit_dir: Path,
    replay_bundle: Dict[str, Any],
    audit_filename: str,
    audit_payload: Dict[str, Any],
) -> None:
    files = {
        "replay-execution-receipt.json": replay_bundle["execution_receipt_bytes"],
        "backtest-replay-receipt.json": replay_bundle["backtest_bytes"],
        "shadow-replay-receipt.json": replay_bundle["shadow_bytes"],
        "default-policy-definition.json": replay_bundle["definition_bytes"],
        audit_filename: (json.dumps(audit_payload, indent=2) + "\n").encode("utf-8"),
    }
    for name, content in files.items():
        _write_exclusive(audit_dir / name, content)
    sums = "".join(f"{sha256_bytes(files[name])}  {name}\n" for name in sorted(files))
    _write_exclusive(audit_dir / "SHA256SUMS", sums.encode("utf-8"))


def main(argv: Optional[List[str]] = None) -> int:
    raw_argv = list(sys.argv[1:] if argv is None else argv)
    # R465-01 & R465-03: Refuse removed --live / --replay-dir / --contained-session BEFORE Git/Docker/files.
    for forbidden in ("--live", "--replay-dir", "--contained-session"):
        if any(a == forbidden or a.startswith(f"{forbidden}=") for a in raw_argv):
            print(
                f"BLOCKED: {forbidden} is not permitted on direct CLI entry; live promotion runs only as an "
                "#467-admitted session case after STAGE B GO, and replays are always generated cleanly from git archive",
                file=sys.stderr,
            )
            return 2

    parser = argparse.ArgumentParser(description="POC alert policy clean offline replay setup (Stage A only)")
    parser.add_argument("--dry-run", action="store_true", help="Generate/verify real offline replay receipts & plan API calls")
    parser.add_argument("--tenant-id", required=True, help="Target tenant UUID")
    parser.add_argument("--policy-name", default=DEFAULT_POLICY_NAME)
    parser.add_argument("--audit-root", default="/home/gagan/amrudai-evidence/poc/antigravity/evidence/POC-POLICY-SETUP")
    parser.add_argument("--m2-dir", default="/home/gagan/.m2")
    args = parser.parse_args(raw_argv)

    if not args.dry_run:
        print("BLOCKED: Stage A requires --dry-run (no direct live CLI entry)", file=sys.stderr)
        return 2

    repo_root = Path(__file__).resolve().parents[2]
    res = run_dry_run(
        repo_root=repo_root,
        audit_root=args.audit_root,
        tenant_id=args.tenant_id,
        policy_name=args.policy_name,
        m2_dir=Path(args.m2_dir),
    )
    print(json.dumps(res, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
