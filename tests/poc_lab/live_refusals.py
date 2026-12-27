#!/usr/bin/env python3
"""Read-only live negative controls. Never acquire the runtime lock or mutate Docker."""
import argparse
import json
from pathlib import Path
import subprocess
import sys

from guard import LOCK, PROJECT, Refused, validate_inventory
from runtime import Docker, foreign_digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--run", required=True)
    args = parser.parse_args()
    config = json.loads(args.config.read_text())
    backend = Docker()
    before = backend.inventory()
    digest = foreign_digest(before, args.run, config)
    lock_stat = LOCK.stat()
    result = subprocess.run([sys.executable, str(Path(__file__).with_name("runtime.py")),
                             "--project", "amrudai-dev-20261201-lr02", "--run", args.run,
                             "--config", "/nonexistent-config-must-not-be-opened", "--private-root", "/none",
                             "--candidate", "0" * 40, "--dry-run"], capture_output=True)
    if result.returncode != 2 or b"project must be exactly poc-lab" not in result.stdout:
        raise RuntimeError("wrong-project negative did not refuse for the expected reason")
    unlabelled = next((r for r in before if not r["labels"]), None)
    if unlabelled is None:
        raise RuntimeError("no live unlabelled resource: control NOT_RUN")
    try:
        validate_inventory(PROJECT, args.run, [unlabelled])
    except Refused as exc:
        if "unlabelled or foreign" not in str(exc):
            raise
    else:
        raise RuntimeError("live unlabelled resource was admitted")
    after_digest = foreign_digest(backend.inventory(), args.run, config)
    after_lock = LOCK.stat()
    if digest != after_digest:
        raise RuntimeError("foreign resource inventory changed during read-only controls")
    if (lock_stat.st_ino, lock_stat.st_size, lock_stat.st_mtime_ns) != (
            after_lock.st_ino, after_lock.st_size, after_lock.st_mtime_ns):
        raise RuntimeError("canonical lock metadata changed during read-only controls")
    print(json.dumps({"wrong_project_exit": result.returncode, "unlabelled_resource_refused": True,
                      "unlabelled_kind": unlabelled["kind"], "unlabelled_id": unlabelled["id"],
                      "foreign_before_sha256": digest, "foreign_after_sha256": after_digest,
                      "runtime_mutations": 0, "lock_untouched": True}, sort_keys=True))


if __name__ == "__main__":
    main()
