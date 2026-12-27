#!/usr/bin/env python3
"""Capture local Stage A utility checks; never issue a product-test PASS."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys


def utc():
    return datetime.now(timezone.utc).isoformat()


def record(root, test_id, command, cwd, blocked_reason=None):
    repo = Path(__file__).resolve().parents[2]
    root = root.resolve()
    if root == repo or root.is_relative_to(repo):
        raise ValueError("evidence must remain outside public checkout")
    if test_id != "POC-LAB-TOOLS" and blocked_reason is None:
        raise ValueError("product adapters not implemented; a utility exit cannot be a product PASS")
    timestamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    destination = root / test_id / "DEV_TEST" / timestamp
    destination.mkdir(mode=0o700, parents=True, exist_ok=False)
    start = utc()
    if blocked_reason is None:
        result = subprocess.run(command, cwd=cwd, capture_output=True)
        stdout, stderr, exit_code = result.stdout, result.stderr, result.returncode
        outcome = "PASS" if exit_code == 0 else "FAIL"
    else:
        stdout, stderr, exit_code, outcome = b"", blocked_reason.encode() + b"\n", None, "BLOCKED"
    end = utc()
    git = lambda *args: subprocess.check_output(["git", *args], cwd=repo, text=True).strip()
    head = git("rev-parse", "HEAD")
    dirty = git("status", "--porcelain")
    receipt = {
        "receipt_id": test_id + "-" + timestamp, "test_or_job_id": test_id,
        "candidate_commit": head, "candidate_tree": git("rev-parse", "HEAD^{tree}"),
        "command": command, "cwd": str(cwd), "started_utc": start, "ended_utc": end,
        "exit_code": exit_code, "product_outcome": outcome,
        "expected_outcome": "utility assertions pass; no POC parent test acceptance" if test_id == "POC-LAB-TOOLS" else "full workbook predicates and controls; not executed",
        "output_sha256": hashlib.sha256(stdout + stderr).hexdigest(),
        "executor_family": "codex", "code_author_family": "codex" if test_id == "POC-LAB-TOOLS" else "unestablished",
        "independent": False, "stage": "DEV_TEST", "dirty_checkout": bool(dirty),
        "scope": "utility" if test_id == "POC-LAB-TOOLS" else "product",
        "reason": blocked_reason,
    }
    (destination / "stdout.txt").write_bytes(stdout)
    (destination / "stderr.txt").write_bytes(stderr)
    (destination / "command.json").write_text(json.dumps(command) + "\n")
    (destination / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
    # Preserve the actual tool sources when checking uncommitted Stage A work.
    source_hashes = {}
    for path in sorted(Path(__file__).parent.rglob("*")):
        if path.is_file() and "__pycache__" not in path.parts and ".runtime" not in path.parts:
            source_hashes[str(path.relative_to(repo))] = hashlib.sha256(path.read_bytes()).hexdigest()
    (destination / "source-digests.json").write_text(json.dumps(source_hashes, indent=2) + "\n")
    (destination / "SHA256SUMS").write_text("".join(
        hashlib.sha256(path.read_bytes()).hexdigest() + "  " + path.name + "\n"
        for path in sorted(destination.iterdir()) if path.is_file()))
    print(destination)
    return 0 if outcome in ("PASS", "BLOCKED") else exit_code


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--evidence-root", type=Path, required=True)
    parser.add_argument("--test-id", default="POC-LAB-TOOLS")
    parser.add_argument("--blocked-reason")
    args = parser.parse_args()
    from packet import AREAS
    allowed = {f"POC-{area}-{i:02}" for area, count in AREAS.items() for i in range(1, count + 1)}
    if args.test_id != "POC-LAB-TOOLS" and args.test_id not in allowed:
        parser.error("unknown test ID")
    return record(args.evidence_root, args.test_id,
                  [sys.executable, "-m", "unittest", "-v", "test_tools"] if args.test_id == "POC-LAB-TOOLS" else [],
                  Path(__file__).resolve().parent, args.blocked_reason)


if __name__ == "__main__":
    raise SystemExit(main())
