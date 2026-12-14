#!/usr/bin/env python3
"""
POC Builder B shared receipt, lock, guard, quiet-window, and Core/PG/CH assertion helpers.
Label: POC / NOT_CERTIFIED.
"""
from __future__ import annotations

import datetime
import fcntl
import hashlib
import json
import os
import shutil
import ssl
import stat
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Dict, List, Optional

CANONICAL_LOCK_PATH = "/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock"
ALLOWED_STAGES = {"DEV_TEST", "INTEG_TEST", "VERIFY", "DEMO", "FOUNDER"}
ALLOWED_OUTCOMES = {"PASS", "FAIL", "BLOCKED", "NOT_RUN"}


def utc_now_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def utc_stamp() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_text(text: str) -> str:
    return sha256_bytes(text.encode("utf-8"))


def quiet_window_metrics(path: str = "/home/gagan") -> Dict[str, Any]:
    """Capture host load average, free RAM (MiB), and free disk (GiB) per single-host Lead rules."""
    load_1, load_5, load_15 = os.getloadavg()
    mem_avail_kb: Optional[int] = None
    try:
        with open("/proc/meminfo", encoding="utf-8") as f:
            for line in f:
                if line.startswith("MemAvailable:"):
                    mem_avail_kb = int(line.split()[1])
                    break
    except OSError:
        mem_avail_kb = None
    du = shutil.disk_usage(path if os.path.exists(path) else "/")
    return {
        "captured_utc": utc_now_iso(),
        "loadavg": [round(load_1, 2), round(load_5, 2), round(load_15, 2)],
        "mem_available_mib": round(mem_avail_kb / 1024, 1) if mem_avail_kb is not None else None,
        "disk_free_gib": round(du.free / (1024 ** 3), 2),
    }


@contextmanager
def canonical_runtime_lock(lock_path: str = CANONICAL_LOCK_PATH):
    """
    Acquire the canonical host-global runtime lock (Platform_13 §22) using flock.
    Opens read-only without following symlinks; never unlinks, truncates, or recreates.
    """
    p = Path(lock_path)
    try:
        fd = os.open(p, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC)
    except OSError as exc:
        raise RuntimeError(
            f"BLOCKED: canonical lock missing or symlink at {lock_path}; refusing to create a second lock"
        ) from exc
    try:
        before = os.fstat(fd)
        if not stat.S_ISREG(before.st_mode) or before.st_nlink != 1:
            raise RuntimeError(f"BLOCKED: lock must be a single-linked regular file ({lock_path})")
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise RuntimeError(f"RUNTIME_BUSY: lock held by another owner ({lock_path})") from exc
        current = p.stat(follow_symlinks=False)
        if (before.st_dev, before.st_ino) != (current.st_dev, current.st_ino):
            raise RuntimeError(f"BLOCKED: canonical lock inode changed during acquisition ({lock_path})")
        yield fd
    finally:
        try:
            fcntl.flock(fd, fcntl.LOCK_UN)
        except OSError:
            pass
        os.close(fd)


def run_poc_lab_guard(
    guard_script: str,
    args: List[str],
    timeout_sec: int = 180,
    session: Any = None,
) -> subprocess.CompletedProcess:
    """
    Execute a lab fault/restart mutation strictly through Codex's admitted_session
    (`.act(...)`) or external guard script. Never reacquires the canonical flock here
    (outer batch enters `runtime.admitted_session` once around the batch) and never
    runs `docker down -v` or raw container mutations directly.
    """
    if session is not None:
        if not args:
            raise RuntimeError("BLOCKED: empty fault action")
        op = args[0]
        events: List[str] = []
        if op == "outage" and len(args) == 3:
            svc, duration = args[1], int(args[2])
            session.act("stop", svc)
            events.append(f"session.act('stop', {svc!r})")
            time.sleep(max(0, duration))
            session.act("start", svc)
            events.append(f"session.act('start', {svc!r}) after {duration}s")
        elif op == "restart" and len(args) == 2:
            svc = args[1]
            session.act("restart", svc)
            events.append(f"session.act('restart', {svc!r})")
        elif op == "kill-restart" and len(args) == 2:
            svc = args[1]
            session.act("stop", svc)
            session.act("start", svc)
            events.append(f"session.act('stop'+'start', {svc!r})")
        elif op == "restart-stack" and len(args) == 1:
            services = session.config.get("services", {})
            order = ("postgres", "clickhouse", "kafka", "valkey", "core", "ui", "sensor-net", "sensor-infra", "sensor-net-02")
            targets = [s for s in order if s in services]
            for svc in targets:
                session.act("restart", svc)
                events.append(f"session.act('restart', {svc!r})")
        elif op in ("stop", "start", "restart", "pause", "unpause") and len(args) == 2:
            session.act(op, args[1])
            events.append(f"session.act({op!r}, {args[1]!r})")
        else:
            raise RuntimeError(f"BLOCKED: unsupported guarded session fault action {args!r}")
        return subprocess.CompletedProcess(
            args=["admitted_session.act", *args],
            returncode=0,
            stdout="\n".join(events) + "\n",
        )

    if not guard_script or not os.path.isfile(guard_script):
        raise RuntimeError(
            f"BLOCKED: poc-lab guard script missing ({guard_script}); refusing direct container mutation"
        )
    if guard_script.endswith(".py"):
        runner = [sys.executable, guard_script]
    elif guard_script.endswith(".sh"):
        runner = ["bash", guard_script]
    else:
        runner = [guard_script] if os.access(guard_script, os.X_OK) else ["bash", guard_script]
    cmd = runner + args
    return subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=timeout_sec)


