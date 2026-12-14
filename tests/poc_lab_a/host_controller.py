"""Prepared host stdlib controller; no entry point and no Stage B authority.

Only consumes an already admitted guard Session. Test predicates execute in a
pinned, socket-free, offline disposable container. The prepared runner calls this
module, but its live CLI remains disabled pending exact-head review and Stage B GO.
"""
import json
import os
from pathlib import Path
import subprocess
import time
import uuid

from clients import Blocked, require_session
from guard import OWNER, RUN, require_run

IMAGE = "node@sha256:8f693eaa7e0a8e71560c9a82b55fd54c2ae920a2ba5d2cde28bac7d1c01c9ba5"
MODES = {"ready", "unhealthy", "default-passwords"}
REPO = Path(__file__).resolve().parents[2]
SUPPORTED = {"POC-DEP-02", "POC-SEC-05"}


def argv(repo, name, run):
    require_run(run)
    repo = Path(repo).resolve()
    if repo.is_relative_to("/home/gagan/nms") or repo.is_relative_to("/home/gagan/amrudai-evidence/runtime"):
        raise Blocked("protected toolchain source mount")
    return ["docker", "run", "--rm", "--interactive", "--name", name,
            "--label", OWNER + "=poc-lab", "--label", RUN + "=" + run,
            "--label", "com.docker.compose.project=poc-lab",
            "--label", "poc.lab.role=assertions", "--network", "none",
            "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges:true",
            "--user", str(os.getuid()) + ":" + str(os.getgid()), "--cpus", "1",
            "--memory", "256m", "--pids-limit", "64", "--tmpfs", "/tmp:rw,size=32m,mode=1777",
            "--volume", str(repo) + ":/src:ro", "--workdir", "/src/tests/poc_lab_a",
            "--env", "PYTHONDONTWRITEBYTECODE=1", IMAGE, "python3", "container_assertions.py"]


def remove_helper(session, name, run):
    """Bounded failure cleanup of this invocation's exact positively owned helper."""
    require_session(session)
    inspected = subprocess.run(["docker", "container", "inspect", "--format", "{{json .Config.Labels}}", name],
                               capture_output=True, timeout=10)
    if inspected.returncode:
        # Absence is checked separately: an inspect error alone is not cleanup.
        listed = subprocess.run(["docker", "ps", "-aq", "--filter", "name=^/" + name + "$"],
                                capture_output=True, timeout=10)
        if listed.returncode or listed.stdout.strip():
            raise Blocked("assertion helper custody unresolved")
        return
    labels = json.loads(inspected.stdout)
    if not isinstance(labels, dict) or any(labels.get(key) != value for key, value in
            ((OWNER, "poc-lab"), (RUN, run), ("com.docker.compose.project", "poc-lab"), ("poc.lab.role", "assertions"))):
        raise Blocked("assertion helper ownership mismatch; resource untouched")
    require_session(session)
    removed = subprocess.run(["docker", "container", "rm", "--force", name], capture_output=True, timeout=10)
    if removed.returncode:
        raise Blocked("assertion helper cleanup failed")


def assert_in_container(session, mode, payload):
    require_session(session)
    if mode not in MODES:
        raise Blocked("unsupported container assertion")
    run = session.run
    name = "poc-lab-" + run + "-assert-" + uuid.uuid4().hex[:12]
    data = json.dumps({"mode": mode, "payload": payload}).encode()
    if len(data) > 2 * 1024 * 1024:
        raise Blocked("assertion input exceeds bound")
    result = None
    try:
        result = subprocess.run(argv(REPO, name, run), input=data, capture_output=True, timeout=30)
    finally:
        # Also resolves orphaning on timeout/interrupt; lock is still held here.
        remove_helper(session, name, run)
    require_session(session)
    if len(result.stdout) > 16384 or len(result.stderr) > 16384:
        raise Blocked("assertion output exceeds bound; suppressed")
    try:
        parsed = json.loads(result.stdout)
        if result.returncode not in (0, 1) or parsed.get("assertion") not in ("PASS", "FAIL"):
            raise ValueError()
        if (parsed["assertion"] == "PASS") != (result.returncode == 0):
            raise ValueError()
        # No arbitrary output, raw private values or child stderr reaches receipts.
        actual = parsed.get("actual", {})
        allowed = {"ready", "unhealthy_observed", "unhealthy_predicate_exit", "default_password_marker_occurrences"}
        if not isinstance(actual, dict) or set(actual) - allowed or any(type(v) not in (bool, int) for v in actual.values()):
            raise ValueError()
    except (ValueError, TypeError, AttributeError):
        raise Blocked("assertion protocol failed; private output suppressed") from None
    return result.returncode, actual


def observe(session):
    """Capture Docker metadata only; product predicates live in the child."""
    require_session(session)
    template = ('{"Service":{{json .Service}},"State":{{json .State}},'
                '"Health":{{json .Health}},"ExitCode":{{json .ExitCode}}}')
    status = subprocess.run(["docker", "compose", "-p", "poc-lab", "--profile", "dev", "-f", "-",
                             "ps", "--all", "--format", template],
                            input=json.dumps(session.config).encode(), capture_output=True, timeout=10)
    # No command stderr is exported: it can include expanded private config.
    if len(status.stdout) > 1024 * 1024:
        raise Blocked("Docker status exceeds observation bound")
    return {"raw": status.stdout.decode(), "command_exit": status.returncode,
            "required": [name for name, definition in session.config["services"].items() if definition.get("healthcheck")],
            "completed": [name for name in ("clickhouse-migrate", "pki-permissions", "identity-seed") if name in session.config["services"]]}


def wait_for(session, mode, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        code, actual = assert_in_container(session, mode, observe(session))
        if code == 0:
            return actual
        time.sleep(min(1, max(0, deadline - time.monotonic())))
    raise AssertionError("container assertion did not succeed before the deadline")


def run_case(session, test_id):
    require_session(session)
    if test_id not in SUPPORTED:
        raise Blocked("container-separated adapter not implemented")
    if not (REPO / "tests/helpers/compose-readiness.sh").is_file():
        raise Blocked("candidate lacks reviewed DEP02 helper dependency #456")
    wait_for(session, "ready", 300)
    if test_id == "POC-SEC-05":
        code, actual = assert_in_container(session, "default-passwords", {"config": session.config})
        if code:
            raise AssertionError("container rejected password configuration")
        return actual
    try:
        session.act("force-unhealthy", "valkey")
        actual = wait_for(session, "unhealthy", 60)
    finally:
        if session.saved_valkey_healthcheck is not None:
            session.act("restore-health", "valkey")
        wait_for(session, "ready", 120)
    return {**actual, "restored_ready": True}
