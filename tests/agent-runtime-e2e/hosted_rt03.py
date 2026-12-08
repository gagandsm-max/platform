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

SECRET_DIR_PARTS = {"pki", "agent-certs", "certs", "secrets", "keys"}
SECRET_FILE_SUFFIXES = (".key", ".pem", ".p12", ".pfx", ".jks", ".keystore", ".truststore", ".crt", ".csr")
SECRET_VALUE_RE = re.compile(
    r"(?im)(Authorization\s*:\s*Bearer\s+\S+|-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|"
    r"\b(?:CLIENT_SECRET|PASSWORD|PASSWD|PRIVATE_KEY|API_KEY|ACCESS_TOKEN|REFRESH_TOKEN)\s*[=:]\s*\S+)"
)
SECRET_ENV_KEY_RE = re.compile(r"(?:SECRET|PASSWORD|PASSWD|TOKEN|PRIVATE_KEY|CREDENTIAL|API_KEY)", re.IGNORECASE)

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


def _redact_text(text: str) -> str:
    redacted = SECRET_VALUE_RE.sub("[REDACTED]", text)
    encoded = redacted.encode("utf-8")
    if len(encoded) > MAX_EVIDENCE_FILE_BYTES:
        head_budget = 64 * 1024
        tail_budget = MAX_EVIDENCE_FILE_BYTES - head_budget - 64
        head = encoded[:head_budget].decode("utf-8", errors="ignore")
        tail = encoded[-tail_budget:].decode("utf-8", errors="ignore")
        redacted = f"{head}\n...[TRUNCATED_BOUNDED_RETENTION]...\n{tail}"
    return redacted


def _sanitize_compose_graph(compose_path: Path) -> dict | None:
    if not compose_path.is_file():
        return None
    raw = json.loads(compose_path.read_text(encoding="utf-8", errors="replace"))
    services_out = {}
    for name, svc in (raw.get("services") or {}).items():
        if not isinstance(svc, dict):
            continue
        env_raw = svc.get("environment") or {}
        if isinstance(env_raw, dict):
            env_safe = {
                k: ("[REDACTED]" if SECRET_ENV_KEY_RE.search(str(k)) else v)
                for k, v in env_raw.items()
            }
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


def _copy_allowlisted_text(src: Path, dst: Path, remaining_budget: list[int]) -> bool:
    if not src.is_file() or remaining_budget[0] <= 0:
        return False
    raw = src.read_text(encoding="utf-8", errors="replace")
    sanitized = _redact_text(raw)
    data = sanitized.encode("utf-8")
    if len(data) > remaining_budget[0]:
        return False
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_bytes(data)
    remaining_budget[0] -= len(data)
    return True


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
) -> Path:
    """Export bounded allowlisted non-secret operational receipts, logs, sanitized graph, and cleanup proof."""
    if export_dir.exists():
        shutil.rmtree(export_dir)
    export_dir.mkdir(parents=True, exist_ok=True)
    remaining_budget = [MAX_EVIDENCE_BUNDLE_BYTES]
    exported: list[str] = []

    if owner_evidence and owner_evidence.is_dir():
        for p in sorted(owner_evidence.iterdir()):
            if not p.is_file() or p.name in EXCLUDED_OWNER_FILES:
                continue
            if p.name in ALLOWED_OWNER_FILES or p.name.startswith(ALLOWED_OWNER_PREFIXES):
                rel = Path("runtime-owner") / p.name
                if _copy_allowlisted_text(p, export_dir / rel, remaining_budget):
                    exported.append(str(rel))

    if observer_dir and observer_dir.is_dir():
        for src, rel in (
            (observer_dir / "classes" / "build.json", Path("observer/build.json")),
            (observer_dir / "observer-lifecycle.json", Path("observer/observer-lifecycle.json")),
        ):
            if _copy_allowlisted_text(src, export_dir / rel, remaining_budget):
                exported.append(str(rel))

    if run_dir and run_dir.is_dir():
        for p in sorted(run_dir.iterdir()):
            if not p.is_file():
                continue
            if p.name in ALLOWED_RUN_DIR_FILES or (p.name.startswith("build-") and p.name.endswith(".log")):
                rel = Path("e2e-run") / p.name
                if _copy_allowlisted_text(p, export_dir / rel, remaining_budget):
                    exported.append(str(rel))

        sanitized_graph = _sanitize_compose_graph(run_dir / "compose.json")
        if sanitized_graph is not None:
            graph_bytes = (json.dumps(sanitized_graph, indent=2) + "\n").encode("utf-8")
            if len(graph_bytes) <= remaining_budget[0]:
                out = export_dir / "e2e-run" / "compose-sanitized.json"
                out.parent.mkdir(parents=True, exist_ok=True)
                out.write_bytes(graph_bytes)
                remaining_budget[0] -= len(graph_bytes)
                exported.append("e2e-run/compose-sanitized.json")

        ev_dir = run_dir / "evidence"
        if ev_dir.is_dir():
            for p in sorted(ev_dir.rglob("*")):
                if not p.is_file():
                    continue
                if any(part in SECRET_DIR_PARTS for part in p.parts):
                    continue
                if p.name.endswith(SECRET_FILE_SUFFIXES) or p.suffix.lower() not in ALLOWED_EVIDENCE_SUFFIXES:
                    continue
                rel = Path("e2e-run/evidence") / p.relative_to(ev_dir)
                if _copy_allowlisted_text(p, export_dir / rel, remaining_budget):
                    exported.append(str(rel))

    owner_cleanup_verified = None
    if owner_evidence and (owner_evidence / "cleanup-result.json").is_file():
        try:
            owner_cleanup_verified = json.loads(
                (owner_evidence / "cleanup-result.json").read_text(encoding="utf-8")
            ).get("cleanup_verified")
        except Exception:
            owner_cleanup_verified = False

    receipt = {
        "source_sha": source_sha,
        "run_id": run_id,
        "run_attempt": run_attempt,
        "project": project,
        "exit_code": rc,
        "budget": budget,
        "residuals": residuals,
        "owner_cleanup_verified": owner_cleanup_verified,
        "cleanup_verified": (not residuals) and (owner_cleanup_verified is not False),
        "retention_days": 7,
        "excluded_classes": ["pki/", "agent-certs/", "*.key", "*.pem", "*.p12", "*.jks", "raw container-state env"],
        "exported_files": exported,
    }
    receipt_path = export_dir / "qualification-receipt.json"
    receipt_path.write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")
    return receipt_path


