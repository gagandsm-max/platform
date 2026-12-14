"""One-shot lab-only reader ownership projection, run inside labelled Compose."""
import json
import os
from pathlib import Path

FILES = {
    "core": {"ca.crt", "java.opts", "core-keystore.p12", "core-truststore.p12", "sensor-net.crt", "sensor-infra.crt", "sensor-net-02.crt", "credential-store.key"},
    "ui": {"ca.crt", "platform-dev.crt", "platform-dev.key"},
    "sensor-net": {"ca.crt", "sensor-net.crt", "sensor-net.key"},
    "sensor-infra": {"ca.crt", "sensor-infra.crt", "sensor-infra.key"},
    "sensor-net-02": {"ca.crt", "sensor-net.crt", "sensor-net.key"},
}


def plan(root, run):
    if root.is_symlink() or not root.is_dir():
        raise ValueError("invalid private reader root")
    marker = root / ".poc-owner.json"
    if marker.is_symlink() or json.loads(marker.read_text()) != {"project": "poc-lab", "run": run}:
        raise ValueError("reader ownership marker mismatch")
    if {p.name for p in root.iterdir()} != set(FILES) | {".poc-owner.json"}:
        raise ValueError("unexpected reader directory entry")
    paths = []
    for role, names in FILES.items():
        directory = root / role
        if directory.is_symlink() or not directory.is_dir() or {p.name for p in directory.iterdir()} != names:
            raise ValueError("unexpected reader projection")
        for name in sorted(names):
            path = directory / name
            if path.is_symlink() or not path.is_file() or path.stat().st_nlink != 1:
                raise ValueError("projection must be a singly-linked regular file")
            paths.append((role, path))
    return paths


def main():
    root = Path("/run/poc/readers")
    paths = plan(root, os.environ["POC_LAB_RUN"])
    # All paths were validated before the first metadata change. Only Core/Sensor
    # readers map to Alpine platform 100:101; UI/canonical CA keys stay host-owned.
    for role, path in paths:
        if role != "ui":
            os.chown(path, 100, 101)
            os.chmod(path, 0o644 if path.suffix == ".crt" else 0o600)
    for role in FILES:
        if role != "ui":
            os.chown(root / role, 100, 101)
            os.chmod(root / role, 0o700)
    print("Lab reader projections prepared; no canonical CA/private-key source changed.")


if __name__ == "__main__":
    main()
