"""Process-bound host-global runtime lock helper (CUR13-DEF-001 correction reference).

Stdlib only. Kernel flock is authoritative; JSON provenance is never a substitute.
Callers pass the lock path (production: platform-dev-runner.lock; fixtures: disposable file).
Does not invent a second exclusion mechanism or replace the lock inode.
"""

from __future__ import annotations

import fcntl
import json
import os
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping, Optional


class RuntimeBusy(Exception):
    """Lock held by another process; fail closed (Platform_13 §22.4)."""


class CustodyError(Exception):
    """Metadata/custody invariant violated."""


def _utc() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def _inode(path: Path) -> int:
    return path.stat().st_ino


def flock_held_by_others(lock_path: Path, self_pid: Optional[int] = None) -> bool:
    """True if /proc/locks shows an advisory flock on this inode from another pid."""
    inode = _inode(lock_path)
    self_pid = os.getpid() if self_pid is None else self_pid
    for line in Path("/proc/locks").read_text().splitlines():
        if str(inode) not in line:
            continue
        # format: id: FLOCK ADVISORY WRITE|READ pid dev:inode ...
        parts = line.split()
        if len(parts) < 6 or parts[1] != "FLOCK":
            continue
        try:
            pid = int(parts[4])
        except ValueError:
            continue
        if pid != self_pid:
            return True
    return False


def status(lock_path: Path | str) -> dict[str, Any]:
    """Report kernel custody + JSON; never claim FREE if flock is held."""
    path = Path(lock_path)
    if not path.exists():
        raise FileNotFoundError(path)
    inode = _inode(path)
    hits = [l for l in Path("/proc/locks").read_text().splitlines() if str(inode) in l and "FLOCK" in l]
    meta: Any = None
    meta_error = None
    try:
        meta = json.loads(path.read_text() or "{}")
    except json.JSONDecodeError as e:
        meta_error = str(e)
        # multi-line append journals: last JSON object attempt
        for line in reversed(path.read_text().splitlines()):
            line = line.strip()
            if not line:
                continue
            try:
                meta = json.loads(line)
                meta_error = None
                break
            except json.JSONDecodeError:
                continue
    kernel_free = len(hits) == 0
    json_free = False
    if isinstance(meta, dict):
        json_free = meta.get("status") == "FREE" or meta.get("event") == "RUNTIME_RELEASED"
    # CRITICAL: contradictory FREE metadata is BUSY if flock held
    if not kernel_free:
        custody = "BUSY"
    elif json_free or meta is None:
        custody = "FREE"
    else:
        custody = "FREE"  # kernel free; metadata may be stale HELD — kernel wins for availability
        if isinstance(meta, dict) and meta.get("status") == "HELD":
            custody = "FREE_KERNEL_STALE_HELD_METADATA"
    return {
        "path": str(path),
        "inode": inode,
        "kernel_free": kernel_free,
        "flock_hits": hits,
        "metadata": meta,
        "metadata_error": meta_error,
        "custody": custody,
        "available_for_acquire": kernel_free,
    }


@dataclass
class HeldLease:
    path: Path
    fd: int
    inode: int
    owner: Mapping[str, Any]
    acquired_utc: str

    def release(self, extra: Optional[Mapping[str, Any]] = None) -> dict[str, Any]:
        """Release flock then write FREE provenance. Verifies inode + no foreign flock."""
        if _inode(self.path) != self.inode:
            raise CustodyError("lock inode changed during hold; abort release metadata")
        rec = {
            "status": "FREE",
            "event": "RUNTIME_RELEASED",
            "utc": _utc(),
            "pid": os.getpid(),
            "inode": self.inode,
            "released_owner": dict(self.owner),
            "kernel_custody": "FREE",
        }
        if extra:
            rec.update(dict(extra))
        # Unlock first so custody is process-bound; then provenance.
        fcntl.flock(self.fd, fcntl.LOCK_UN)
        os.close(self.fd)
        self.fd = -1
        # Verify kernel free for this inode (no other holder)
        if flock_held_by_others(self.path):
            raise CustodyError("flock still held after unlock by another process")
        # Rewrite provenance in place (same inode); do not unlink/replace inode.
        fd = os.open(str(self.path), os.O_RDWR | os.O_TRUNC)
        try:
            if os.fstat(fd).st_ino != self.inode:
                raise CustodyError("inode changed on reopen")
            os.write(fd, (json.dumps(rec, indent=2) + "\n").encode())
            os.fsync(fd)
        finally:
            os.close(fd)
        if _inode(self.path) != self.inode:
            raise CustodyError("inode changed after provenance write")
        return rec


