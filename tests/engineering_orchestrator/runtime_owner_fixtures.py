"""Unmodified fixture functions reused from AUD-AG-022 verify_runtime_owner.py. No Docker execution."""
from pathlib import Path
import fcntl
import os

def make_fake_docker(bin_dir: Path, behavior_file: Path):
    bin_dir.mkdir(parents=True, exist_ok=True)
    docker_sh = bin_dir / "docker"
    docker_sh.write_text(f"""#!/usr/bin/env python3
import json, os, sys, time
from pathlib import Path
beh = json.loads(Path({str(behavior_file)!r}).read_text())
args = sys.argv[1:]
log_path = Path(beh["log"])
with log_path.open("a") as f:
    f.write(json.dumps(args) + "\\n")
if args[:2] == ["ps", "-aq"]:
    out = beh.get("ps_out", "")
    if out:
        sys.stdout.write(out)
    sys.exit(beh.get("ps_rc", 0))
if args[:3] == ["network", "ls", "-q"]:
    out = beh.get("net_out", "")
    if out:
        sys.stdout.write(out)
    sys.exit(beh.get("net_rc", 0))
if args[:3] == ["volume", "ls", "-q"]:
    sys.stdout.write(beh.get("volume_outputs", {{}}).get(args[-1], beh.get("volume_out", "")))
    sys.exit(beh.get("volume_rc", 0))
if args[:1] == ["inspect"]:
    sys.stdout.write(beh.get("inspect_out", "[]"))
    sys.exit(beh.get("inspect_rc", 0))
if args[:2] == ["compose", "-p"] and "down" in args:
    delay = beh.get("down_delay", 0)
    if delay:
        time.sleep(delay)
    if beh.get("down_clear_ps") and beh.get("down_rc", 0) == 0:
        beh["ps_out"] = ""
        Path({str(behavior_file)!r}).write_text(json.dumps(beh))
    sys.exit(beh.get("down_rc", 0))
sys.exit(0)
""")
    docker_sh.chmod(0o755)
    return bin_dir

def flock_is_free(lock_path: Path) -> bool:
    fd = os.open(lock_path, os.O_RDWR)
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            fcntl.flock(fd, fcntl.LOCK_UN)
            return True
        except BlockingIOError:
            return False
    finally:
        os.close(fd)
