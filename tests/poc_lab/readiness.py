#!/usr/bin/env python3
"""Exact-state POC readiness oracle for `docker compose ps --all --format json`."""
import argparse
import json
import sys

REQUIRED = ("postgres", "clickhouse", "kafka", "valkey", "core", "ui", "sensor-net")
ONESHOT = ("clickhouse-migrate",)


def check(raw, command_exit):
    if command_exit != 0:
        raise ValueError("compose ps failed")
    if not raw.strip():
        raise ValueError("empty compose ps output")
    # Compose versions emit either an array or one JSON object per line.
    try:
        rows = json.loads(raw)
    except json.JSONDecodeError:
        rows = [json.loads(line) for line in raw.splitlines() if line.strip()]
    if isinstance(rows, dict):
        rows = [rows]
    if not isinstance(rows, list):
        raise ValueError("invalid compose ps schema")
    by_service = {}
    for row in rows:
        if not isinstance(row, dict):
            raise ValueError("invalid container row")
        service = row.get("Service")
        if service in by_service:
            raise ValueError("duplicate service container")
        by_service[service] = row
    for service in REQUIRED:
        row = by_service.get(service)
        if row is None or row.get("State") != "running" or row.get("Health") != "healthy":
            raise ValueError("not ready: " + service)
    for service in ONESHOT:
        row = by_service.get(service)
        if row is None or row.get("State") != "exited" or row.get("ExitCode") != 0:
            raise ValueError("migration not successfully completed: " + service)
    return len(REQUIRED)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ps-exit", type=int, required=True)
    args = parser.parse_args()
    try:
        print(json.dumps({"ready_services": check(sys.stdin.read(), args.ps_exit)}))
    except (ValueError, TypeError) as exc:
        print("NOT_READY: " + str(exc), file=sys.stderr)
        raise SystemExit(1)
