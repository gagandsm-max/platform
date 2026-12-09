#!/usr/bin/env python3
"""GitHub-hosted runner adapter for isolated RT03 agent-runtime E2E qualification.

Executes observer staging (within the admitted ``runtime_owner`` campaign
lifetime with exact attributed helper identities and bounded cleanup) and
``tests/agent-runtime-e2e/run-isolated.sh`` via ``scripts/platform.sh runtime
--disposable-fixture``, enforces job-relative work/teardown budgets, exports a
bounded allowlisted non-secret operational evidence bundle, and verifies
fail-closed project & helper cleanup.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import time
import uuid

KAFKA_IMAGE = "apache/kafka:3.8.0"
KAFKA_CLIENT_NAME = "kafka-clients-3.8.0.jar"
KAFKA_CLIENT_CONTAINER_PATH = f"/opt/kafka/libs/{KAFKA_CLIENT_NAME}"
JDK_IMAGE = "maven:3.9.9-eclipse-temurin-21-alpine"
PROJECT_RE = re.compile(r"^agent-e2e-[a-z0-9-]{8,80}$")

REPO_ROOT_DEFAULT = Path(__file__).resolve().parents[2]

MIN_WORK_BUDGET_SECONDS = 120
MIN_CLEANUP_BUDGET_SECONDS = 60
TEARDOWN_RESERVE_SECONDS = 360
MAX_EVIDENCE_FILE_BYTES = 512 * 1024
MAX_EVIDENCE_BUNDLE_BYTES = 10 * 1024 * 1024
RECEIPT_RESERVE_BYTES = 64 * 1024

SECRET_DIR_PARTS = {"pki", "agent-certs", "certs", "secrets", "keys", "private", "credentials"}
SECRET_FILE_SUFFIXES = (".key", ".pem", ".p12", ".pfx", ".jks", ".keystore", ".truststore", ".crt", ".csr", ".env")
_SENSITIVE_KEY_TOKENS = frozenset({
    "SECRET",
    "PASSWORD",
    "PASSWD",
    "PASSPHRASE",
    "TOKEN",
    "CREDENTIAL",
    "CREDENTIALS",
    "AUTHORIZATION",
    "BEARER",
    "DSN",
    "CONNECTION_STRING",
})
_SENSITIVE_KEY_BIGRAMS = frozenset({
    ("PRIVATE", "KEY"),
    ("API", "KEY"),
    ("ACCESS", "KEY"),
    ("SECRET", "KEY"),
    ("SIGNING", "KEY"),
    ("ENCRYPTION", "KEY"),
    ("MASTER", "KEY"),
    ("SSH", "KEY"),
    ("TLS", "KEY"),
    ("CLIENT", "SECRET"),
    ("AUTH", "HEADER"),
    ("CONNECTION", "STRING"),
})
_HARMLESS_METADATA_SUFFIXES = frozenset({
    "COUNT",
    "COUNTS",
    "POLICY",
    "POLICIES",
    "LENGTH",
    "MIN_LENGTH",
    "MAX_LENGTH",
    "TTL",
    "EXPIRY",
    "EXPIRES",
    "VERSION",
    "ALGORITHM",
    "MODE",
    "FORMAT",
    "SCHEMA",
    "ENABLED",
    "REQUIRED",
    "STATUS",
    "STATE",
    "ID",
    "IDS",
    "REF",
    "REFS",
    "NAME",
    "NAMES",
    "TYPE",
    "KIND",
})
KV_CANDIDATE_RE = re.compile(
    r'(?im)(?P<prefix>(?P<q>["\']?)\b(?P<key>[A-Za-z0-9_.-]+)\b(?P=q)\s*[=:]\s*)'
    r'(?P<val>"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|[^\s,;}\]"\'&]+)'
)
SECRET_BEARER_RE = re.compile(r"(?im)Authorization\s*:\s*Bearer\s+\S+")
SECRET_PEM_RE = re.compile(r"(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----(?:.*?-----END [A-Z0-9 ]*PRIVATE KEY-----)?")
SECRET_URL_CRED_RE = re.compile(r"([A-Za-z0-9+._-]+://[^:\s/@]+:)([^@\s/]+)(@)")

ALLOWED_OWNER_FILES = {
    "lease-acquired.json",
    "cleanup-result.json",
    "lease-released.json",
    "command-ledger.json",
    "runtime-journal.jsonl",
    "prior-custody-metadata.txt",
    "custody-hold.json",
    "preflight-refused.json",
    "session-timeout.json",
    "runtime-wait-blocker.json",
    "stage-kafka-observer.json",
    "stage-kafka-observer.stdout",
    "stage-kafka-observer.stderr",
    "workload.json",
    "workload.stdout",
    "workload.stderr",
}
ALLOWED_OWNER_PREFIXES = ("initial-", "cleanup-")
EXCLUDED_OWNER_FILES = {"cleanup-mount-inventory.stdout"}
EXCLUDED_RUN_FILES = {"rendered-original.json", "source.diff"}
MANDATORY_OWNER_RECEIPTS = (
    "cleanup-result.json",
    "lease-released.json",
    "command-ledger.json",
    "runtime-journal.jsonl",
    "lease-acquired.json",
    "preflight-refused.json",
    "session-timeout.json",
    "custody-hold.json",
    "runtime-wait-blocker.json",
)
MANDATORY_OBSERVER_RECEIPTS = (
    ("observer-lifecycle.json", Path("observer/observer-lifecycle.json")),
    ("classes/build.json", Path("observer/build.json")),
)
MANDATORY_RUN_RECEIPTS = (
    "source-head.txt",
    "source-status.txt",
    "exits.txt",
    "identity-profile.txt",
    "remaining-containers.txt",
    "remaining-volumes.txt",
    "remaining-networks.txt",
)
ALLOWED_RUN_DIR_FILES = {
    "source-head.txt",
    "source-status.txt",
    "source-files.sha256",
    "start.utc",
    "end.utc",
    "exits.txt",
    "identity-profile.txt",
    "workload-processes.log",
    "cleanup.log",
    "stack.log",
    "remaining-containers.txt",
    "remaining-volumes.txt",
    "remaining-networks.txt",
    "kafka-provision.log",
    "pki.log",
}
ALLOWED_EVIDENCE_SUFFIXES = {".txt", ".log", ".json", ".md", ".csv"}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def make_project_name(run_id: str, run_attempt: str = "1") -> str:
    raw = re.sub(r"[^a-z0-9-]+", "-", f"gh-{run_id}-{run_attempt}".lower()).strip("-")
    if len(raw) < 8:
        raw = f"{raw}-{uuid.uuid4().hex[:8]}"
    suffix = raw[:80].strip("-")
    if len(suffix) < 8:
        suffix = (suffix + "-00000000")[:8]
    project = f"agent-e2e-{suffix}"
    if not PROJECT_RE.fullmatch(project):
        raise ValueError(f"Invalid RT03 Compose project name: {project!r}")
    return project


def compute_remaining_budgets(
    work_cutoff_epoch: int | None,
    job_deadline_epoch: int | None,
    *,
    now_epoch: float | None = None,
    default_command_timeout: int = 2700,
    default_session_timeout: int = 3300,
    default_cleanup_timeout: int = 300,
) -> dict[str, int | bool | str]:
    """Compute remaining job-relative work & teardown budgets without exceeding runtime_owner bounds."""
    now = time.time() if now_epoch is None else float(now_epoch)
    if work_cutoff_epoch is None and job_deadline_epoch is None:
        stage_timeout = min(600, default_command_timeout)
        workload_timeout = default_command_timeout
        return {
            "admitted": True,
            "reason": "DEFAULT_BUDGET",
            "remaining_work": default_session_timeout,
            "remaining_job": default_session_timeout + default_cleanup_timeout,
            "stage_timeout": stage_timeout,
            "workload_timeout": workload_timeout,
            "command_timeout": default_command_timeout,
            "session_timeout": default_session_timeout,
            "cleanup_timeout": default_cleanup_timeout,
        }

    if job_deadline_epoch is None:
        assert work_cutoff_epoch is not None
        job_deadline_epoch = int(work_cutoff_epoch) + TEARDOWN_RESERVE_SECONDS
    if work_cutoff_epoch is None:
        work_cutoff_epoch = int(job_deadline_epoch) - TEARDOWN_RESERVE_SECONDS

    remaining_work = int(work_cutoff_epoch - now)
    remaining_job = int(job_deadline_epoch - now)
    if remaining_work < MIN_WORK_BUDGET_SECONDS or remaining_job < (MIN_WORK_BUDGET_SECONDS + MIN_CLEANUP_BUDGET_SECONDS):
        return {
            "admitted": False,
            "reason": f"INSUFFICIENT_JOB_BUDGET remaining_work={remaining_work}s remaining_job={remaining_job}s",
            "remaining_work": remaining_work,
            "remaining_job": remaining_job,
            "stage_timeout": 0,
            "workload_timeout": 0,
            "command_timeout": 0,
            "session_timeout": 0,
            "cleanup_timeout": max(0, min(default_cleanup_timeout, remaining_job)),
        }

    session_timeout = max(MIN_WORK_BUDGET_SECONDS, min(default_session_timeout, remaining_work))
    stage_timeout = max(60, min(600, remaining_work // 3))
    workload_timeout = max(60, min(default_command_timeout, remaining_work - 30))
    command_timeout = max(stage_timeout, min(default_command_timeout, workload_timeout))
    reserve = max(MIN_CLEANUP_BUDGET_SECONDS, remaining_job - session_timeout)
    cleanup_timeout = max(MIN_CLEANUP_BUDGET_SECONDS, min(default_cleanup_timeout, reserve))
    return {
        "admitted": True,
        "reason": "JOB_DEADLINE_ENFORCED",
        "remaining_work": remaining_work,
        "remaining_job": remaining_job,
        "stage_timeout": stage_timeout,
        "workload_timeout": workload_timeout,
        "command_timeout": command_timeout,
        "session_timeout": session_timeout,
        "cleanup_timeout": cleanup_timeout,
    }


def _env_int(name: str) -> int | None:
    raw = os.environ.get(name, "").strip()
    if not raw:
        return None
    return int(raw)


def build_observer_manifest(java_source: Path, kafka_jar: Path, class_dir: Path) -> dict:
    """Build and verify build.json metadata matching committed_range_observer.py."""
    if not java_source.is_file():
        raise FileNotFoundError(f"Missing observer Java source: {java_source}")
    if not kafka_jar.is_file():
        raise FileNotFoundError(f"Missing Kafka client jar: {kafka_jar}")
    class_files = sorted(
        p for p in class_dir.iterdir()
        if p.is_file() and p.name.startswith("KafkaCommittedRange") and p.name.endswith(".class")
    )
    if not any(p.name == "KafkaCommittedRange.class" for p in class_files):
        raise RuntimeError(f"Compiled KafkaCommittedRange.class missing in {class_dir}")
    manifest = {
        "source_sha256": sha256_file(java_source),
        "kafka_client": KAFKA_CLIENT_NAME,
        "kafka_client_sha256": sha256_file(kafka_jar),
        "classes": {p.name: sha256_file(p) for p in class_files},
    }
    (class_dir / "build.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest


def _remaining_step_timeout(deadline_monotonic: float | None, work_cutoff_epoch: int | None, cap: int) -> int:
    candidates = [float(cap)]
    if deadline_monotonic is not None:
        candidates.append(deadline_monotonic - time.monotonic())
    if work_cutoff_epoch is not None:
        candidates.append(float(work_cutoff_epoch) - time.time())
    rem = int(min(candidates))
    if rem <= 5:
        raise TimeoutError(f"Observer staging work budget exhausted (remaining={rem}s)")
    return rem


def _container_absence_verified(cid: str, runner=subprocess.run) -> tuple[bool, str]:
    """Positively prove a helper container does not exist using non-regex Docker checks."""
    ps_proc = runner(
        ["docker", "ps", "-a", "--filter", f"name={cid}", "--format", "{{.ID}} {{.Names}}"],
        capture_output=True,
        text=True,
        check=False,
        timeout=15,
    )
    if ps_proc.returncode != 0:
        return False, f"ps_rc={ps_proc.returncode}"
    for raw_line in (ps_proc.stdout or "").splitlines():
        parts = raw_line.strip().split()
        if len(parts) >= 2 and parts[1].lstrip("/") == cid:
            return False, f"present_in_ps:{raw_line.strip()}"

    inspect_proc = runner(
        ["docker", "container", "inspect", "--format", "{{.Id}} {{.Name}}", cid],
        capture_output=True,
        text=True,
        check=False,
        timeout=15,
    )
    if inspect_proc.returncode == 0:
        return False, f"present_in_inspect:{(inspect_proc.stdout or '').strip()}"
    err_text = ((inspect_proc.stderr or "") + " " + (inspect_proc.stdout or "")).lower()
    if "no such container" in err_text or "no such object" in err_text:
        return True, "confirmed_absent"
    return False, f"unverified_inspect_rc={inspect_proc.returncode}"


def stage_kafka_observer(
    repo_root: Path,
    observer_dir: Path,
    *,
    project: str,
    timeout_seconds: int = 600,
    work_cutoff_epoch: int | None = None,
    lifecycle_out: Path | None = None,
    runner=subprocess.run,
) -> dict:
    """Extract kafka-clients-3.8.0.jar and compile observer classes with exact project-bound helper cleanup."""
    if not PROJECT_RE.fullmatch(project):
        raise ValueError(f"Invalid RT03 project identity for helper lifecycle: {project!r}")
    java_source = repo_root / "tests/agent-runtime-e2e/KafkaCommittedRange.java"
    if not java_source.is_file():
        raise FileNotFoundError(f"Missing observer source: {java_source}")

    observer_dir.mkdir(parents=True, exist_ok=True)
    jar_staging = observer_dir / "lib"
    jar_staging.mkdir(parents=True, exist_ok=True)
    jar_path = jar_staging / KAFKA_CLIENT_NAME
    class_dir = observer_dir / "classes"
    if class_dir.exists():
        shutil.rmtree(class_dir)
    class_dir.mkdir(parents=True, exist_ok=True)

    extract_cid = f"{project}-helper-kafka-jar"
    compile_cid = f"{project}-helper-observer-javac"
    deadline_monotonic = time.monotonic() + max(10, timeout_seconds)

    lifecycle: dict[str, object] = {
        "project": project,
        "helpers": [
            {"name": extract_cid, "role": "observer-extract", "created": False, "create_rc": None, "cp_rc": None, "rm_rc": None},
            {"name": compile_cid, "role": "observer-compile", "created": False, "run_rc": None, "rm_rc": None},
        ],
        "cleanup_verified": False,
        "error": None,
    }
    extract_info = lifecycle["helpers"][0]
    compile_info = lifecycle["helpers"][1]
    assert isinstance(extract_info, dict) and isinstance(compile_info, dict)

    old_handlers = {}
    try:
        def _handle_signal(signum, _frame):
            raise RuntimeError(f"Observer staging interrupted by signal {signum}")
        for sig in (signal.SIGTERM, signal.SIGINT):
            old_handlers[sig] = signal.getsignal(sig)
            signal.signal(sig, _handle_signal)
    except ValueError:
        old_handlers = {}

    manifest: dict | None = None
    try:
        t1 = _remaining_step_timeout(deadline_monotonic, work_cutoff_epoch, 300)
        extract_info["created"] = True
        proc = runner(
            [
                "docker", "create",
                "--name", extract_cid,
                "--label", f"com.docker.compose.project={project}",
                "--label", f"amrudai.rt03.project={project}",
                "--label", "amrudai.rt03.role=observer-extract",
                KAFKA_IMAGE,
            ],
            check=False,
            timeout=t1,
        )
        extract_info["create_rc"] = int(proc.returncode)
        if proc.returncode != 0:
            extract_info["created"] = False
            raise RuntimeError(f"Helper container create failed ({extract_cid}) rc={proc.returncode}")

        t2 = _remaining_step_timeout(deadline_monotonic, work_cutoff_epoch, 120)
        cp_proc = runner(
            ["docker", "cp", f"{extract_cid}:{KAFKA_CLIENT_CONTAINER_PATH}", str(jar_path)],
            check=False,
            timeout=t2,
        )
        extract_info["cp_rc"] = int(cp_proc.returncode)
        if cp_proc.returncode != 0:
            raise RuntimeError(f"Helper docker cp failed ({extract_cid}) rc={cp_proc.returncode}")

        t3 = _remaining_step_timeout(deadline_monotonic, work_cutoff_epoch, 300)
        compile_info["created"] = True
        run_proc = runner(
            [
                "docker",
                "run",
                "--name", compile_cid,
                "--label", f"com.docker.compose.project={project}",
                "--label", f"amrudai.rt03.project={project}",
                "--label", "amrudai.rt03.role=observer-compile",
                "--network", "none",
                "-v", f"{java_source.parent}:/src:ro",
                "-v", f"{jar_path}:/opt/{KAFKA_CLIENT_NAME}:ro",
                "-v", f"{class_dir}:/out",
                JDK_IMAGE,
                "javac",
                "-d", "/out",
                "-cp", f"/opt/{KAFKA_CLIENT_NAME}",
                f"/src/{java_source.name}",
            ],
            check=False,
            timeout=t3,
        )
        compile_info["run_rc"] = int(run_proc.returncode)
        if run_proc.returncode != 0:
            raise RuntimeError(f"Helper observer javac failed ({compile_cid}) rc={run_proc.returncode}")

        manifest = build_observer_manifest(java_source, jar_path, class_dir)
    except BaseException as exc:
        lifecycle["error"] = f"{type(exc).__name__}: {exc}"
        raise
    finally:
        cleanup_ok = True
        for info, cid in ((compile_info, compile_cid), (extract_info, extract_cid)):
            if info["created"]:
                try:
                    rm_proc = runner(["docker", "rm", "-f", cid], capture_output=True, text=True, check=False, timeout=30)
                    info["rm_rc"] = int(rm_proc.returncode)
                    absent, absence_detail = _container_absence_verified(cid, runner=runner)
                    info["absence_check"] = absence_detail
                    if rm_proc.returncode != 0:
                        # Any failed docker rm fails closed unless creation never completed AND absence is positively proven.
                        if info.get("create_rc") == 0 or info.get("run_rc") == 0 or not absent:
                            cleanup_ok = False
                    elif not absent:
                        cleanup_ok = False
                except BaseException as rm_exc:
                    info["rm_rc"] = -1
                    info["rm_error"] = f"{type(rm_exc).__name__}: {rm_exc}"
                    cleanup_ok = False
        lifecycle["cleanup_verified"] = cleanup_ok
        target_lifecycle = lifecycle_out or (observer_dir / "observer-lifecycle.json")
        target_lifecycle.parent.mkdir(parents=True, exist_ok=True)
        target_lifecycle.write_text(json.dumps(lifecycle, indent=2) + "\n", encoding="utf-8")
        for sig, handler in old_handlers.items():
            signal.signal(sig, handler)
        if not cleanup_ok and lifecycle["error"] is None:
            raise RuntimeError("Helper container cleanup failed; failing closed")

    if not lifecycle["cleanup_verified"]:
        raise RuntimeError("Helper container cleanup failed; failing closed")
    assert manifest is not None
    return manifest


def create_disposable_lock(temp_root: Path | None = None) -> tuple[Path, int, int]:
    """Create a fresh non-symlink lockfile under system tempdir with st_nlink == 1."""
    base = Path(temp_root) if temp_root is not None else Path(tempfile.gettempdir())
    base_resolved = base.resolve()
    base_resolved.mkdir(parents=True, exist_ok=True)
    fd, raw_path = tempfile.mkstemp(prefix="rt03-hosted-lock-", suffix=".json", dir=str(base_resolved))
    lock_path = Path(raw_path).resolve(strict=True)
    try:
        payload = json.dumps(
            {
                "event": "RUNTIME_RELEASE_READY",
                "status": "RELEASE_READY",
                "cleanup_verified": True,
            },
            indent=2,
        ) + "\n"
        os.write(fd, payload.encode("utf-8"))
    finally:
        os.close(fd)
    os.chmod(lock_path, 0o600)
    st = lock_path.stat(follow_symlinks=False)
    if st.st_nlink != 1:
        raise RuntimeError(f"Expected st_nlink == 1 for {lock_path}, got {st.st_nlink}")
    return lock_path, int(st.st_ino), int(st.st_dev)


def prepare_campaign(
    repo_root: Path,
    work_dir: Path,
    *,
    run_id: str,
    run_attempt: str = "1",
    owner: str = "github-hosted-rt03",
    lock_temp_root: Path | None = None,
    command_timeout: int = 2700,
    session_timeout: int = 3300,
    cleanup_timeout: int = 300,
    term_grace: int = 10,
) -> dict[str, Path | dict]:
    """Create disposable campaign config, lockfile, and empty owner evidence dir outside workspace."""
    repo_resolved = repo_root.resolve(strict=True)
    work_resolved = work_dir.resolve()
    if work_resolved.is_relative_to(repo_resolved):
        raise ValueError("work_dir must live outside repository checkout so workspace remains clean")

    work_resolved.mkdir(parents=True, exist_ok=True)
    project = make_project_name(run_id, run_attempt)
    lock_path, inode, device = create_disposable_lock(lock_temp_root)

    owner_evidence = work_resolved / "runtime-owner-evidence"
    if owner_evidence.exists():
        shutil.rmtree(owner_evidence)
    owner_evidence.mkdir(parents=True, exist_ok=True)

    run_dir = work_resolved / "e2e-run"
    if run_dir.exists():
        shutil.rmtree(run_dir)

    campaign = {
        "root": str(repo_resolved),
        "evidence_dir": str(owner_evidence),
        "owner": owner,
        "session": f"gh-actions-{run_id}-{run_attempt}",
        "project": project,
        "compose": str(run_dir / "compose.json"),
        "lock": str(lock_path),
        "expected_inode": inode,
        "expected_device": device,
        "command_timeout": command_timeout,
        "session_timeout": session_timeout,
        "cleanup_timeout": cleanup_timeout,
        "term_grace": term_grace,
        "owned_volumes": [f"{project}-platform_kafka_data"],
    }
    campaign_path = work_resolved / "campaign.json"
    campaign_path.write_text(json.dumps(campaign, indent=2) + "\n", encoding="utf-8")

    return {
        "campaign_path": campaign_path,
        "campaign": campaign,
        "lock_path": lock_path,
        "owner_evidence": owner_evidence,
        "run_dir": run_dir,
        "observer_dir": work_resolved / "kafka-observer",
    }


def check_project_residuals(project: str, runner=subprocess.run) -> list[str]:
    """Return any residual Compose or helper containers, networks, or volumes for project."""
    if not PROJECT_RE.fullmatch(project):
        raise ValueError(f"Refusing ambiguous project residual check for {project!r}")
    residuals: list[str] = []
    # Docker Engine --filter name= is a substring match, not regex; match exact prefixes in Python.
    checks = [
        ("containers-compose", ["docker", "ps", "-a", "--filter", f"label=com.docker.compose.project={project}", "--format", "{{.ID}} {{.Names}} {{.Status}}"], None),
        ("containers-helper-label", ["docker", "ps", "-a", "--filter", f"label=amrudai.rt03.project={project}", "--format", "{{.ID}} {{.Names}} {{.Status}}"], None),
        (
            "containers-name",
            ["docker", "ps", "-a", "--filter", f"name={project}-", "--format", "{{.ID}} {{.Names}} {{.Status}}"],
            lambda line: len(line.split()) >= 2 and line.split()[1].lstrip("/").startswith(f"{project}-"),
        ),
        ("networks-compose", ["docker", "network", "ls", "--filter", f"label=com.docker.compose.project={project}", "--format", "{{.Name}}"], None),
        (
            "networks-name",
            ["docker", "network", "ls", "--filter", f"name={project}-", "--format", "{{.Name}}"],
            lambda line: line.startswith((f"{project}-", f"{project}_")),
        ),
        ("volumes-compose", ["docker", "volume", "ls", "--filter", f"label=com.docker.compose.project={project}", "--format", "{{.Name}}"], None),
        (
            "volumes-name",
            ["docker", "volume", "ls", "--filter", f"name={project}-", "--format", "{{.Name}}"],
            lambda line: line.startswith((f"{project}-", f"{project}_")),
        ),
    ]
    seen: set[str] = set()
    for kind, cmd, matcher in checks:
        proc = runner(cmd, capture_output=True, text=True, check=False, timeout=30)
        if proc.returncode != 0:
            item = f"{kind}: docker query failed rc={proc.returncode}"
            if item not in seen:
                seen.add(item)
                residuals.append(item)
            continue
        for line in proc.stdout.splitlines():
            stripped = line.strip()
            if stripped and (matcher is None or matcher(stripped)):
                item = f"{kind}: {stripped}"
                if item not in seen:
                    seen.add(item)
                    residuals.append(item)
    return residuals


def _is_sensitive_key(key: str) -> bool:
    camel_split = re.sub(r"([a-z0-9])([A-Z])", r"\1_\2", str(key))
    tokens = [t for t in re.split(r"[^A-Za-z0-9]+", camel_split.upper()) if t]
    if not tokens:
        return False
    core = list(tokens)
    while len(core) > 1 and core[-1].isdigit():
        core.pop()
    if core[-1] == "TOKENS" and len(core) > 1 and core[-2] in {"MAX", "MIN", "TOTAL", "USED", "REMAINING", "PROMPT", "COMPLETION"}:
        return False
    if core[-1] == "SECONDS" and len(core) >= 2 and core[-2] in {"TTL", "EXPIRY", "AGE", "LIFETIME", "TIMEOUT"}:
        return False
    token_set = set(core)
    has_secret_token = bool(token_set & _SENSITIVE_KEY_TOKENS) or ("_".join(core) in _SENSITIVE_KEY_TOKENS)
    if not has_secret_token and len(core) >= 2:
        has_secret_token = any((core[i], core[i + 1]) in _SENSITIVE_KEY_BIGRAMS for i in range(len(core) - 1))
    if not has_secret_token:
        return False
    if len(core) >= 2 and (core[-1] in _HARMLESS_METADATA_SUFFIXES or f"{core[-2]}_{core[-1]}" in _HARMLESS_METADATA_SUFFIXES):
        return False
    return True


def _replace_kv_secret(match: re.Match[str]) -> str:
    if not _is_sensitive_key(match.group("key")):
        return match.group(0)
    prefix = match.group("prefix")
    raw_val = match.group("val")
    if len(raw_val) >= 2 and raw_val[0] in ('"', "'") and raw_val[-1] == raw_val[0]:
        quote = raw_val[0]
        return f"{prefix}{quote}[REDACTED]{quote}"
    return f"{prefix}[REDACTED]"


def _redact_json_structure(obj: object) -> object:
    if isinstance(obj, dict):
        out: dict[object, object] = {}
        for k, v in obj.items():
            key_str = str(k)
            if _is_sensitive_key(key_str):
                out[k] = "[REDACTED]"
            elif isinstance(v, (dict, list)):
                out[k] = _redact_json_structure(v)
            elif isinstance(v, str):
                out[k] = _redact_text_inline(v)
            else:
                out[k] = v
        return out
    if isinstance(obj, list):
        return [_redact_json_structure(item) for item in obj]
    if isinstance(obj, str):
        return _redact_text_inline(obj)
    return obj


def _redact_text_inline(text: str) -> str:
    redacted = SECRET_PEM_RE.sub("[REDACTED_PRIVATE_KEY]", text)
    redacted = SECRET_BEARER_RE.sub("Authorization: Bearer [REDACTED]", redacted)
    redacted = SECRET_URL_CRED_RE.sub(r"\1[REDACTED]\3", redacted)
    redacted = KV_CANDIDATE_RE.sub(_replace_kv_secret, redacted)
    return redacted


def _truncate_text_bounded(text: str, *, max_file_bytes: int) -> str:
    encoded = text.encode("utf-8")
    if len(encoded) <= max_file_bytes:
        return text
    marker = "\n...[TRUNCATED_BOUNDED_RETENTION]...\n"
    marker_len = len(marker.encode("utf-8"))
    if max_file_bytes <= marker_len + 16:
        return encoded[:max_file_bytes].decode("utf-8", errors="ignore")
    avail = max_file_bytes - marker_len
    head_budget = min(64 * 1024, avail // 2)
    tail_budget = avail - head_budget
    head = encoded[:head_budget].decode("utf-8", errors="ignore")
    tail = encoded[-tail_budget:].decode("utf-8", errors="ignore") if tail_budget > 0 else ""
    return f"{head}{marker}{tail}"


def _redact_text(text: str, *, max_file_bytes: int = MAX_EVIDENCE_FILE_BYTES) -> str:
    return _truncate_text_bounded(_redact_text_inline(text), max_file_bytes=max_file_bytes)


def _is_secret_or_restricted(rel: Path) -> bool:
    parts_lower = {part.lower() for part in rel.parts}
    if parts_lower & SECRET_DIR_PARTS:
        return True
    name_lower = rel.name.lower()
    if name_lower.startswith(".env") or name_lower.endswith(SECRET_FILE_SUFFIXES):
        return True
    if ".." in rel.parts or rel.is_absolute():
        return True
    return False


def _inspect_safe_file(path: Path, root: Path) -> tuple[bool, str]:
    """Ensure path is a non-symlink regular file strictly confined inside non-symlink root."""
    try:
        if root.is_symlink():
            return False, "unsafe_root_symlink"
        root_resolved = root.resolve(strict=True)
    except OSError:
        return False, "unsafe_root_missing"

    try:
        rel = path.relative_to(root)
    except ValueError:
        return False, "unsafe_outside_root"
    if ".." in rel.parts:
        return False, "unsafe_parent_traversal"

    cur = root
    for part in rel.parts:
        cur = cur / part
        if cur.is_symlink():
            return False, "unsafe_symlink_rejected"

    try:
        st = path.lstat()
    except OSError:
        return False, "unsafe_unstatable"
    if not stat.S_ISREG(st.st_mode):
        return False, "unsafe_non_regular_file"

    try:
        resolved = path.resolve(strict=True)
    except OSError:
        return False, "unsafe_unresolvable"
    if not resolved.is_relative_to(root_resolved):
        return False, "unsafe_path_escape"
    return True, "ok"


def _sanitize_compose_graph(
    compose_path: Path,
    run_dir: Path,
    *,
    rejected_unsafe: list[dict[str, str]] | None = None,
) -> dict | None:
    if not compose_path.exists() and not compose_path.is_symlink():
        return None
    safe, reason = _inspect_safe_file(compose_path, run_dir)
    if not safe:
        if rejected_unsafe is not None:
            rejected_unsafe.append({"path": "e2e-run/compose.json", "reason": reason})
        return None
    raw = json.loads(compose_path.read_text(encoding="utf-8", errors="replace"))
    services_out = {}
    for name, svc in (raw.get("services") or {}).items():
        if not isinstance(svc, dict):
            continue
        env_raw = svc.get("environment") or {}
        if isinstance(env_raw, dict):
            env_safe: dict[str, object] | list[str] = {
                k: ("[REDACTED]" if _is_sensitive_key(str(k)) else _redact_json_structure(v))
                for k, v in env_raw.items()
            }
        elif isinstance(env_raw, list):
            env_list: list[str] = []
            for item in env_raw:
                s = str(item)
                key = s.split("=", 1)[0]
                if _is_sensitive_key(key):
                    env_list.append(f"{key}=[REDACTED]" if "=" in s else "[REDACTED]")
                else:
                    env_list.append(_redact_text(s))
            env_safe = env_list
        else:
            env_safe = []
        services_out[name] = {
            "image": svc.get("image"),
            "container_name": svc.get("container_name"),
            "profiles": svc.get("profiles"),
            "depends_on": svc.get("depends_on"),
            "networks": svc.get("networks"),
            "volumes": svc.get("volumes"),
            "ports": svc.get("ports"),
            "environment": env_safe,
        }
    return {
        "name": raw.get("name"),
        "services": services_out,
        "networks": list((raw.get("networks") or {}).keys()),
        "volumes": list((raw.get("volumes") or {}).keys()),
    }


def _sanitize_allowlisted_payload(raw: str, suffix: str) -> str:
    text, _ = _sanitize_allowlisted_payload_with_kind(raw, suffix)
    return text


def _sanitize_allowlisted_payload_with_kind(raw: str, suffix: str) -> tuple[str, bool]:
    lower_suffix = suffix.lower()
    if lower_suffix == ".json":
        try:
            parsed = json.loads(raw)
            return json.dumps(_redact_json_structure(parsed), indent=2) + "\n", True
        except Exception:
            pass
    elif lower_suffix == ".jsonl":
        lines_out: list[str] = []
        for line in raw.splitlines():
            stripped = line.strip()
            if stripped.startswith("{") or stripped.startswith("["):
                try:
                    parsed = json.loads(stripped)
                    lines_out.append(json.dumps(_redact_json_structure(parsed), separators=(",", ":")))
                    continue
                except Exception:
                    pass
            lines_out.append(_redact_text_inline(line))
        return "\n".join(lines_out) + ("\n" if raw.endswith("\n") else ""), True
    return raw, False


def _sanitize_payload_bounded(raw: str, suffix: str, *, max_file_bytes: int = MAX_EVIDENCE_FILE_BYTES) -> str:
    structured_sanitized, already_structured = _sanitize_allowlisted_payload_with_kind(raw, suffix)
    if already_structured:
        encoded = structured_sanitized.encode("utf-8")
        if len(encoded) <= max_file_bytes:
            return structured_sanitized
        if suffix.lower() == ".json":
            marker_json = json.dumps(
                {
                    "truncated": True,
                    "reason": "MAX_FILE_BYTES_EXCEEDED",
                    "max_file_bytes": max_file_bytes,
                    "original_redacted_bytes": len(encoded),
                },
                indent=2,
            ) + "\n"
            if len(marker_json.encode("utf-8")) <= max_file_bytes:
                return marker_json
        return _truncate_text_bounded(structured_sanitized, max_file_bytes=max_file_bytes)
    return _redact_text(structured_sanitized, max_file_bytes=max_file_bytes)


def _copy_allowlisted_text(
    src: Path,
    dst: Path,
    remaining_budget: list[int],
    *,
    max_file_bytes: int = MAX_EVIDENCE_FILE_BYTES,
) -> tuple[bool, str]:
    if remaining_budget[0] <= 0:
        return False, "budget_exhausted"
    raw = src.read_text(encoding="utf-8", errors="replace")
    sanitized = _sanitize_payload_bounded(raw, src.suffix, max_file_bytes=max_file_bytes)
    data = sanitized.encode("utf-8")
    if len(data) > remaining_budget[0]:
        return False, "budget_exceeded"
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_bytes(data)
    remaining_budget[0] -= len(data)
    return True, "exported"


def _read_safe_json_dict(path: Path, root: Path) -> tuple[dict | None, str]:
    safe, reason = _inspect_safe_file(path, root)
    if not safe:
        return None, reason
    try:
        parsed = json.loads(path.read_text(encoding="utf-8"))
    except Exception:
        return None, "malformed_json"
    if not isinstance(parsed, dict):
        return None, "invalid_json_type"
    return parsed, "ok"


def export_non_secret_evidence(
    export_dir: Path,
    *,
    source_sha: str,
    run_id: str,
    run_attempt: str,
    project: str,
    rc: int,
    residuals: list[str],
    budget: dict[str, int | bool | str],
    owner_evidence: Path | None = None,
    run_dir: Path | None = None,
    observer_dir: Path | None = None,
    preflight_log: Path | None = None,
    preflight_failure: bool = False,
    preflight_failure_stage: str | None = None,
    preflight_failure_reason: str | None = None,
    residuals_checked: bool = True,
    max_file_bytes: int = MAX_EVIDENCE_FILE_BYTES,
    max_bundle_bytes: int = MAX_EVIDENCE_BUNDLE_BYTES,
    receipt_reserve_bytes: int = RECEIPT_RESERVE_BYTES,
) -> Path:
    """Export bounded allowlisted non-secret operational receipts, logs, sanitized graph, and cleanup proof."""
    if max_bundle_bytes < 4096:
        raise ValueError(f"max_bundle_bytes too small to hold receipt: {max_bundle_bytes}")
    effective_reserve = min(receipt_reserve_bytes, max_bundle_bytes // 2)
    if export_dir.exists():
        shutil.rmtree(export_dir)
    export_dir.mkdir(parents=True, exist_ok=True)
    export_root_resolved = export_dir.resolve(strict=True)

    content_cap = max_bundle_bytes - effective_reserve
    remaining_budget = [content_cap]
    exported: list[str] = []
    exported_set: set[str] = set()
    excluded_mandatory_due_to_budget: list[str] = []
    missing_mandatory: list[str] = []
    rejected_unsafe_references: list[dict[str, str]] = []
    skipped_optional_budget: list[str] = []
    excluded_secret_count = 0

    def try_export(src: Path, src_root: Path, rel: Path, *, mandatory: bool) -> None:
        nonlocal excluded_secret_count
        if _is_secret_or_restricted(rel) or _is_secret_or_restricted(Path(src.name)):
            excluded_secret_count += 1
            return
        safe, reason = _inspect_safe_file(src, src_root)
        if not safe:
            rejected_unsafe_references.append({"path": str(rel), "reason": reason})
            return
        dst = export_dir / rel
        if not dst.resolve(strict=False).is_relative_to(export_root_resolved):
            rejected_unsafe_references.append({"path": str(rel), "reason": "unsafe_dest_escape"})
            return
        if str(rel) in exported_set:
            return
        ok, copy_reason = _copy_allowlisted_text(
            src, dst, remaining_budget, max_file_bytes=max_file_bytes
        )
        if ok:
            exported.append(str(rel))
            exported_set.add(str(rel))
        elif mandatory:
            excluded_mandatory_due_to_budget.append(f"{rel}:{copy_reason}")
        else:
            skipped_optional_budget.append(str(rel))

    # Pass 1: Mandatory operational receipts FIRST inside reserved priority before optional logs/artifacts.
    if owner_evidence and owner_evidence.is_dir():
        for name in MANDATORY_OWNER_RECEIPTS:
            cand = owner_evidence / name
            if cand.exists() or cand.is_symlink():
                try_export(cand, owner_evidence, Path("runtime-owner") / name, mandatory=True)

    if observer_dir and observer_dir.is_dir():
        for rel_src, rel_dst in MANDATORY_OBSERVER_RECEIPTS:
            cand = observer_dir / rel_src
            if cand.exists() or cand.is_symlink():
                try_export(cand, observer_dir, rel_dst, mandatory=True)

    if run_dir and run_dir.is_dir():
        for name in MANDATORY_RUN_RECEIPTS:
            cand = run_dir / name
            if cand.exists() or cand.is_symlink():
                try_export(cand, run_dir, Path("e2e-run") / name, mandatory=True)

    # Pass 2: Optional non-secret logs, sanitized compose graph, and evidence directory using remaining budget.
    if owner_evidence and owner_evidence.is_dir():
        for p in sorted(owner_evidence.iterdir()):
            if p.name in EXCLUDED_OWNER_FILES:
                excluded_secret_count += 1
                continue
            if p.name in MANDATORY_OWNER_RECEIPTS:
                continue
            if not p.is_file() and not p.is_symlink():
                continue
            if p.name in ALLOWED_OWNER_FILES or p.name.startswith(ALLOWED_OWNER_PREFIXES):
                try_export(p, owner_evidence, Path("runtime-owner") / p.name, mandatory=False)

    if run_dir and run_dir.is_dir():
        for p in sorted(run_dir.iterdir()):
            if p.name in EXCLUDED_RUN_FILES or p.name.lower().endswith(SECRET_FILE_SUFFIXES):
                excluded_secret_count += 1
                continue
            if p.name in MANDATORY_RUN_RECEIPTS:
                continue
            if not p.is_file() and not p.is_symlink():
                continue
            if p.name in ALLOWED_RUN_DIR_FILES or (p.name.startswith("build-") and p.name.endswith(".log")):
                try_export(p, run_dir, Path("e2e-run") / p.name, mandatory=False)

        sanitized_graph = _sanitize_compose_graph(
            run_dir / "compose.json", run_dir, rejected_unsafe=rejected_unsafe_references
        )
        if sanitized_graph is not None:
            graph_bytes = (json.dumps(sanitized_graph, indent=2) + "\n").encode("utf-8")
            if len(graph_bytes) <= max_file_bytes and len(graph_bytes) <= remaining_budget[0]:
                out = export_dir / "e2e-run" / "compose-sanitized.json"
                out.parent.mkdir(parents=True, exist_ok=True)
                out.write_bytes(graph_bytes)
                remaining_budget[0] -= len(graph_bytes)
                exported.append("e2e-run/compose-sanitized.json")
                exported_set.add("e2e-run/compose-sanitized.json")
            else:
                skipped_optional_budget.append("e2e-run/compose-sanitized.json")

        ev_dir = run_dir / "evidence"
        if ev_dir.is_symlink():
            rejected_unsafe_references.append({"path": "e2e-run/evidence", "reason": "unsafe_symlink_rejected"})
        elif ev_dir.is_dir():
            for p in sorted(ev_dir.rglob("*")):
                rel_ev = p.relative_to(ev_dir)
                if _is_secret_or_restricted(rel_ev) or p.suffix.lower() not in ALLOWED_EVIDENCE_SUFFIXES:
                    if p.is_file() or p.is_symlink():
                        excluded_secret_count += 1
                    continue
                if p.is_dir() and not p.is_symlink():
                    continue
                try_export(p, run_dir, Path("e2e-run/evidence") / rel_ev, mandatory=False)

    if preflight_log is not None and (preflight_log.exists() or preflight_log.is_symlink()):
        try_export(preflight_log, preflight_log.parent, Path("preflight/preflight-failure.log"), mandatory=False)

    # RT03-MASTER-01: Explicit owner cleanup & lease-release verification; preflight refusal separated cleanly.
    admitted = bool(budget.get("admitted"))
    owner_cleanup_verified: bool | None
    owner_release_verified: bool | None
    observer_cleanup_verified: bool | None
    preflight_residuals_absent: bool | None

    if not admitted:
        owner_cleanup_verified = None
        owner_release_verified = None
        observer_cleanup_verified = None
        preflight_residuals_absent = (not residuals) if residuals_checked else None
        cleanup_verified = False
        mandatory_evidence_ok = (
            len(excluded_mandatory_due_to_budget) == 0 and len(rejected_unsafe_references) == 0
        )
        if preflight_failure:
            effective_rc = rc if rc != 0 else 1
            disposition = "FAIL"
        else:
            effective_rc = rc if (not residuals and mandatory_evidence_ok) else (rc or 1)
            disposition = "REFUSED_PREFLIGHT" if (not residuals and mandatory_evidence_ok) else "FAIL"
    else:
        preflight_residuals_absent = None
        owner_cleanup_verified = False
        owner_release_verified = False
        observer_cleanup_verified = None

        if owner_evidence is None or not owner_evidence.is_dir():
            missing_mandatory.extend(["runtime-owner/cleanup-result.json", "runtime-owner/lease-released.json"])
        else:
            cleanup_path = owner_evidence / "cleanup-result.json"
            if not cleanup_path.exists() and not cleanup_path.is_symlink():
                missing_mandatory.append("runtime-owner/cleanup-result.json")
            else:
                cleanup_obj, _ = _read_safe_json_dict(cleanup_path, owner_evidence)
                if cleanup_obj is not None:
                    status_val = cleanup_obj.get("status")
                    owner_cleanup_verified = (
                        cleanup_obj.get("cleanup_verified") is True
                        and status_val in (None, "RELEASE_READY")
                    )

            release_path = owner_evidence / "lease-released.json"
            if not release_path.exists() and not release_path.is_symlink():
                missing_mandatory.append("runtime-owner/lease-released.json")
            else:
                release_obj, _ = _read_safe_json_dict(release_path, owner_evidence)
                if release_obj is not None:
                    event_val = release_obj.get("event")
                    owner_release_verified = (
                        release_obj.get("cleanup_verified") is True
                        and release_obj.get("status") == "RELEASED"
                        and event_val in (None, "RUNTIME_RELEASED")
                    )

        if observer_dir is not None and (
            (observer_dir / "observer-lifecycle.json").exists()
            or (observer_dir / "observer-lifecycle.json").is_symlink()
        ):
            obs_obj, _ = _read_safe_json_dict(observer_dir / "observer-lifecycle.json", observer_dir)
            observer_cleanup_verified = (obs_obj is not None and obs_obj.get("cleanup_verified") is True)

        if "runtime-owner/cleanup-result.json" not in exported_set and "runtime-owner/cleanup-result.json" not in missing_mandatory:
            missing_mandatory.append("runtime-owner/cleanup-result.json")
        if "runtime-owner/lease-released.json" not in exported_set and "runtime-owner/lease-released.json" not in missing_mandatory:
            missing_mandatory.append("runtime-owner/lease-released.json")

        cleanup_verified = (
            not residuals
            and owner_cleanup_verified is True
            and owner_release_verified is True
            and (observer_cleanup_verified is not False)
        )
        mandatory_evidence_ok = (
            len(excluded_mandatory_due_to_budget) == 0
            and len(missing_mandatory) == 0
            and len(rejected_unsafe_references) == 0
        )
        effective_rc = 1 if (rc == 0 and (not cleanup_verified or not mandatory_evidence_ok)) else rc
        disposition = "PASS" if (effective_rc == 0 and cleanup_verified and mandatory_evidence_ok) else "FAIL"

    content_bytes_used = content_cap - remaining_budget[0]
    rejected_sanitized = [
        {"path": str(item.get("path", ""))[:160], "reason": str(item.get("reason", ""))[:64]}
        for item in rejected_unsafe_references
    ]
    missing_sanitized = [str(x)[:160] for x in missing_mandatory]
    excluded_mandatory_sanitized = [str(x)[:160] for x in excluded_mandatory_due_to_budget]
    residuals_sanitized = [str(x)[:160] for x in residuals]

    def _build_receipt(
        *,
        list_cap: int | None,
        optional_cap: int,
        include_excluded_classes: bool,
    ) -> dict[str, object]:
        def _slice(items: list) -> list:
            return items if list_cap is None else items[:list_cap]

        doc: dict[str, object] = {
            "source_sha": source_sha,
            "run_id": run_id,
            "run_attempt": run_attempt,
            "project": project,
            "execution_admitted": admitted,
            "preflight_refused": not admitted,
            "preflight_failure": preflight_failure,
            "preflight_residuals_absent": preflight_residuals_absent,
            "residuals_checked": residuals_checked,
            "disposition": disposition,
            "exit_code": effective_rc,
            "workload_exit_code": rc if admitted else None,
            "budget": budget,
            "residuals_count": len(residuals_sanitized),
            "residuals": _slice(residuals_sanitized),
            "owner_cleanup_verified": owner_cleanup_verified,
            "owner_release_verified": owner_release_verified,
            "observer_cleanup_verified": observer_cleanup_verified,
            "cleanup_verified": cleanup_verified,
            "mandatory_evidence_ok": mandatory_evidence_ok,
            "missing_mandatory_count": len(missing_sanitized),
            "missing_mandatory": _slice(missing_sanitized),
            "excluded_mandatory_due_to_budget_count": len(excluded_mandatory_sanitized),
            "excluded_mandatory_due_to_budget": _slice(excluded_mandatory_sanitized),
            "rejected_unsafe_references_count": len(rejected_sanitized),
            "rejected_unsafe_references": _slice(rejected_sanitized),
            "excluded_secret_count": excluded_secret_count,
            "skipped_optional_due_to_budget_count": len(skipped_optional_budget),
            "skipped_optional_due_to_budget": skipped_optional_budget[:optional_cap] if optional_cap > 0 else [],
            "retention_days": 7,
            "file_bytes_limit": max_file_bytes,
            "bundle_bytes_limit": max_bundle_bytes,
            "receipt_reserve_bytes": effective_reserve,
            "exported_content_bytes": content_bytes_used,
            "exported_files_count": len(exported),
            "exported_files": _slice(exported),
        }
        if preflight_failure_stage:
            doc["preflight_failure_stage"] = _redact_text_inline(preflight_failure_stage)[:80]
        if preflight_failure_reason:
            doc["preflight_failure_reason"] = _redact_text_inline(preflight_failure_reason)[:240]
        if include_excluded_classes:
            doc["excluded_classes"] = [
                "pki/", "agent-certs/", "*.key", "*.pem", "*.p12", "*.jks", ".env", "raw container-state env"
            ]
        if list_cap is not None:
            doc["receipt_compacted"] = True
            doc["rejected_unsafe_omitted_count"] = max(0, len(rejected_sanitized) - len(doc["rejected_unsafe_references"]))  # type: ignore[arg-type]
            doc["missing_mandatory_omitted_count"] = max(0, len(missing_sanitized) - len(doc["missing_mandatory"]))  # type: ignore[arg-type]
            doc["excluded_mandatory_omitted_count"] = max(0, len(excluded_mandatory_sanitized) - len(doc["excluded_mandatory_due_to_budget"]))  # type: ignore[arg-type]
            doc["residuals_omitted_count"] = max(0, len(residuals_sanitized) - len(doc["residuals"]))  # type: ignore[arg-type]
            doc["exported_files_omitted_count"] = max(0, len(exported) - len(doc["exported_files"]))  # type: ignore[arg-type]
        return doc

    receipt_path = export_dir / "qualification-receipt.json"
    receipt_budget = max(0, max_bundle_bytes - content_bytes_used)
    attempts = [
        (None, 50, True, {"indent": 2}),
        (10, 0, True, {"indent": 2}),
        (3, 0, False, {"separators": (",", ":")}),
        (0, 0, False, {"separators": (",", ":")}),
    ]
    receipt_bytes = b""
    for lcap, ocap, inc_classes, dump_kw in attempts:
        doc = _build_receipt(list_cap=lcap, optional_cap=ocap, include_excluded_classes=inc_classes)
        candidate_bytes = (json.dumps(doc, **dump_kw) + "\n").encode("utf-8")
        receipt_bytes = candidate_bytes
        if len(receipt_bytes) <= receipt_budget:
            break
    if len(receipt_bytes) > receipt_budget:
        minimal_doc = {
            "source_sha": source_sha,
            "run_id": run_id,
            "project": project,
            "execution_admitted": admitted,
            "preflight_refused": not admitted,
            "preflight_failure": preflight_failure,
            "disposition": disposition,
            "exit_code": effective_rc,
            "cleanup_verified": cleanup_verified,
            "mandatory_evidence_ok": mandatory_evidence_ok,
            "residuals_count": len(residuals_sanitized),
            "missing_mandatory_count": len(missing_sanitized),
            "excluded_mandatory_count": len(excluded_mandatory_sanitized),
            "rejected_unsafe_count": len(rejected_sanitized),
            "exported_files_count": len(exported),
            "exported_content_bytes": content_bytes_used,
            "bundle_bytes_limit": max_bundle_bytes,
            "receipt_compacted": True,
        }
        receipt_bytes = (json.dumps(minimal_doc, separators=(",", ":")) + "\n").encode("utf-8")
    if content_bytes_used + len(receipt_bytes) > max_bundle_bytes:
        raise ValueError(
            f"Final receipt ({len(receipt_bytes)}B) plus content ({content_bytes_used}B) "
            f"exceeds max_bundle_bytes={max_bundle_bytes}"
        )
    receipt_path.write_bytes(receipt_bytes)
    return receipt_path


def inspect_summary_unsafe_references(run_dir: Path) -> list[dict[str, str]]:
    """Inspect all paths read by format_non_secret_summary for symlinks or confinement escapes."""
    unsafe: list[dict[str, str]] = []
    if not run_dir.exists() and not run_dir.is_symlink():
        return unsafe
    if run_dir.is_symlink():
        return [{"path": "e2e-run", "reason": "unsafe_root_symlink"}]
    for fname in ("source-head.txt", "exits.txt", "identity-profile.txt"):
        fpath = run_dir / fname
        if fpath.exists() or fpath.is_symlink():
            safe, reason = _inspect_safe_file(fpath, run_dir)
            if not safe:
                unsafe.append({"path": f"e2e-run/{fname}", "reason": reason})
    evidence_dir = run_dir / "evidence"
    if evidence_dir.is_symlink():
        unsafe.append({"path": "e2e-run/evidence", "reason": "unsafe_symlink_rejected"})
    elif evidence_dir.is_dir():
        for p in sorted(evidence_dir.rglob("*")):
            if p.is_symlink():
                rel = p.relative_to(run_dir)
                unsafe.append({"path": f"e2e-run/{rel}", "reason": "unsafe_symlink_rejected"})
    return unsafe


def format_non_secret_summary(run_dir: Path, project: str, residuals: list[str], *, budget_reason: str = "") -> str:
    """Render bounded non-secret summary lines, strictly rejecting symlinks and redacting secrets."""
    lines = [
        f"## RT03 Hosted Qualification Summary (`{project}`)",
        "",
    ]
    if budget_reason:
        lines.append(f"- Budget state: `{budget_reason}`")
    if run_dir.is_symlink():
        lines.append("- e2e-run: `REJECTED_UNSAFE_REFERENCE (unsafe_root_symlink)`")
    else:
        for fname in ("source-head.txt", "exits.txt", "identity-profile.txt"):
            fpath = run_dir / fname
            if fpath.exists() or fpath.is_symlink():
                safe, reason = _inspect_safe_file(fpath, run_dir)
                if not safe:
                    lines.append(f"### `{fname}`")
                    lines.append(f"- `REJECTED_UNSAFE_REFERENCE ({reason})`")
                    continue
                content = _sanitize_payload_bounded(
                    fpath.read_text(encoding="utf-8", errors="replace"), fpath.suffix
                ).strip()
                lines.append(f"### `{fname}`")
                lines.append("```text")
                lines.append(content[:2000])
                lines.append("```")

        evidence_dir = run_dir / "evidence"
        if evidence_dir.is_symlink():
            lines.append("### Evidence artifacts")
            lines.append("- `REJECTED_UNSAFE_REFERENCE (unsafe_symlink_rejected)`")
        elif evidence_dir.is_dir():
            files: list[str] = []
            unsafe_ev_count = 0
            for p in sorted(evidence_dir.rglob("*")):
                if p.is_symlink():
                    unsafe_ev_count += 1
                    continue
                if not p.is_file():
                    continue
                rel_ev = p.relative_to(evidence_dir)
                if _is_secret_or_restricted(rel_ev) or p.suffix.lower() not in ALLOWED_EVIDENCE_SUFFIXES:
                    continue
                safe, _ = _inspect_safe_file(p, run_dir)
                if not safe:
                    unsafe_ev_count += 1
                    continue
                files.append(str(rel_ev))
            lines.append(f"### Evidence artifacts ({len(files)} files, keys excluded, unsafe_rejected={unsafe_ev_count})")
            for rel in files[:40]:
                lines.append(f"- `{rel}`")
            if len(files) > 40:
                lines.append(f"- ... ({len(files) - 40} more)")

    if residuals:
        lines.append("### Residual Docker resources (FAIL-CLOSED)")
        for item in residuals:
            lines.append(f"- `{item}`")
    else:
        lines.append("### Residual Docker resources")
        lines.append("- None (`containers=0`, `networks=0`, `volumes=0`)")
    return "\n".join(lines) + "\n"


def build_runtime_owner_requests(
    repo_root: Path,
    observer_dir: Path,
    project: str,
    *,
    stage_timeout: int,
    workload_timeout: int,
    work_cutoff_epoch: int | None = None,
) -> str:
    """Build JSON-lines command stream for scripts/runtime_owner.py."""
    stage_argv = [
        "python3",
        str(repo_root / "tests/agent-runtime-e2e/hosted_rt03.py"),
        "stage-observer",
        "--repo-root", str(repo_root),
        "--observer-dir", str(observer_dir),
        "--project", project,
        "--timeout-seconds", str(stage_timeout),
    ]
    if work_cutoff_epoch is not None:
        stage_argv.extend(["--work-cutoff-epoch", str(work_cutoff_epoch)])
    lines = [
        json.dumps({"label": "stage-kafka-observer", "argv": stage_argv, "timeout": stage_timeout}),
        json.dumps({"label": "workload", "argv": ["bash", str(repo_root / "tests/agent-runtime-e2e/run-isolated.sh")], "timeout": workload_timeout}),
        json.dumps({"action": "release"}),
    ]
    return "\n".join(lines) + "\n"


def emit_preflight_failure_receipt(
    export_dir: Path,
    *,
    source_sha: str,
    run_id: str,
    run_attempt: str = "1",
    failure_stage: str = "offline_preflight",
    reason: str = "Offline preflight failed before runtime admission",
    preflight_log: Path | None = None,
    only_if_missing: bool = False,
    work_cutoff_epoch: int | None = None,
    job_deadline_epoch: int | None = None,
    now_epoch: float | None = None,
    check_residuals: bool = False,
    max_file_bytes: int = MAX_EVIDENCE_FILE_BYTES,
    max_bundle_bytes: int = MAX_EVIDENCE_BUNDLE_BYTES,
    receipt_reserve_bytes: int = RECEIPT_RESERVE_BYTES,
    runner=subprocess.run,
) -> Path:
    """Emit a bounded non-secret failure receipt when execution fails before runtime admission."""
    existing_receipt = export_dir / "qualification-receipt.json"
    if only_if_missing and existing_receipt.exists() and not existing_receipt.is_symlink() and existing_receipt.is_file():
        try:
            existing_obj = json.loads(existing_receipt.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            existing_obj = None
        if isinstance(existing_obj, dict) and existing_obj.get("disposition") and existing_obj.get("run_id"):
            return existing_receipt

    work_cutoff = _env_int("PLATFORM_CI_WORK_CUTOFF_EPOCH") if work_cutoff_epoch is None else work_cutoff_epoch
    job_deadline = _env_int("PLATFORM_CI_JOB_DEADLINE_EPOCH") if job_deadline_epoch is None else job_deadline_epoch
    budget = compute_remaining_budgets(work_cutoff, job_deadline, now_epoch=now_epoch)
    budget["admitted"] = False
    budget["reason"] = _redact_text_inline(reason)[:240]

    project = make_project_name(run_id, run_attempt)
    residuals = check_project_residuals(project, runner=runner) if check_residuals else []
    receipt_path = export_non_secret_evidence(
        export_dir,
        source_sha=source_sha,
        run_id=run_id,
        run_attempt=run_attempt,
        project=project,
        rc=1,
        residuals=residuals,
        budget=budget,
        preflight_log=preflight_log,
        preflight_failure=True,
        preflight_failure_stage=failure_stage,
        preflight_failure_reason=reason,
        residuals_checked=check_residuals,
        max_file_bytes=max_file_bytes,
        max_bundle_bytes=max_bundle_bytes,
        receipt_reserve_bytes=receipt_reserve_bytes,
    )
    step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
    msg = (
        f"## RT03 Hosted Qualification Failed Pre-Admission (`{project}`)\n"
        f"- Stage: `{_redact_text_inline(failure_stage)[:80]}`\n"
        f"- Reason: `{_redact_text_inline(reason)[:240]}`\n"
        "- Cleanup: `NOT_APPLICABLE (execution_admitted=false, cleanup_verified=false)`\n"
    )
    if step_summary:
        with Path(step_summary).open("a", encoding="utf-8") as fh:
            fh.write(msg)
    return receipt_path


def verify_clean(
    run_id: str,
    run_attempt: str = "1",
    *,
    export_dir: Path | None = None,
    runner=subprocess.run,
) -> int:
    """Verify cleanup only when runtime execution was actually admitted."""
    project = make_project_name(run_id, run_attempt)
    if export_dir is not None:
        receipt_path = export_dir / "qualification-receipt.json"
        if receipt_path.is_symlink():
            print(f"::error::Refusing unsafe symlink qualification receipt: {receipt_path}", file=sys.stderr)
            return 1
        if receipt_path.is_file():
            try:
                receipt = json.loads(receipt_path.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError) as exc:
                print(f"::error::Failed to parse qualification receipt {receipt_path}: {exc}", file=sys.stderr)
                return 1
            if not isinstance(receipt, dict) or receipt.get("execution_admitted") is not True:
                admitted_val = receipt.get("execution_admitted") if isinstance(receipt, dict) else None
                cleanup_val = receipt.get("cleanup_verified") if isinstance(receipt, dict) else None
                print(
                    f"[NOT_ADMITTED] Workload for {project} was not admitted "
                    f"(execution_admitted={admitted_val}, cleanup_verified={cleanup_val}); "
                    "workload cleanup verification skipped."
                )
                return 0

    residuals = check_project_residuals(project, runner=runner)
    if residuals:
        for item in residuals:
            print(f"::error::Residual RT03 resource detected: {item}", file=sys.stderr)
        return 1
    print(f"[OK] Zero residual Docker & helper resources for {project}")
    return 0


def run_hosted_rt03(
    repo_root: Path,
    work_dir: Path,
    *,
    run_id: str,
    run_attempt: str = "1",
    export_dir: Path | None = None,
    source_sha: str = "",
    include_observer_qualify: bool = False,
    include_identity_profile: bool = False,
    work_cutoff_epoch: int | None = None,
    job_deadline_epoch: int | None = None,
    now_epoch: float | None = None,
    runner=subprocess.run,
) -> int:
    work_cutoff = _env_int("PLATFORM_CI_WORK_CUTOFF_EPOCH") if work_cutoff_epoch is None else work_cutoff_epoch
    job_deadline = _env_int("PLATFORM_CI_JOB_DEADLINE_EPOCH") if job_deadline_epoch is None else job_deadline_epoch
    budget = compute_remaining_budgets(work_cutoff, job_deadline, now_epoch=now_epoch)
    project = make_project_name(run_id, run_attempt)

    if not budget["admitted"]:
        residuals = check_project_residuals(project, runner=runner)
        if export_dir is not None:
            export_non_secret_evidence(
                export_dir,
                source_sha=source_sha,
                run_id=run_id,
                run_attempt=run_attempt,
                project=project,
                rc=75,
                residuals=residuals,
                budget=budget,
            )
        step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
        msg = f"## RT03 Hosted Qualification Refused (`{project}`)\n- {budget['reason']}\n"
        if step_summary:
            with Path(step_summary).open("a", encoding="utf-8") as fh:
                fh.write(msg)
        else:
            print(msg, file=sys.stderr)
        return 75

    try:
        prepared = prepare_campaign(
            repo_root,
            work_dir,
            run_id=run_id,
            run_attempt=run_attempt,
            command_timeout=int(budget["command_timeout"]),
            session_timeout=int(budget["session_timeout"]),
            cleanup_timeout=int(budget["cleanup_timeout"]),
        )
    except Exception as exc:
        if export_dir is not None:
            emit_preflight_failure_receipt(
                export_dir,
                source_sha=source_sha,
                run_id=run_id,
                run_attempt=run_attempt,
                failure_stage="prepare_campaign",
                reason=f"{type(exc).__name__}: {exc}",
                work_cutoff_epoch=work_cutoff,
                job_deadline_epoch=job_deadline,
                now_epoch=now_epoch,
                check_residuals=False,
                runner=runner,
            )
        print(f"::error::RT03 campaign preparation failed pre-admission: {exc}", file=sys.stderr)
        return 1
    campaign_path = prepared["campaign_path"]
    campaign = prepared["campaign"]
    owner_evidence = prepared["owner_evidence"]
    run_dir = prepared["run_dir"]
    observer_dir = prepared["observer_dir"]
    lock_path = prepared["lock_path"]

    assert isinstance(campaign_path, Path)
    assert isinstance(owner_evidence, Path)
    assert isinstance(run_dir, Path)
    assert isinstance(observer_dir, Path)
    assert isinstance(lock_path, Path)

    rc = 1
    try:
        env = os.environ.copy()
        env["PLATFORM_E2E_RUN_DIR"] = str(run_dir)
        env["PLATFORM_KAFKA_OBSERVER_CLASSES"] = str(observer_dir / "classes")
        env["PLATFORM_E2E_IDENTITY"] = "1" if include_identity_profile else "0"
        if include_observer_qualify:
            env["PLATFORM_KAFKA_OBSERVER_QUALIFY"] = "1"
        stdin_payload = build_runtime_owner_requests(
            repo_root,
            observer_dir,
            str(campaign["project"]),
            stage_timeout=int(budget["stage_timeout"]),
            workload_timeout=int(budget["workload_timeout"]),
            work_cutoff_epoch=work_cutoff,
        )
        cmd = [
            "bash",
            str(repo_root / "scripts/platform.sh"),
            "runtime",
            "--config",
            str(campaign_path),
            "--disposable-fixture",
        ]
        proc = runner(cmd, cwd=str(repo_root), env=env, input=stdin_payload, text=True, check=False)
        rc = int(proc.returncode)
    finally:
        residuals = check_project_residuals(str(campaign["project"]), runner=runner)
        unsafe_summary_refs = inspect_summary_unsafe_references(run_dir)
        summary = format_non_secret_summary(run_dir, str(campaign["project"]), residuals, budget_reason=str(budget["reason"]))
        step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
        if step_summary:
            with Path(step_summary).open("a", encoding="utf-8") as fh:
                fh.write(summary)
        else:
            print(summary)
        if export_dir is not None:
            receipt_path = export_non_secret_evidence(
                export_dir,
                source_sha=source_sha,
                run_id=run_id,
                run_attempt=run_attempt,
                project=str(campaign["project"]),
                rc=1 if ((residuals or unsafe_summary_refs) and rc == 0) else rc,
                residuals=residuals,
                budget=budget,
                owner_evidence=owner_evidence,
                run_dir=run_dir,
                observer_dir=observer_dir,
            )
            exported_receipt = json.loads(receipt_path.read_text(encoding="utf-8"))
            if exported_receipt.get("disposition") != "PASS" and rc == 0:
                rc = int(exported_receipt.get("exit_code") or 1)
        elif unsafe_summary_refs and rc == 0:
            rc = 1
        if lock_path.exists():
            lock_path.unlink()

    if residuals and rc == 0:
        return 1
    return rc


def main() -> int:
    parser = argparse.ArgumentParser(description="Hosted GitHub Actions runner harness for RT03")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_run = sub.add_parser("run")
    p_run.add_argument("--repo-root", type=Path, default=REPO_ROOT_DEFAULT)
    p_run.add_argument("--work-dir", type=Path, required=True)
    p_run.add_argument("--export-dir", type=Path, default=None)
    p_run.add_argument("--source-sha", default="")
    p_run.add_argument("--run-id", required=True)
    p_run.add_argument("--run-attempt", default="1")
    p_run.add_argument("--include-observer-qualify", action="store_true")
    p_run.add_argument("--include-identity-profile", action="store_true")
    p_run.add_argument("--work-cutoff-epoch", type=int, default=None)
    p_run.add_argument("--job-deadline-epoch", type=int, default=None)

    p_stage = sub.add_parser("stage-observer")
    p_stage.add_argument("--repo-root", type=Path, default=REPO_ROOT_DEFAULT)
    p_stage.add_argument("--observer-dir", type=Path, required=True)
    p_stage.add_argument("--project", required=True)
    p_stage.add_argument("--timeout-seconds", type=int, default=600)
    p_stage.add_argument("--work-cutoff-epoch", type=int, default=None)

    p_clean = sub.add_parser("verify-clean")
    p_clean.add_argument("--run-id", required=True)
    p_clean.add_argument("--run-attempt", default="1")
    p_clean.add_argument("--export-dir", type=Path, default=None)

    p_pre = sub.add_parser("preflight-failure")
    p_pre.add_argument("--export-dir", type=Path, required=True)
    p_pre.add_argument("--source-sha", default="")
    p_pre.add_argument("--run-id", required=True)
    p_pre.add_argument("--run-attempt", default="1")
    p_pre.add_argument("--failure-stage", default="offline_preflight")
    p_pre.add_argument("--reason", default="Offline preflight failed before runtime admission")
    p_pre.add_argument("--preflight-log", type=Path, default=None)
    p_pre.add_argument("--only-if-missing", action="store_true")
    p_pre.add_argument("--check-residuals", action="store_true")

    args = parser.parse_args()
    if args.cmd == "run":
        return run_hosted_rt03(
            args.repo_root,
            args.work_dir,
            run_id=args.run_id,
            run_attempt=args.run_attempt,
            export_dir=args.export_dir,
            source_sha=args.source_sha,
            include_observer_qualify=args.include_observer_qualify,
            include_identity_profile=args.include_identity_profile,
            work_cutoff_epoch=args.work_cutoff_epoch,
            job_deadline_epoch=args.job_deadline_epoch,
        )
    if args.cmd == "stage-observer":
        work_cutoff = _env_int("PLATFORM_CI_WORK_CUTOFF_EPOCH") if args.work_cutoff_epoch is None else args.work_cutoff_epoch
        stage_kafka_observer(
            args.repo_root,
            args.observer_dir,
            project=args.project,
            timeout_seconds=args.timeout_seconds,
            work_cutoff_epoch=work_cutoff,
        )
        return 0
    if args.cmd == "preflight-failure":
        emit_preflight_failure_receipt(
            args.export_dir,
            source_sha=args.source_sha,
            run_id=args.run_id,
            run_attempt=args.run_attempt,
            failure_stage=args.failure_stage,
            reason=args.reason,
            preflight_log=args.preflight_log,
            only_if_missing=args.only_if_missing,
            check_residuals=args.check_residuals,
        )
        return 0
    return verify_clean(args.run_id, args.run_attempt, export_dir=args.export_dir)


if __name__ == "__main__":
    sys.exit(main())
