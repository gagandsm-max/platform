"""Fixed offline assertions over captured lab observations, executed in a container.

No Docker CLI, authority acquisition, network, credentials output or host mutation.
This is an assertion protocol, not a receipt or independent verification.
"""
import json
from pathlib import Path
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "poc_lab"))
from readiness import check

MAX_INPUT = 2 * 1024 * 1024
MODES = {"ready", "initial-ready", "unhealthy", "default-passwords", "product-ready", "product-unhealthy"}


def bootstrap(raw, code, product=False):
    rows = json.loads(raw) if raw.strip().startswith("[") else [json.loads(line) for line in raw.splitlines() if line.strip()]
    data = "\n".join("|".join(str(row.get(key, "")) for key in ("Service", "State", "Health", "ExitCode")) for row in rows)
    helper = Path('/poc/product-compose-readiness.sh') if product else Path(__file__).resolve().parents[1] / "helpers/compose-readiness.sh"
    if not helper.is_file():
        raise ValueError("required DEP02 helper absent from candidate")
    return subprocess.run(["bash", "-c", 'source "$1" && platform_assert_compose_ready "$2" "$3"',
                           "readiness", str(helper), str(code), data],
                          capture_output=True, timeout=5).returncode


def evaluate(mode, payload):
    if mode not in MODES or not isinstance(payload, dict):
        raise ValueError("unsupported assertion protocol")
    product = mode.startswith('product-')
    mode = mode.removeprefix('product-')
    if mode == "default-passwords":
        config = payload["config"]
        if not isinstance(config, dict) or not isinstance(config.get("services"), dict):
            raise ValueError("missing effective configuration")
        if "change_in_prod" in json.dumps(config):
            raise AssertionError("development password marker present")
        return {"default_password_marker_occurrences": 0}
    raw, code = payload["raw"], payload["command_exit"]
    if not isinstance(raw, str) or type(code) is not int:
        raise ValueError("invalid status capture")
    required, completed = tuple(payload["required"]), tuple(payload["completed"])
    if not required or not all(isinstance(name, str) for name in required + completed):
        raise ValueError("missing readiness contract")
    if mode == "initial-ready":
        minimum = {"postgres", "clickhouse", "kafka", "valkey", "core", "ui", "sensor-net"}
        if not minimum.issubset(required) or "clickhouse-migrate" not in completed:
            raise ValueError("initial readiness contract omits a frozen required service/one-shot")
        check(raw, code, required, completed)
        return {"ready": True}  # No bootstrap/DEP02 credit is implied.
    if mode == "ready":
        check(raw, code, required, completed)
        if bootstrap(raw, code, product) != 0:
            raise AssertionError("bootstrap predicate rejected healthy control")
        # Fixture controls do not substitute for the separately observed fault.
        for empty, failed in (("", 0), ("", 17)):
            try:
                check(empty, failed, required, completed)
            except ValueError:
                pass
            else:
                raise AssertionError("readiness accepted empty or failed capture")
            if bootstrap(empty, failed, product) == 0:
                raise AssertionError("bootstrap accepted empty or failed capture")
        return {"ready": True}
    rows = json.loads(raw) if raw.strip().startswith("[") else [json.loads(line) for line in raw.splitlines() if line.strip()]
    if code != 0 or not any(row.get("Service") == "valkey" and row.get("Health") == "unhealthy" for row in rows):
        raise ValueError("actual unhealthy Valkey not observed")
    # Negative control must fail because of Valkey, not another missing service.
    repaired = json.dumps([{**row, "Health": "healthy"} if row.get("Service") == "valkey" else row for row in rows])
    check(repaired, code, required, completed)
    if bootstrap(repaired, code, product) != 0:
        raise ValueError("unhealthy observation has unrelated readiness failures")
    try:
        check(raw, code, required, completed)
    except ValueError:
        pass
    else:
        raise AssertionError("readiness accepted observed unhealthy state")
    result = bootstrap(raw, code, product)
    if result == 0:
        raise AssertionError("bootstrap accepted observed unhealthy state")
    return {"unhealthy_observed": True, "unhealthy_predicate_exit": result}


def main():
    try:
        data = sys.stdin.buffer.read(MAX_INPUT + 1)
        if len(data) > MAX_INPUT:
            raise ValueError("assertion input too large")
        envelope = json.loads(data)
        result = evaluate(envelope["mode"], envelope["payload"])
        print(json.dumps({"assertion": "PASS", "actual": result}))
        return 0
    except (ValueError, KeyError, TypeError, AssertionError, OSError, subprocess.TimeoutExpired):
        # Never echo payload/config/CLI output/exception text; it may be private.
        print(json.dumps({"assertion": "FAIL", "reason": "fixed assertion rejected observation"}))
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
