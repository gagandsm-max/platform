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
import ipaddress

from guard import PROJECT, OWNER, RUN, require_run, validate_config
from oracle import DEVICES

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
                    if name == "sensor-net-02":
                        mount["source"] = mount["source"].replace("/readers/sensor-net/", "/readers/sensor-net-02/")
            if mount.get("type") == "volume" and mount.get("target") == "/var/lib/platform/sensor/spool":
                key = "poc_spool_" + name.replace("-", "_")
                config["volumes"][key] = {"name": prefix + "spool-" + name, "labels": labels.copy()}
                mount["source"] = key
        if name in ("core", "core-standby"):
            service.setdefault("environment", {}).update({
                "CORE_KEYSTORE_PASSWORD": values["PLATFORM_DEV_KEYSTORE_PASS"],
                "CORE_TRUSTSTORE_PASSWORD": values["PLATFORM_DEV_TRUSTSTORE_PASS"],
            })
        if name == "valkey":
            service.setdefault("environment", {})["VALKEY_PASSWORD"] = values["VALKEY_PASSWORD"]
            service["healthcheck"]["test"] = ["CMD-SHELL", 'valkey-cli -a "$$VALKEY_PASSWORD" ping | grep PONG || exit 1']
        if name == "sensor-net-02":
            # Include the secondary identity in the guarded dev session. It uses
            # its own cert/key and spool; enrollment is a separate prerequisite.
            service["profiles"] = ["dev"]
    validate_config(PROJECT, run, config, private_root, repo)
    return config


def private_write(path, text):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w") as stream:
        stream.write(text)


