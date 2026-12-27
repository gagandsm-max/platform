"""Credentials enter through a private bind file, never OS argv/environment."""
import json
import os
from pathlib import Path
import sys
import tempfile
import time
from dataclasses import replace
import re

from oracle import DEVICES, records


def main():
    device_id = os.environ["POC_DEVICE_ID"]
    device = DEVICES[device_id]
    if device.snmp == "none":
        while True:
            time.sleep(3600)  # ICMP is handled by this container's network namespace.
    changes = {}
    if "POC_RATE_OCTETS_PER_SECOND" in os.environ:
        rate = int(os.environ["POC_RATE_OCTETS_PER_SECOND"])
        if not 0 <= rate <= device.speed // 8:
            raise ValueError("synthetic rate outside link capacity")
        changes["octets_per_second"] = rate
    if "POC_INTERFACE_COUNT" in os.environ:
        count = int(os.environ["POC_INTERFACE_COUNT"])
        if not 1 <= count <= 256:
            raise ValueError("synthetic interface count outside bound")
        changes["interfaces"] = count
    if "POC_SYS_NAME" in os.environ:
        name = os.environ["POC_SYS_NAME"]
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}", name):
            raise ValueError("invalid synthetic sysName")
        changes["name"] = name
    if changes:
        DEVICES[device_id] = device = replace(device, **changes)
    credentials = json.loads(Path(os.environ.get("POC_CREDENTIALS_FILE", "/run/poc/credentials.json")).read_text())
    with tempfile.TemporaryDirectory(prefix="poc-snmp-") as directory:
        root = Path(directory)
        data, cache = root / "data", root / "cache"
        data.mkdir()
        cache.mkdir()
        name = credentials["community"] if device.snmp == "v2c" else "lab"
        if not name.isalnum() or len(name) > 64:
            raise ValueError("invalid synthetic credential identifier")
        (data / (name + ".snmprec")).write_text(records(device_id))
        port = int(os.environ.get("POC_SNMP_PORT", "161"))
        if not 1 <= port <= 65535:
            raise ValueError("invalid SNMP port")
        variation_dir = Path(os.environ.get("POC_VARIATION_DIR", "/opt/poc/variation"))
        if not variation_dir.is_dir():
            raise ValueError("synthetic variation module directory is missing")
        argv = ["snmpsim-command-responder", "--agent-udpv4-endpoint=0.0.0.0:" + str(port),
                "--data-dir=" + str(data), "--cache-dir=" + str(cache),
                "--variation-modules-dir=" + str(variation_dir), "--logging-method=null"]
        # Do not expose a default simulator USM user even on a v2-only device.
        argv += ["--v3-user=" + credentials["username"], "--v3-auth-proto=SHA256",
                 "--v3-auth-key=" + credentials["auth_key"], "--v3-priv-proto=AES128",
                 "--v3-priv-key=" + credentials["privacy_key"]]
        if device.snmp == "v3authPriv":
            argv += ["--v3-only"]
        from snmpsim.commands.responder import main as responder
        sys.argv = argv  # In-process only; /proc cmdline remains the Python entry point.
        return responder()


if __name__ == "__main__":
    raise SystemExit(main())
