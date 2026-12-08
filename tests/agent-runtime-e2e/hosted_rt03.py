#!/usr/bin/env python3
"""GitHub-hosted runner adapter for isolated RT03 agent-runtime E2E qualification.

Prepares disposable $RUNNER_TEMP / tempdir custody artifacts, builds the
KafkaCommittedRange 3.8.0 observer classes in-job using approved containers,
invokes ``scripts/platform.sh runtime --disposable-fixture``, and verifies
fail-closed project cleanup without modifying local developer custody locks.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import uuid

KAFKA_IMAGE = "apache/kafka:3.8.0"
KAFKA_CLIENT_NAME = "kafka-clients-3.8.0.jar"
KAFKA_CLIENT_CONTAINER_PATH = f"/opt/kafka/libs/{KAFKA_CLIENT_NAME}"
JDK_IMAGE = "maven:3.9.9-eclipse-temurin-21-alpine"
PROJECT_RE = re.compile(r"^agent-e2e-[a-z0-9-]{8,80}$")

# Import runtime_owner statically when loaded cleanly so campaign validation matches 1:1.
REPO_ROOT_DEFAULT = Path(__file__).resolve().parents[2]
SCRIPTS_DIR = REPO_ROOT_DEFAULT / "scripts"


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


def stage_kafka_observer(
    repo_root: Path,
    observer_dir: Path,
    runner=subprocess.run,
) -> dict:
    """Extract kafka-clients-3.8.0.jar from apache/kafka:3.8.0 and compile observer classes."""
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

    extract_cid = f"rt03-kafka-jar-{uuid.uuid4().hex[:12]}"
    created = False
    try:
        runner(["docker", "create", "--name", extract_cid, KAFKA_IMAGE], check=True)
        created = True
        runner(
            ["docker", "cp", f"{extract_cid}:{KAFKA_CLIENT_CONTAINER_PATH}", str(jar_path)],
            check=True,
        )
    finally:
        if created:
            runner(["docker", "rm", "-f", extract_cid], check=False)

    runner(
        [
            "docker",
            "run",
            "--rm",
            "--network",
            "none",
            "-v",
            f"{java_source.parent}:/src:ro",
            "-v",
            f"{jar_path}:/opt/{KAFKA_CLIENT_NAME}:ro",
            "-v",
            f"{class_dir}:/out",
            JDK_IMAGE,
            "javac",
            "-d",
            "/out",
            "-cp",
            f"/opt/{KAFKA_CLIENT_NAME}",
            f"/src/{java_source.name}",
        ],
        check=True,
    )
    return build_observer_manifest(java_source, jar_path, class_dir)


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
    term_grace: int = 5,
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
    # run-isolated.sh requires PLATFORM_E2E_RUN_DIR not to exist beforehand.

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
    """Return any residual Docker containers, networks, or volumes matching project."""
    if not PROJECT_RE.fullmatch(project):
        raise ValueError(f"Refusing ambiguous project residual check for {project!r}")
    residuals: list[str] = []
    checks = [
        ("containers", ["docker", "ps", "-a", "--filter", f"label=com.docker.compose.project={project}", "--format", "{{.ID}} {{.Names}} {{.Status}}"]),
        ("networks", ["docker", "network", "ls", "--filter", f"name=^{project}-", "--format", "{{.Name}}"]),
        ("volumes", ["docker", "volume", "ls", "--filter", f"name=^{project}-", "--format", "{{.Name}}"]),
    ]
    for kind, cmd in checks:
        proc = runner(cmd, capture_output=True, text=True, check=False)
        if proc.returncode != 0:
            residuals.append(f"{kind}: docker query failed rc={proc.returncode}")
            continue
        for line in proc.stdout.splitlines():
            if line.strip():
                residuals.append(f"{kind}: {line.strip()}")
    return residuals


def format_non_secret_summary(run_dir: Path, project: str, residuals: list[str]) -> str:
    """Render bounded non-secret summary lines, strictly omitting pki/ and private keys."""
    lines = [
        f"## RT03 Hosted Qualification Summary (`{project}`)",
        "",
    ]
    for fname in ("source-head.txt", "exits.txt", "identity-profile.txt"):
        fpath = run_dir / fname
        if fpath.is_file():
            content = fpath.read_text(encoding="utf-8", errors="replace").strip()
            lines.append(f"### `{fname}`")
            lines.append("```text")
            lines.append(content[:2000])
            lines.append("```")

    evidence_dir = run_dir / "evidence"
    if evidence_dir.is_dir():
        files = sorted(
            str(p.relative_to(evidence_dir))
            for p in evidence_dir.rglob("*")
            if p.is_file() and "pki" not in p.parts and not p.name.endswith(".key")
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


def run_hosted_rt03(
    repo_root: Path,
    work_dir: Path,
    *,
    run_id: str,
    run_attempt: str = "1",
    include_observer_qualify: bool = False,
    include_identity_profile: bool = False,
    runner=subprocess.run,
) -> int:
    prepared = prepare_campaign(
        repo_root,
        work_dir,
        run_id=run_id,
        run_attempt=run_attempt,
    )
    campaign_path = prepared["campaign_path"]
    campaign = prepared["campaign"]
    run_dir = prepared["run_dir"]
    observer_dir = prepared["observer_dir"]
    project = str(campaign["project"])
    lock_path = prepared["lock_path"]

    assert isinstance(campaign_path, Path)
    assert isinstance(run_dir, Path)
    assert isinstance(observer_dir, Path)
    assert isinstance(lock_path, Path)

    try:
        stage_kafka_observer(repo_root, observer_dir, runner=runner)
        env = os.environ.copy()
        env["PLATFORM_E2E_RUN_DIR"] = str(run_dir)
        env["PLATFORM_KAFKA_OBSERVER_CLASSES"] = str(observer_dir / "classes")
        env["PLATFORM_E2E_IDENTITY"] = "1" if include_identity_profile else "0"
        if include_observer_qualify:
            env["PLATFORM_KAFKA_OBSERVER_QUALIFY"] = "1"
        cmd = [
            "bash",
            str(repo_root / "scripts/platform.sh"),
            "runtime",
            "--config",
            str(campaign_path),
            "--disposable-fixture",
            "--execute",
            "bash",
            str(repo_root / "tests/agent-runtime-e2e/run-isolated.sh"),
        ]
        proc = runner(cmd, cwd=str(repo_root), env=env, check=False)
        rc = int(proc.returncode)
    finally:
        residuals = check_project_residuals(project, runner=runner)
        summary = format_non_secret_summary(run_dir, project, residuals)
        step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
        if step_summary:
            with Path(step_summary).open("a", encoding="utf-8") as fh:
                fh.write(summary)
        else:
            print(summary)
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
    p_run.add_argument("--run-id", required=True)
    p_run.add_argument("--run-attempt", default="1")
    p_run.add_argument("--include-observer-qualify", action="store_true")
    p_run.add_argument("--include-identity-profile", action="store_true")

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
            include_observer_qualify=args.include_observer_qualify,
            include_identity_profile=args.include_identity_profile,
        )
    project = make_project_name(args.run_id, args.run_attempt)
    residuals = check_project_residuals(project)
    if residuals:
        for item in residuals:
            print(f"::error::Residual RT03 resource detected: {item}", file=sys.stderr)
        return 1
    print(f"[OK] Zero residual Docker resources for {project}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