class PocLabClients:
    """Loopback Core API, mTLS Sensor ingress, ClickHouse HTTP, and poc-lab PostgreSQL query helper."""

    def __init__(
        self,
        core_url: str,
        ch_url: str,
        pg_container: str,
        pg_user: str,
        pg_db: str,
        ch_user: str,
        ch_password: str,
        bearer_token: Optional[str] = None,
        compose_project: str = "poc-lab",
        mtls_cert: Optional[str] = None,
        mtls_key: Optional[str] = None,
        ca_cert: Optional[str] = None,
    ) -> None:
        self.core_url = core_url.rstrip("/")
        self.ch_url = ch_url.rstrip("/")
        self.pg_container = pg_container
        self.pg_user = pg_user
        self.pg_db = pg_db
        self.ch_user = ch_user
        self.ch_password = ch_password
        self.bearer_token = bearer_token
        self.compose_project = compose_project
        self._ssl_ctx = ssl.create_default_context()
        self._ssl_ctx.check_hostname = False
        self._ssl_ctx.verify_mode = ssl.CERT_NONE
        self._mtls_ctx: Optional[ssl.SSLContext] = None
        if mtls_cert and mtls_key:
            ctx = ssl.create_default_context(cafile=ca_cert) if ca_cert else ssl.create_default_context()
            if not ca_cert:
                ctx.check_hostname = False
                ctx.verify_mode = ssl.CERT_NONE
            ctx.load_cert_chain(certfile=mtls_cert, keyfile=mtls_key)
            self._mtls_ctx = ctx

    def core_request(
        self,
        method: str,
        path: str,
        body: Optional[Dict[str, Any]] = None,
        token: Optional[str] = None,
        extra_headers: Optional[Dict[str, str]] = None,
        use_mtls: bool = False,
    ) -> Dict[str, Any]:
        url = f"{self.core_url}{path}"
        headers = {"Accept": "application/json"}
        effective_token = token if token is not None else self.bearer_token
        if effective_token and not use_mtls:
            headers["Authorization"] = f"Bearer {effective_token}"
        if extra_headers:
            headers.update(extra_headers)
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        ctx = self._mtls_ctx if (use_mtls and self._mtls_ctx is not None) else self._ssl_ctx
        try:
            with urllib.request.urlopen(req, context=ctx, timeout=15) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
                parsed = None
                try:
                    parsed = json.loads(raw) if raw.strip() else None
                except json.JSONDecodeError:
                    parsed = None
                return {"status": resp.status, "body": parsed, "raw": raw}
        except urllib.error.HTTPError as err:
            raw = err.read().decode("utf-8", errors="replace")
            parsed = None
            try:
                parsed = json.loads(raw) if raw.strip() else None
            except json.JSONDecodeError:
                parsed = None
            return {"status": err.code, "body": parsed, "raw": raw}

    def clickhouse_query(self, sql: str) -> List[Dict[str, Any]]:
        full_sql = sql.strip().rstrip(";") + " FORMAT JSONEachRow"
        url = f"{self.ch_url}/?user={urllib.parse.quote(self.ch_user)}&password={urllib.parse.quote(self.ch_password)}"
        req = urllib.request.Request(url, data=full_sql.encode("utf-8"), method="POST")
        with urllib.request.urlopen(req, timeout=15) as resp:
            if resp.status != 200:
                raise RuntimeError(f"ClickHouse HTTP {resp.status}")
            raw = resp.read().decode("utf-8")
        rows: List[Dict[str, Any]] = []
        for line in raw.splitlines():
            if line.strip():
                rows.append(json.loads(line))
        return rows

    def verify_poc_lab_container(self, container_name: str) -> None:
        proc = subprocess.run(
            ["docker", "inspect", "--format", "{{index .Config.Labels \"com.docker.compose.project\"}}", container_name],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=10,
        )
        if proc.returncode != 0 or proc.stdout.strip() != self.compose_project:
            raise RuntimeError(
                f"SAFETY_ABORT: container {container_name} project label is {proc.stdout.strip()!r}, expected {self.compose_project!r}"
            )

    def postgres_query(self, sql: str) -> str:
        self.verify_poc_lab_container(self.pg_container)
        proc = subprocess.run(
            ["docker", "exec", self.pg_container, "psql", "-U", self.pg_user, "-d", self.pg_db, "-AtF", "|", "-c", sql],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=15,
        )
        if proc.returncode != 0:
            raise RuntimeError(f"PostgreSQL query failed: {proc.stderr.strip()}")
        return proc.stdout