def add_simulators(config, run, root, repo, subnet):
    network = ipaddress.ip_network(subnet)
    if network.version != 4 or network.prefixlen != 24 or not any(network.subnet_of(
            ipaddress.ip_network(cidr)) for cidr in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")):
        raise ValueError("simulator subnet must be an RFC1918 IPv4 /24")
    network_key = "platform_net"
    config["networks"][network_key]["ipam"] = {"config": [{"subnet": str(network)}]}
    labels = {OWNER: PROJECT, RUN: run}
    prefix = PROJECT + "-" + run + "-"
    inventory = []
    for index, (device_id, device) in enumerate(DEVICES.items(), 1):
        private = root / device_id
        private.mkdir(mode=0o700)
        credentials = {"community": secrets.token_hex(12), "username": "poc" + secrets.token_hex(8),
                       "auth_key": secrets.token_hex(24), "privacy_key": secrets.token_hex(24),
                       "context_name": "lab"}
        private_write(private / "credentials.json", json.dumps(credentials))
        address = str(network.network_address + 100 + index)
        config["services"][device_id.lower()] = {
            "image": prefix + "simulator:snmpsim-1.2.1",
            "build": {"context": str(repo / "tests/poc_lab"), "dockerfile": "simulator/Dockerfile"},
            "container_name": prefix + device_id.lower(), "labels": labels.copy(),
            "user": f"{os.getuid()}:{os.getgid()}", "read_only": True,
            "cap_drop": ["ALL"], "security_opt": ["no-new-privileges:true"],
            "environment": {"POC_DEVICE_ID": device_id},
            "tmpfs": ["/tmp:rw,nosuid,nodev,size=32m,mode=1777"],
            "sysctls": {"net.ipv4.ip_unprivileged_port_start": "0",
                        "net.ipv4.icmp_echo_ignore_all": "0" if device.icmp else "1"},
            "volumes": [{"type": "bind", "source": str(private), "target": "/run/poc", "read_only": True}],
            "networks": {network_key: {"ipv4_address": address}},
            "cpus": 0.1, "mem_limit": "96m", "pids_limit": 64,
            "logging": {"driver": "json-file", "options": {"max-size": "1m", "max-file": "2"}},
        }
        inventory.append({"device_id": device_id, "address": address, "snmp": device.snmp,
                          "sys_name": device.name, "icmp_responds": device.icmp})
    private_write(root / "devices.json", json.dumps(inventory, indent=2))
    return config


def add_pki_projection(config, run, root, repo):
    prefix = PROJECT + "-" + run + "-"
    config["services"]["pki-permissions"] = {
        "image": "python@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1", "container_name": prefix + "pki-permissions",
        "labels": {OWNER: PROJECT, RUN: run}, "profiles": ["dev"], "user": "0:0", "read_only": True,
        "environment": {"POC_LAB_RUN": run, "PYTHONDONTWRITEBYTECODE": "1"},
        "security_opt": ["no-new-privileges:true"],
        "cap_drop": ["AUDIT_WRITE", "FSETID", "KILL", "MKNOD", "NET_BIND_SERVICE", "NET_RAW",
                     "SETFCAP", "SETGID", "SETPCAP", "SETUID", "SYS_CHROOT"],
        "command": ["python", "/opt/poc/projection_permissions.py"],
        "volumes": [
            {"type": "bind", "source": str(root / "certs/readers"), "target": "/run/poc/readers"},
            {"type": "bind", "source": str(repo / "tests/poc_lab/projection_permissions.py"),
             "target": "/opt/poc/projection_permissions.py", "read_only": True}],
        "networks": {"platform_net": {}}, "cpus": 0.1, "mem_limit": "64m", "pids_limit": 32,
        "logging": {"driver": "json-file", "options": {"max-size": "1m", "max-file": "2"}},
    }
    for name in ("core", "sensor-net", "sensor-infra", "sensor-net-02", "ui"):
        if name in config["services"]:
            config["services"][name].setdefault("depends_on", {})["pki-permissions"] = {
                "condition": "service_completed_successfully"}
    config["services"]["core"]["volumes"].append({
        "type": "bind", "source": str(root / "certs/readers/core/sensor-net-02.crt"),
        "target": "/certs/sensor-net-02.crt", "read_only": True})
    return config


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", required=True)
    parser.add_argument("--private-root", type=Path, required=True)
    parser.add_argument("--product-root", type=Path)
    parser.add_argument("--harness-root", type=Path)
    parser.add_argument("--identity", action="store_true", help="prepare existing Keycloak overlay with private synthetic identity fixtures")
    parser.add_argument("--subnet", default="172.30.145.0/24")
    args = parser.parse_args()
    require_run(args.run)
    executing_harness = Path(__file__).resolve().parents[2]
    repo = args.product_root.resolve() if args.product_root is not None else executing_harness
    harness = args.harness_root.resolve() if args.harness_root is not None else executing_harness
    if harness != executing_harness:
        parser.error("harness-root must identify the executing reviewed harness")
    root = args.private_root.resolve()
    if root == repo or root.is_relative_to(repo) or root == harness or root.is_relative_to(harness):
        parser.error("private-root must be outside checkout")
    root.mkdir(mode=0o700, parents=False, exist_ok=False)
    values = {key: secrets.token_hex(24) for key in SECRET_ENV}
    values.update({key: str(value) for key, value in PORT_ENV.items()})
    values["PLATFORM_DEV_CERT_DIR"] = str(root / "certs")
    if args.identity:
        from identity import ISSUER
        values.update({key: secrets.token_hex(24) for key in
                       ("KEYCLOAK_POSTGRES_PASSWORD", "KEYCLOAK_ADMIN_PASSWORD", "PLATFORM_BROWSER_OIDC_CLIENT_SECRET")})
        values.update(PLATFORM_KEYCLOAK_POSTGRES_HOST_PORT="35433", PLATFORM_KEYCLOAK_HTTPS_HOST_PORT="38445",
                      PLATFORM_OIDC_ISSUER_URI=ISSUER, PLATFORM_OIDC_PROVIDER_INSTANCE_ID="platform-keycloak-synthetic")
    private_write(root / "lab.env", "".join(f"{k}={v}\n" for k, v in sorted(values.items())))
    # A minimal inherited environment prevents shell/.env values from taking
    # precedence over this run's generated credentials and port allocation.
    env = {key: os.environ[key] for key in ("PATH", "HOME") if key in os.environ}
    command = ["docker", "compose", "--env-file", str(root / "lab.env"),
                             "-p", PROJECT, "--profile", "dev", "--profile", "scale", "-f", str(repo / "compose.yaml"),
                             "config", "--format", "json"]
    if args.identity:
        command[-3:-3] = ["--profile", "identity", "-f", str(repo / "compose.keycloak.yaml")]
    result = subprocess.run(command, cwd=repo, env=env, capture_output=True)
    if result.returncode:
        # Do not print raw Compose errors; future versions may echo secret data.
        raise SystemExit("Compose rendering failed; no runtime action attempted")
    config = transform(json.loads(result.stdout), args.run, root, repo, values)
    config = add_simulators(config, args.run, root, harness, args.subnet)
    config = add_pki_projection(config, args.run, root, harness)
    if args.identity:
        from identity import prepare_identity
        config = prepare_identity(config, args.run, root, repo, values)
    validate_config(PROJECT, args.run, config, root, repo, harness_root=harness)
    private_write(root / "compose.poc-lab.json", json.dumps(config, indent=2) + "\n")
    private_write(root / "source.json", json.dumps({
        "baseline": BASELINE,
        "checkout_head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip(),
        "harness_head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=harness, text=True).strip(),
        "run": args.run, "runtime_started": False,
    }, indent=2) + "\n")
    print("Prepared private configuration; Stage B NOT authorised; nothing started.")


if __name__ == "__main__":
    main()