def acquire(lock_path: Path | str, owner: Mapping[str, Any]) -> HeldLease:
    """Acquire exclusive flock first; only then publish HELD metadata."""
    path = Path(lock_path)
    if not path.exists():
        # Fixtures may create; production lock file must already exist (Platform_13 stable path).
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}\n")
    inode_before = _inode(path)
    fd = os.open(str(path), os.O_RDWR)
    try:
        if os.fstat(fd).st_ino != inode_before:
            raise CustodyError("inode race on open")
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as e:
            os.close(fd)
            raise RuntimeBusy(f"runtime-busy: {e}") from e
        utc = _utc()
        rec = {
            "status": "HELD",
            "event": "RUNTIME_ACQUIRED",
            "utc": utc,
            "pid": os.getpid(),
            "inode": inode_before,
            "owner": dict(owner),
            "kernel_custody": "HELD",
        }
        # Provenance while holding flock — truncate-in-place, same inode.
        os.lseek(fd, 0, os.SEEK_SET)
        os.ftruncate(fd, 0)
        os.write(fd, (json.dumps(rec, indent=2) + "\n").encode())
        os.fsync(fd)
        if _inode(path) != inode_before:
            fcntl.flock(fd, fcntl.LOCK_UN)
            os.close(fd)
            raise CustodyError("inode changed after acquire provenance")
        return HeldLease(path=path, fd=fd, inode=inode_before, owner=dict(owner), acquired_utc=utc)
    except Exception:
        if fd >= 0:
            try:
                fcntl.flock(fd, fcntl.LOCK_UN)
            except Exception:
                pass
            try:
                os.close(fd)
            except Exception:
                pass
        raise


# --- Broken wrapper semantics (CUR-006/010) for failing-first regressions only ---


def broken_publish_free_without_release(lock_path: Path | str, held: HeldLease) -> dict[str, Any]:
    """CUR-006 anti-pattern: write FREE/RELEASED while keep-alive still holds flock."""
    path = Path(lock_path)
    rec = {
        "status": "FREE",
        "event": "RUNTIME_RELEASED",
        "utc": _utc(),
        "pid": held.owner.get("pid", os.getpid()),
        "note": "broken: metadata FREE while flock still held",
    }
    # Do NOT unlock held.fd — mimics incomplete keep-alive cleanup.
    path.write_text(json.dumps(rec, indent=2) + "\n")
    return rec


def broken_claim_held_without_flock(lock_path: Path | str, owner: Mapping[str, Any]) -> dict[str, Any]:
    """CUR-010 anti-pattern: write HELD JSON without acquiring flock."""
    path = Path(lock_path)
    rec = {
        "status": "HELD",
        "event": "RUNTIME_ACQUIRED",
        "utc": _utc(),
        "pid": os.getpid(),
        "owner": dict(owner),
    }
    path.write_text(json.dumps(rec, indent=2) + "\n")
    return rec


def broken_gate_on_json_free(lock_path: Path | str) -> bool:
    """CUR-008 anti-pattern: treat JSON FREE as availability."""
    raw = Path(lock_path).read_text()
    try:
        meta = json.loads(raw)
    except json.JSONDecodeError:
        return "RUNTIME_RELEASED" in raw or '"status": "FREE"' in raw
    return meta.get("status") == "FREE" or meta.get("event") == "RUNTIME_RELEASED"