def format_non_secret_summary(run_dir: Path, project: str, residuals: list[str], *, budget_reason: str = "") -> str:
    """Render bounded non-secret summary lines, strictly omitting pki/ and private keys."""
    lines = [
        f"## RT03 Hosted Qualification Summary (`{project}`)",
        "",
    ]
    if budget_reason:
        lines.append(f"- Budget state: `{budget_reason}`")
    for fname in ("source-head.txt", "exits.txt", "identity-profile.txt"):
        fpath = run_dir / fname
        if fpath.is_file():
            content = _redact_text(fpath.read_text(encoding="utf-8", errors="replace")).strip()
            lines.append(f"### `{fname}`")
            lines.append("```text")
            lines.append(content[:2000])
            lines.append("```")

    evidence_dir = run_dir / "evidence"
    if evidence_dir.is_dir():
        files = sorted(
            str(p.relative_to(evidence_dir))
            for p in evidence_dir.rglob("*")
            if p.is_file() and not any(part in SECRET_DIR_PARTS for part in p.parts) and not p.name.endswith(SECRET_FILE_SUFFIXES)
        )
        lines.append(f"### Evidence artifacts ({len(files)} files, keys excluded)")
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

    prepared = prepare_campaign(
        repo_root,
        work_dir,
        run_id=run_id,
        run_attempt=run_attempt,
        command_timeout=int(budget["command_timeout"]),
        session_timeout=int(budget["session_timeout"]),
        cleanup_timeout=int(budget["cleanup_timeout"]),
    )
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
        summary = format_non_secret_summary(run_dir, str(campaign["project"]), residuals, budget_reason=str(budget["reason"]))
        step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
        if step_summary:
            with Path(step_summary).open("a", encoding="utf-8") as fh:
                fh.write(summary)
        else:
            print(summary)
        if export_dir is not None:
            export_non_secret_evidence(
                export_dir,
                source_sha=source_sha,
                run_id=run_id,
                run_attempt=run_attempt,
                project=str(campaign["project"]),
                rc=1 if (residuals and rc == 0) else rc,
                residuals=residuals,
                budget=budget,
                owner_evidence=owner_evidence,
                run_dir=run_dir,
                observer_dir=observer_dir,
            )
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
    project = make_project_name(args.run_id, args.run_attempt)
    residuals = check_project_residuals(project)
    if residuals:
        for item in residuals:
            print(f"::error::Residual RT03 resource detected: {item}", file=sys.stderr)
        return 1
    print(f"[OK] Zero residual Docker & helper resources for {project}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
