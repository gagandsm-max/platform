"""Offline known-secret scan only. CLEAN never means a workbook PASS.

Capture completeness/provenance and actual credential use require separate live
controls. No Docker, network, product mutation, receipt or authority acquisition.
"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import stat
from urllib.parse import quote

ROLES = {"api", "ui", "logs", "core-spool", "sensor-spool"}
MAX_FILE_BYTES = 20 * 1024 * 1024
MAX_TOTAL_BYTES = 64 * 1024 * 1024
MAX_ARTIFACTS = 256
MAX_SECRET_BYTES = 4096


def incomplete():
    return {"scan_status": "INCOMPLETE", "reason": "required private input or capture invalid"}


def contained_file(root, name):
    if not isinstance(name, str) or not name or "\\" in name:
        raise ValueError()
    relative = Path(name)
    if relative.is_absolute() or any(part in ("..", ".") for part in relative.parts):
        raise ValueError()
    path = root
    for part in relative.parts:
        path = path / part
        if path.is_symlink():
            raise ValueError()
    if not path.is_relative_to(root) or not path.is_file():
        raise ValueError()
    info = path.stat()
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > MAX_FILE_BYTES:
        raise ValueError()
    return path, info.st_size


def patterns(secrets):
    if not isinstance(secrets, list) or not 1 <= len(secrets) <= 64:
        raise ValueError()
    result = set()
    for secret in secrets:
        if not isinstance(secret, str) or not 1 <= len(secret.encode("utf-8")) <= MAX_SECRET_BYTES:
            raise ValueError()
        raw = secret.encode("utf-8")
        result.update((raw, quote(secret, safe="").encode(), base64.b64encode(raw),
                       json.dumps(secret)[1:-1].encode(), json.dumps(secret, ensure_ascii=False)[1:-1].encode()))
    return result


def scan(root, manifest, secrets):
    """Returns only counts/status; never values, paths, snippets or secret hashes."""
    try:
        root = Path(root)
        if root.is_symlink() or not root.is_dir():
            return incomplete()
        root = root.resolve(strict=True)
        needles = patterns(secrets)
        if not isinstance(manifest, list) or not 1 <= len(manifest) <= MAX_ARTIFACTS:
            return incomplete()
        roles, paths, checked, total, hit_files = set(), set(), 0, 0, 0
        for entry in manifest:
            if not isinstance(entry, dict) or set(entry) != {"role", "path", "sha256"}:
                return incomplete()
            role, name, expected = entry["role"], entry["path"], entry["sha256"]
            if role not in ROLES or not isinstance(expected, str) or not re.fullmatch("[0-9a-f]{64}", expected):
                return incomplete()
            path, size = contained_file(root, name)
            if path in paths or size == 0 or total + size > MAX_TOTAL_BYTES:
                return incomplete()
            paths.add(path)
            roles.add(role)
            total += size
            # Captures must be copied to a read-only isolated mount by the caller.
            # Reject size drift too; content digest binds the bytes actually scanned.
            with path.open("rb") as source:
                data = source.read(MAX_FILE_BYTES + 1)
            if len(data) != size or hashlib.sha256(data).hexdigest() != expected:
                return incomplete()
            hit_files += int(any(needle in data for needle in needles))
            checked += 1
        if roles != ROLES:
            return incomplete()
        return {"scan_status": "LEAK_DETECTED" if hit_files else "CLEAN",
                "artifacts_checked": checked, "bytes_checked": total, "artifacts_with_hits": hit_files}
    except (OSError, ValueError, TypeError, OverflowError, UnicodeError):
        return incomplete()


def main():
    parser = argparse.ArgumentParser(description="Offline private captures: no workbook acceptance")
    parser.add_argument("--corpus-root", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--secrets-file", type=Path, required=True)
    args = parser.parse_args()
    try:
        info = args.secrets_file.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o600 or info.st_nlink != 1:
            raise ValueError()
        if info.st_size > 1024 * 1024 or args.manifest.stat().st_size > 1024 * 1024 or args.manifest.is_symlink():
            raise ValueError()
        secrets = json.loads(args.secrets_file.read_bytes())
        manifest = json.loads(args.manifest.read_bytes())
        result = scan(args.corpus_root, manifest, secrets)
    except (OSError, ValueError, TypeError, UnicodeError):
        result = incomplete()
    print(json.dumps(result, sort_keys=True))
    return {"CLEAN": 0, "LEAK_DETECTED": 1, "INCOMPLETE": 2}[result["scan_status"]]


if __name__ == "__main__":
    raise SystemExit(main())
