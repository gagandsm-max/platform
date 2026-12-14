"""Credentials enter through a private bind file, never OS argv/environment."""
import json
import os
from pathlib import Path
import sys
import tempfile
import time

from oracle import DEVICES, records


def main():
    device_id = os.environ["POC_DEVICE_ID"]
    device = DEVICES[device_id]
    if device.snmp == "none":
        while True:
            time.sleep(3600)  # ICMP is handled by this container's network namespace.
    credentials = json.loads(Path("/run/poc/credentials.json").read_text())
    with tempfile.TemporaryDirectory(prefix="poc-snmp-") as directory:
        root = Path(directory)
        data, cache = root / "data", root / "cache"
        data.mkdir()
        cache.mkdir()
        name = credentials["community"] if device.snmp == "v2c" else "lab"
        if not name.isalnum() or len(name) > 64:
            raise ValueError("invalid synthetic credential identifier")
        (data / (name + ".snmprec")).write_text(records(device_id))
        argv = ["snmpsim-command-responder", "--agent-udpv4-endpoint=0.0.0.0:161",
                "--data-dir=" + str(data), "--cache-dir=" + str(cache),
                "--variation-modules-dir=/opt/poc/variation", "--logging-method=null"]
        # Do not expose a default simulator USM user even on a v2-only device.
        argv += ["--v3-user=" + credentials["username"], "--v3-auth-proto=SHA",
                 "--v3-auth-key=" + credentials["auth_key"], "--v3-priv-proto=AES",
                 "--v3-priv-key=" + credentials["privacy_key"]]
        if device.snmp == "v3authPriv":
            argv += ["--v3-only"]
        from snmpsim.commands.responder import main as responder
        sys.argv = argv  # In-process only; /proc cmdline remains the Python entry point.
        return responder()


if __name__ == "__main__":
    raise SystemExit(main())
