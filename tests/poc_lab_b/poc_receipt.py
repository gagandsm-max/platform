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
import re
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
REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWED_STAGES = {"DEV_TEST", "INTEG_TEST"}
ALLOWED_OUTCOMES = {"PASS", "FAIL", "BLOCKED", "NOT_RUN"}
MAX_HTTP_BODY = 2 * 1024 * 1024
MAX_EVIDENCE_BYTES = 2 * 1024 * 1024
PROTECTED_DEV_PORTS = frozenset({23000, 25432, 26379, 28123, 28443, 28445, 29000})
ALLOWED_CORE_ORIGINS = frozenset({
    ("https", "localhost", 38443),
    ("https", "127.0.0.1", 38443),
})
ALLOWED_UI_ORIGINS = frozenset({
    ("https", "localhost", 33000),
    ("https", "127.0.0.1", 33000),
})
ALLOWED_CLICKHOUSE_ORIGINS = frozenset({
    ("https", "localhost", 38123),
    ("https", "127.0.0.1", 38123),
    ("http", "localhost", 38123),
    ("http", "127.0.0.1", 38123),
})
MANDATORY_CASE_FILES = frozenset({
    "inner-command.json",
    "case-stdout.txt",
    "case-stderr.txt",
    "case-result.json",
})
RESERVED_BUNDLE_FILENAMES = MANDATORY_CASE_FILES | frozenset({
    "",
    ".",
    "..",
    "receipt.json",
    "command.json",
    "stdout.txt",
    "stderr.txt",
    "SHA256SUMS",
    "RESULT_SHA256SUMS",
})
BUILDER_B_AREAS = {"AVL", "ALR", "UI", "REC"}


def utc_now_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def utc_stamp_micros() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_text(text: str) -> str:
    return sha256_bytes(text.encode("utf-8"))


def _match_origin(url: str, allowed_origins: frozenset) -> bool:
    parsed = urllib.parse.urlsplit(url)
    try:
        port = parsed.port
    except ValueError:
        return False
    if port is None or port in PROTECTED_DEV_PORTS:
        return False
    return (
        (parsed.scheme, parsed.hostname, port) in allowed_origins
        and parsed.username is None
        and parsed.password is None
        and not parsed.fragment
    )


def is_allowed_core_url(url: str) -> bool:
    return _match_origin(url, ALLOWED_CORE_ORIGINS)


def is_allowed_ui_url(url: str) -> bool:
    return _match_origin(url, ALLOWED_UI_ORIGINS)


def is_allowed_clickhouse_url(url: str) -> bool:
    return _match_origin(url, ALLOWED_CLICKHOUSE_ORIGINS)


class _OriginBoundRedirectHandler(urllib.request.HTTPRedirectHandler):
    def __init__(self, validator) -> None:
        self._validator = validator

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not self._validator(newurl):
            raise RuntimeError("BLOCKED: redirect left admitted fixed lab origins")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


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