def write_evidence_bundle(
    evidence_root: str,
    test_id: str,
    stage: str,
    candidate_commit: str,
    candidate_tree: str,
    command: str,
    cwd: str,
    started_utc: str,
    ended_utc: str,
    exit_code: int,
    product_outcome: str,
    expected_outcome: str,
    output_text: str,
    executor_family: str = "gemini",
    code_author_family: str = "gemini",
    independent: bool = False,
    artifacts: Optional[Dict[str, Any]] = None,
) -> str:
    if stage not in ALLOWED_STAGES:
        raise ValueError(f"Invalid stage: {stage}")
    if product_outcome not in ALLOWED_OUTCOMES:
        raise ValueError(f"Invalid outcome: {product_outcome}")

    ts = utc_stamp()
    ev_dir = os.path.join(evidence_root, test_id, stage, ts)
    os.makedirs(ev_dir, exist_ok=True)

    cmd_path = os.path.join(ev_dir, "command.txt")
    out_path = os.path.join(ev_dir, "output.log")
    with open(cmd_path, "w", encoding="utf-8") as f:
        f.write(command.rstrip() + "\n")
    with open(out_path, "w", encoding="utf-8") as f:
        f.write(output_text)

    extra_files = []
    if artifacts:
        for fname, content in artifacts.items():
            fpath = os.path.join(ev_dir, fname)
            if isinstance(content, (dict, list)):
                with open(fpath, "w", encoding="utf-8") as f:
                    json.dump(content, f, indent=2, sort_keys=True)
            else:
                with open(fpath, "w", encoding="utf-8") as f:
                    f.write(str(content))
            extra_files.append(fname)

    receipt = {
        "receipt_id": f"{test_id}-{stage}-{ts}",
        "test_or_job_id": test_id,
        "candidate_commit": candidate_commit,
        "candidate_tree": candidate_tree,
        "command": command,
        "cwd": cwd,
        "started_utc": started_utc,
        "ended_utc": ended_utc,
        "exit_code": exit_code,
        "product_outcome": product_outcome,
        "expected_outcome": expected_outcome,
        "output_sha256": sha256_text(output_text),
        "executor_family": executor_family,
        "code_author_family": code_author_family,
        "independent": independent,
        "label": "POC / NOT_CERTIFIED",
    }
    receipt_path = os.path.join(ev_dir, "receipt.json")
    with open(receipt_path, "w", encoding="utf-8") as f:
        json.dump(receipt, f, indent=2)

    files_to_sum = ["command.txt", "output.log", "receipt.json"] + sorted(extra_files)
    sums_lines = []
    for fname in files_to_sum:
        with open(os.path.join(ev_dir, fname), "rb") as f:
            sums_lines.append(f"{sha256_bytes(f.read())}  {fname}")
    with open(os.path.join(ev_dir, "SHA256SUMS"), "w", encoding="utf-8") as f:
        f.write("\n".join(sums_lines) + "\n")

    return ev_dir
