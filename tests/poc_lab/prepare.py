#!/usr/bin/env python3
"""Render an isolated configuration; never build, pull, start or stop Docker.

Output contains generated secrets and must remain outside Git/evidence. Use the
result as a standalone Compose file, NEVER merge it back with compose.yaml.
"""
import argparse
import json
import os
from pathlib import Path
import secrets
import subprocess

from guard import PROJECT, OWNER, RUN, require_run, validate_config

BASELINE = "85441a2029d3bd80bcd41c6f02151e1c74df629f"
PORT_ENV = {
    "PLATFORM_POSTGRES_HOST_PORT": 35432,
    "PLATFORM_CLICKHOUSE_HTTP_HOST_PORT": 38123,
    "PLATFORM_CLICKHOUSE_NATIVE_HOST_PORT": 39000,
    "PLATFORM_VALKEY_HOST_PORT": 36379,
    "PLATFORM_CORE_HOST_PORT": 38443,
    "PLATFORM_UI_HOST_PORT": 33000,
}
SECRET_ENV = ("POSTGRES_PASSWORD", "CLICKHOUSE_PASSWORD", "VALKEY_PASSWORD",
              "PLATFORM_DEV_KEYSTORE_PASS", "PLATFORM_DEV_TRUSTSTORE_PASS")


def transform(config, run, private_root, repo, values):
    prefix = PROJECT + "-" + run + "-"
    config["name"] = PROJECT
    labels = {OWNER: PROJECT, RUN: run}
    for kind in ("volumes", "networks"):
        for key, resource in config.get(kind, {}).items():
            resource["name"] = prefix + key.replace("_", "-")
            resource["labels"] = {**resource.get("labels", {}), **labels}
    for name, service in config["services"].items():
        service["container_name"] = prefix + name
        service["labels"] = {**service.get("labels", {}), **labels}
        if "build" in service:
            service["image"] = prefix + service["image"]
        for mount in service.get("volumes", []):
            if mount.get("type") == "bind":
                source = Path(mount["source"]).resolve()
                cert_root = repo / "deploy/docker/certs"
                if source.is_relative_to(cert_root):
                    mount["source"] = str(private_root / "certs" / source.relative_to(cert_root))
        if name in ("core", "core-standby"):
            service.setdefault("environment", {}).update({
                "CORE_KEYSTORE_PASSWORD": values["PLATFORM_DEV_KEYSTORE_PASS"],
                "CORE_TRUSTSTORE_PASSWORD": values["PLATFORM_DEV_TRUSTSTORE_PASS"],
            })
        if name == "valkey":
            service.setdefault("environment", {})["VALKEY_PASSWORD"] = values["VALKEY_PASSWORD"]
    validate_config(PROJECT, run, config, private_root, repo)
    return config


def private_write(path, text):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w") as stream:
        stream.write(text)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", required=True)
    parser.add_argument("--private-root", type=Path, required=True)
    args = parser.parse_args()
    require_run(args.run)
    repo = Path(__file__).resolve().parents[2]
    root = args.private_root.resolve()
    if root == repo or root.is_relative_to(repo):
        parser.error("private-root must be outside checkout")
    root.mkdir(mode=0o700, parents=False, exist_ok=False)
    values = {key: secrets.token_hex(24) for key in SECRET_ENV}
    values.update({key: str(value) for key, value in PORT_ENV.items()})
    values["PLATFORM_DEV_CERT_DIR"] = str(root / "certs")
    private_write(root / "lab.env", "".join(f"{k}={v}\n" for k, v in sorted(values.items())))
    # A minimal inherited environment prevents shell/.env values from taking
    # precedence over this run's generated credentials and port allocation.
    env = {key: os.environ[key] for key in ("PATH", "HOME") if key in os.environ}
    result = subprocess.run(["docker", "compose", "--env-file", str(root / "lab.env"),
                             "-p", PROJECT, "--profile", "dev", "-f", str(repo / "compose.yaml"),
                             "config", "--format", "json"],
                            cwd=repo, env=env, capture_output=True)
    if result.returncode:
        # Do not print raw Compose errors; future versions may echo secret data.
        raise SystemExit("Compose rendering failed; no runtime action attempted")
    config = transform(json.loads(result.stdout), args.run, root, repo, values)
    private_write(root / "compose.poc-lab.json", json.dumps(config, indent=2) + "\n")
    private_write(root / "source.json", json.dumps({
        "baseline": BASELINE,
        "checkout_head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip(),
        "run": args.run, "runtime_started": False,
    }, indent=2) + "\n")
    print("Prepared private configuration; Stage B NOT authorised; nothing started.")


if __name__ == "__main__":
    main()