def require_admitted_session(session: Any) -> None:
    """Fail closed unless a real admitted guard session with a live lock inode is active."""
    backend = getattr(session, "backend", None)
    if backend is None or not getattr(backend, "approved", False):
        raise RuntimeError("BLOCKED: live execution requires an admitted guard session")
    lease = getattr(backend, "lease", None)
    if lease is None or getattr(lease, "fd", None) is None:
        raise RuntimeError("BLOCKED: admitted guard session lease is not live")
    held = os.fstat(lease.fd)
    current = lease.path.stat(follow_symlinks=False)
    if (held.st_dev, held.st_ino) != (current.st_dev, current.st_ino):
        raise RuntimeError("BLOCKED: guard lease inode changed")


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
    (`.act(...)`). Never reacquires the canonical flock here and never falls back
    to unguarded execution or fake kill-restart emulation.
    """
    require_admitted_session(session)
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
        raise RuntimeError(
            "BLOCKED: abrupt SIGKILL process-death action is not supported by admitted_session.act; "
            "POC-REC-03 cannot substitute graceful stop/start for SIGKILL"
        )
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


def _require_private_ca(ca_cert: Optional[str]) -> str:
    if not ca_cert:
        raise RuntimeError("BLOCKED: --ca-cert is required; unverified TLS (CERT_NONE) is prohibited")
    p = Path(ca_cert)
    info = p.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
        raise RuntimeError("BLOCKED: CA certificate must be a singly-linked regular file")
    return str(p)


class PocLabClients:
    """Strict CA-verified fixed-origin Core API, mTLS Sensor ingress, ClickHouse HTTP, and PG helper."""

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
        if not is_allowed_core_url(self.core_url):
            raise RuntimeError("BLOCKED: core_url must use fixed poc-lab HTTPS Core origin (https://localhost:38443)")
        if self.ch_url and not is_allowed_clickhouse_url(self.ch_url):
            raise RuntimeError("BLOCKED: ch_url must use fixed poc-lab ClickHouse origin (localhost:38123)")
        ca_path = _require_private_ca(ca_cert)

        self.pg_container = pg_container
        self.pg_user = pg_user
        self.pg_db = pg_db
        self.ch_user = ch_user
        self.ch_password = ch_password
        self.bearer_token = bearer_token
        self.compose_project = compose_project

        self._ssl_ctx = ssl.create_default_context(cafile=ca_path)
        self._ssl_ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        self._ssl_ctx.check_hostname = True
        self._ssl_ctx.verify_mode = ssl.CERT_REQUIRED

        self._mtls_ctx: Optional[ssl.SSLContext] = None
        if mtls_cert and mtls_key:
            ctx = ssl.create_default_context(cafile=ca_path)
            ctx.minimum_version = ssl.TLSVersion.TLSv1_2
            ctx.check_hostname = True
            ctx.verify_mode = ssl.CERT_REQUIRED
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
        if not path.startswith("/api/v1/"):
            raise RuntimeError("BLOCKED: Core request path must start with /api/v1/")
        url = f"{self.core_url}{path}"
        if not is_allowed_core_url(url):
            raise RuntimeError("BLOCKED: target URL left fixed poc-lab Core HTTPS origin")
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
        opener = urllib.request.build_opener(
            _OriginBoundRedirectHandler(is_allowed_core_url),
            urllib.request.HTTPSHandler(context=ctx),
        )
        try:
            with opener.open(req, timeout=15) as resp:
                raw_bytes = resp.read(MAX_HTTP_BODY + 1)
                if len(raw_bytes) > MAX_HTTP_BODY:
                    raise RuntimeError("BLOCKED: Core response exceeded bound")
                if not is_allowed_core_url(resp.url):
                    raise RuntimeError("BLOCKED: Core response URL left fixed poc-lab Core HTTPS origin")
                raw = raw_bytes.decode("utf-8", errors="replace")
                parsed = None
                try:
                    parsed = json.loads(raw) if raw.strip() else None
                except json.JSONDecodeError:
                    parsed = None
                return {"status": resp.status, "body": parsed, "raw": raw}
        except urllib.error.HTTPError as err:
            raw_bytes = err.read(MAX_HTTP_BODY + 1)
            if len(raw_bytes) > MAX_HTTP_BODY:
                raise RuntimeError("BLOCKED: Core error response exceeded bound") from None
            raw = raw_bytes.decode("utf-8", errors="replace")
            parsed = None
            try:
                parsed = json.loads(raw) if raw.strip() else None
            except json.JSONDecodeError:
                parsed = None
            return {"status": err.code, "body": parsed, "raw": raw}
        except (urllib.error.URLError, TimeoutError, OSError):
            raise RuntimeError("BLOCKED: Core transport failed (error details suppressed)") from None

    def clickhouse_query(self, sql: str) -> List[Dict[str, Any]]:
        if not self.ch_url or not is_allowed_clickhouse_url(self.ch_url):
            raise RuntimeError("BLOCKED: ClickHouse URL missing or outside fixed poc-lab ClickHouse origin")
        full_sql = sql.strip().rstrip(";") + " FORMAT JSONEachRow"
        url = f"{self.ch_url}/"
        headers = {
            "X-ClickHouse-User": self.ch_user,
            "X-ClickHouse-Key": self.ch_password,
        }
        req = urllib.request.Request(url, data=full_sql.encode("utf-8"), headers=headers, method="POST")
        handlers: List[Any] = [_OriginBoundRedirectHandler(is_allowed_clickhouse_url)]
        if urllib.parse.urlsplit(url).scheme == "https":
            handlers.append(urllib.request.HTTPSHandler(context=self._ssl_ctx))
        else:
            handlers.append(urllib.request.HTTPHandler())
        opener = urllib.request.build_opener(*handlers)
        try:
            with opener.open(req, timeout=15) as resp:
                if resp.status != 200:
                    raise RuntimeError(f"ClickHouse HTTP {resp.status}")
                raw_bytes = resp.read(MAX_HTTP_BODY + 1)
                if len(raw_bytes) > MAX_HTTP_BODY:
                    raise RuntimeError("BLOCKED: ClickHouse response exceeded bound")
                raw = raw_bytes.decode("utf-8")
        except urllib.error.HTTPError as err:
            raise RuntimeError(f"ClickHouse HTTP {err.code} (credentials/URL suppressed)") from None
        except (urllib.error.URLError, TimeoutError, OSError):
            raise RuntimeError("BLOCKED: ClickHouse transport failed (details suppressed)") from None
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


def _assert_safe_evidence_root(evidence_root: str) -> Path:
    root = Path(evidence_root).resolve()
    protected = (
        REPO_ROOT.resolve(),
        Path("/home/gagan/nms").resolve(),
        Path("/home/gagan/amrudai-evidence/runtime").resolve(),
    )
    for p in protected:
        if root == p or root.is_relative_to(p):
            raise ValueError(f"Evidence root {root} is inside protected/source path {p}")
    return root


def _write_exclusive(path: Path, data: bytes) -> None:
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(data)
    except BaseException:
        raise


def _read_bounded_regular(path: Path) -> bytes:
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > MAX_EVIDENCE_BYTES:
        raise ValueError(f"Evidence file is not bounded, singly-linked regular data: {path}")
    return path.read_bytes()


def write_provisional_case_result(
    evidence_root: str,
    test_id: str,
    stage: str,
    candidate_commit: str,
    candidate_tree: str,
    command_argv: List[str],
    cwd: str,
    started_utc: str,
    ended_utc: str,
    case_return_code: Optional[int],
    assertion_outcome: str,
    expected_outcome: str,
    stdout_bytes: bytes,
    stderr_bytes: bytes,
    reason: Optional[str] = None,
    guard_custody_completed: bool = False,
    dirty_checkout: bool = False,
    executor_family: str = "gemini",
    code_author_family: str = "gemini",
    artifacts: Optional[Dict[str, Any]] = None,
) -> str:
    """
    Write provisional case assertion bundle ONLY (receipt_status='NOT_FINALIZED').
    Final receipt.json is emitted exclusively by finalize_receipts() after the outer
    launcher exits and guard custody closes. Uses exclusive O_CREAT|O_EXCL to prevent overwrites.
    """
    if stage not in ALLOWED_STAGES:
        raise ValueError(f"Invalid stage for author-owned runner: {stage} (VERIFY requires independent executor)")
    if assertion_outcome not in ALLOWED_OUTCOMES:
        raise ValueError(f"Invalid outcome: {assertion_outcome}")
    if not isinstance(command_argv, list) or not command_argv or not all(isinstance(a, str) for a in command_argv):
        raise ValueError("command_argv must be a non-empty list of strings")
    if not re.fullmatch(r"[0-9a-f]{40}", candidate_commit) or not re.fullmatch(r"[0-9a-f]{40}", candidate_tree):
        raise ValueError("candidate_commit and candidate_tree must be 40-hex SHAs")

    root = _assert_safe_evidence_root(evidence_root)
    stamp = utc_stamp_micros()
    ev_dir = root / test_id / stage / stamp
    ev_dir.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    ev_dir.mkdir(mode=0o700, exist_ok=False)

    case_digest = sha256_bytes(stdout_bytes + stderr_bytes)
    case_result = {
        "result_id": f"{test_id}-{stage}-{stamp}",
        "test_or_job_id": test_id,
        "candidate_commit": candidate_commit,
        "candidate_tree": candidate_tree,
        "inner_command": command_argv,
        "cwd": cwd,
        "started_utc": started_utc,
        "ended_utc": ended_utc,
        "case_return_code": case_return_code,
        "assertion_outcome": assertion_outcome,
        "expected_outcome": expected_outcome,
        "case_output_sha256": case_digest,
        "executor_family": executor_family,
        "code_author_family": code_author_family,
        "independent": False,
        "stage": stage,
        "dirty_checkout": dirty_checkout,
        "reason": reason,
        "receipt_status": "NOT_FINALIZED",
        "guard_custody_completed": guard_custody_completed,
        "label": "POC / NOT_CERTIFIED",
    }

    files: Dict[str, bytes] = {
        "inner-command.json": (json.dumps(command_argv, indent=2) + "\n").encode("utf-8"),
        "case-stdout.txt": stdout_bytes,
        "case-stderr.txt": stderr_bytes,
        "case-result.json": (json.dumps(case_result, indent=2) + "\n").encode("utf-8"),
    }
    if artifacts:
        for fname, content in artifacts.items():
            if (
                not isinstance(fname, str)
                or "/" in fname
                or "\\" in fname
                or Path(fname).name != fname
                or fname in RESERVED_BUNDLE_FILENAMES
                or fname in files
            ):
                raise ValueError(f"Disallowed or reserved artifact filename: {fname}")
            if isinstance(content, (dict, list)):
                files[fname] = (json.dumps(content, indent=2, sort_keys=True) + "\n").encode("utf-8")
            else:
                files[fname] = str(content).encode("utf-8")

    for fname, data in files.items():
        _write_exclusive(ev_dir / fname, data)

    sums_lines = [f"{sha256_bytes(files[fname])}  {fname}" for fname in sorted(files)]
    _write_exclusive(ev_dir / "RESULT_SHA256SUMS", ("\n".join(sums_lines) + "\n").encode("utf-8"))
    return str(ev_dir)


def finalize_receipts(launcher_dir: str, result_root: str) -> List[Dict[str, Any]]:
    """
    Bind provisional case assertions to the ACTUAL outer launcher exit code, command argv,
    stdout/stderr bytes, source identity, and completed guard custody. Append-only.
    """
    launcher = Path(launcher_dir).resolve()
    root = _assert_safe_evidence_root(result_root)

    parent = json.loads(_read_bounded_regular(launcher / "receipt.json"))
    command = json.loads(_read_bounded_regular(launcher / "command.json"))
    out = _read_bounded_regular(launcher / "stdout.txt")
    err = _read_bounded_regular(launcher / "stderr.txt")
    digest = sha256_bytes(out + err)

    if (
        not isinstance(command, list)
        or not command
        or not all(isinstance(arg, str) for arg in command)
        or command != parent.get("command")
        or digest != parent.get("output_sha256")
        or type(parent.get("exit_code")) is not int
    ):
        raise ValueError("Launcher command/output/exit receipt is inconsistent")
    for key in ("candidate_commit", "candidate_tree"):
        if not isinstance(parent.get(key), str) or not re.fullmatch(r"[0-9a-f]{40}", parent[key]):
            raise ValueError("Launcher source identity is incomplete")

    payload = json.loads(out)
    results = payload.get("results")
    if not isinstance(results, list) or not results:
        raise ValueError("Launcher did not emit provisional case results")

    closed: List[Dict[str, Any]] = []
    seen = set()
    for row in results:
        path = Path(row["evidence"]).resolve()
        if not path.is_relative_to(root) or path == root:
            raise ValueError("Case result path leaves admitted evidence root")
        case = json.loads(_read_bounded_regular(path / "case-result.json"))
        case_id = case["test_or_job_id"]
        match = re.fullmatch(r"POC-(AVL|ALR|UI|REC)-([0-9]{2}[A-H]?)", case_id)
        if match is None or match.group(1) not in BUILDER_B_AREAS or case_id in seen:
            raise ValueError(f"Invalid or duplicate Builder B case identity: {case_id}")
        seen.add(case_id)
        if row.get("test_id") != case_id or path.parent.name != case["stage"] or path.parent.parent.name != case_id:
            raise ValueError("Case path/identity/stage mismatch")
        if case["stage"] not in ALLOWED_STAGES:
            raise ValueError("Author-owned finalizer cannot grant VERIFY")
        if case.get("independent") is not False:
            raise ValueError("Author-owned finalizer refuses independent=True claim")

        raw_manifest = _read_bounded_regular(path / "RESULT_SHA256SUMS").decode("utf-8").splitlines()
        if not raw_manifest:
            raise ValueError("Empty RESULT_SHA256SUMS manifest")
        manifest: Dict[str, str] = {}
        for line in raw_manifest:
            m = re.fullmatch(r"([0-9a-f]{64})  (.+)", line)
            if m is None:
                raise ValueError("Malformed line in RESULT_SHA256SUMS")
            expected_hash, name = m.group(1), m.group(2)
            if (
                "/" in name
                or "\\" in name
                or Path(name).name != name
                or name in ("", ".", "..", "SHA256SUMS", "RESULT_SHA256SUMS", "receipt.json", "command.json", "stdout.txt", "stderr.txt")
            ):
                raise ValueError(f"Disallowed filename in RESULT_SHA256SUMS: {name}")
            if name in manifest:
                raise ValueError(f"Duplicate filename in RESULT_SHA256SUMS: {name}")
            manifest[name] = expected_hash
        if not MANDATORY_CASE_FILES.issubset(manifest.keys()):
            raise ValueError("RESULT_SHA256SUMS missing mandatory provisional files")
        for name, expected_hash in manifest.items():
            if sha256_bytes(_read_bounded_regular(path / name)) != expected_hash:
                raise ValueError(f"Provisional case evidence digest mismatch for {name}")
        actual_bundle_files = {p.name for p in path.iterdir() if p.name != "RESULT_SHA256SUMS"}
        if actual_bundle_files != set(manifest.keys()):
            raise ValueError("Provisional case directory contents do not match RESULT_SHA256SUMS")
        if any(case[k] != parent[k] for k in ("candidate_commit", "candidate_tree")):
            raise ValueError("Launcher and case source identities differ")
        if sha256_bytes(_read_bounded_regular(path / "case-stdout.txt") + _read_bounded_regular(path / "case-stderr.txt")) != case["case_output_sha256"]:
            raise ValueError("Case assertion output digest mismatch")

        assertion = case["assertion_outcome"]
        reason = case.get("reason")
        if (
            assertion == "PASS"
            and type(case.get("case_return_code")) is int
            and case.get("case_return_code") == 0
            and parent["exit_code"] == 0
            and parent.get("source_unchanged") is True
            and case.get("guard_custody_completed") is True
            and not (case["stage"] == "INTEG_TEST" and case.get("dirty_checkout"))
        ):
            outcome = "PASS"
        elif assertion == "FAIL":
            outcome = "FAIL"
        else:
            outcome = "BLOCKED"
            if assertion == "PASS":
                reason = "assertions passed, but inner case exit, overall launcher exit, source check, or guard custody did not qualify"

        receipt = {
            "receipt_id": case["result_id"],
            "test_or_job_id": case_id,
            "candidate_commit": case["candidate_commit"],
            "candidate_tree": case["candidate_tree"],
            "command": command,
            "cwd": parent["cwd"],
            "started_utc": parent["started_utc"],
            "ended_utc": parent["ended_utc"],
            "case_started_utc": case["started_utc"],
            "case_ended_utc": case["ended_utc"],
            "exit_code": parent["exit_code"],
            "product_outcome": outcome,
            "expected_outcome": case["expected_outcome"],
            "output_sha256": digest,
            "executor_family": case["executor_family"],
            "code_author_family": case["code_author_family"],
            "independent": False,
            "stage": case["stage"],
            "dirty_checkout": case["dirty_checkout"],
            "reason": reason,
            "launcher_evidence": str(launcher),
            "label": "POC / NOT_CERTIFIED",
        }
        files_to_write = {
            "receipt.json": (json.dumps(receipt, indent=2) + "\n").encode("utf-8"),
            "command.json": (json.dumps(command, indent=2) + "\n").encode("utf-8"),
            "stdout.txt": out,
            "stderr.txt": err,
        }
        if any((path / fname).exists() for fname in files_to_write) or (path / "SHA256SUMS").exists():
            raise ValueError(f"Case has already been finalized: {path}")
        for fname, data in files_to_write.items():
            _write_exclusive(path / fname, data)
        sums = "".join(
            f"{sha256_bytes(_read_bounded_regular(p))}  {p.name}\n"
            for p in sorted(path.iterdir())
            if p.is_file() and p.name != "SHA256SUMS"
        )
        _write_exclusive(path / "SHA256SUMS", sums.encode("utf-8"))
        closed.append({"test_id": case_id, "product_outcome": outcome, "evidence": str(path)})
    return closed
