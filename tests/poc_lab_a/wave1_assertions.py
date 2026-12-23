"""Contained wave1 predicates. No Docker/host access; no private values output."""
import json
import math
import re
import sys

ENV_SERVICES = {"postgres", "clickhouse", "valkey", "core"}


def evaluate(mode, payload):
    if not isinstance(payload, dict):
        raise ValueError("bounded object required")
    if mode == "wave1-deploy":
        elapsed = payload.get("elapsed_seconds")
        before, after = payload.get("cache_before"), payload.get("cache_after")
        services = payload.get("expected_services")
        if type(elapsed) not in (int,float) or not math.isfinite(elapsed) or elapsed<0:
            raise ValueError("actual pre-up/ready timer required")
        if type(payload.get("initial_owned_count")) is not int or payload["initial_owned_count"]!=0 or payload.get("ready") is not True:
            raise ValueError("new owned run and actual readiness required")
        minimum={"postgres","clickhouse","kafka","valkey","core","ui","sensor-net"}
        if not isinstance(services,list) or any(not isinstance(s,str) for s in services) or len(set(services))!=len(services) or not minimum.issubset(services):
            raise ValueError("complete configured service set required")
        warm = isinstance(before,dict) and bool(before) and isinstance(after,dict) and set(before)==set(after)==set(services) and all(
            isinstance(before[s],dict) and isinstance(after[s],dict) and before[s].get("confirmed") is True
            and after[s].get("confirmed") is True and isinstance(before[s].get("image_id"),str)
            and re.fullmatch(r"sha256:[0-9a-f]{64}",before[s]["image_id"]) is not None
            and before[s]["image_id"]==after[s].get("image_id") for s in before)
        return {"elapsed_ms":math.ceil(elapsed*1000),"cache_warm_confirmed":warm,"warm_300s_bound_met":warm and elapsed<=300}
    if mode == "wave1-config":
        environments = payload.get("environments")
        if not isinstance(environments, dict) or set(environments) != ENV_SERVICES:
            raise ValueError("all four actual service environments required")
        for rows in environments.values():
            if not isinstance(rows, list) or not rows or any(not isinstance(s, str) or "=" not in s for s in rows):
                raise ValueError("actual nonempty environment arrays required")
            if len({s.split("=",1)[0] for s in rows})!=len(rows):
                raise ValueError("duplicate environment keys make effective configuration ambiguous")
        lab = payload.get("lab_env")
        config = payload.get("config")
        if not isinstance(lab, str) or not lab.strip() or not isinstance(config, dict) or not config.get("services"):
            raise ValueError("actual env file and rendered config required")
        count = sum(text.lower().count("change_in_prod") for text in (lab, json.dumps(config), json.dumps(environments)))
        if count:
            raise AssertionError("default password marker found; values suppressed")
        core = dict(s.split("=", 1) for s in environments["core"])
        flag = core.get("PLATFORM_SENSOR_CONTROL_DEV_BOOTSTRAP_ENROLLMENT")
        if flag is not None and flag.lower() not in ("true", "false"):
            raise ValueError("unrecognised bootstrap boolean")
        mechanism = False
        logs = payload.get("core_logs", "")
        if not isinstance(logs, str) or len(logs.encode()) > 512 * 1024:
            raise ValueError("bounded Core log capture required")
        for line in logs.splitlines():
            try:
                row = json.loads(line)
            except ValueError:
                continue  # Non-JSON startup noise is not a mechanism receipt.
            if isinstance(row, dict) and row.get("component") == "platform-core" and isinstance(row.get("message"), str):
                mechanism |= re.fullmatch(r"Dev Sensor enrollment bootstrap: enrolled sensorId=[A-Za-z0-9._-]{1,128} role=[A-Z_]+", row["message"]) is not None
        if mechanism and flag is not None and flag.lower() != "true":
            raise AssertionError("bootstrap configuration/mechanism conflict")
        return {"default_password_marker_occurrences": 0, "bootstrap_present": flag is not None,
                "bootstrap_enabled": flag is not None and flag.lower() == "true",
                "bootstrap_mechanism_observed": bool(mechanism), "environment_sources": 4, "lab_env_examined": True}
    if mode == "wave1-ports":
        bindings = payload.get("port_bindings")
        count80 = payload.get("port80_lines")
        if not isinstance(bindings, dict) or not {"core", "ui"}.issubset(bindings) or type(count80) is not int or count80 != 0:
            raise ValueError("actual Core/UI/all-service ports and zero port80 listener required")
        count, observed = 0, set()
        for service, ports in bindings.items():
            if ports is None:
                continue
            if not isinstance(ports, dict):
                raise ValueError("Docker port map required")
            for rows in ports.values():
                if rows is None:
                    continue
                if not isinstance(rows, list):
                    raise ValueError("Docker bindings list required")
                for row in rows:
                    if not isinstance(row, dict) or row.get("HostIp") != "127.0.0.1":
                        raise AssertionError("published listener is not IPv4 loopback")
                    value = row.get("HostPort")
                    if not isinstance(value, str) or not value.isdigit() or not 1024 <= int(value) <= 65535 or int(value) in {23000,25432,28123,29000,26379,28443}:
                        raise AssertionError("unexpected/default published port")
                    count += 1; observed.add((service, int(value)))
        if not {("core",38443),("ui",33000)}.issubset(observed):
            raise AssertionError("actual Core/UI published origins missing")
        return {"loopback_bindings": count, "port80_listener_count": 0}
    raise ValueError("fixed wave1 assertion mode required")


def main():
    try:
        raw = sys.stdin.buffer.read(2*1024*1024+1)
        if len(raw) > 2*1024*1024:
            raise ValueError("input bound")
        data = json.loads(raw)
        actual = evaluate(data["mode"], data["payload"])
        print(json.dumps({"assertion":"PASS", "actual":actual}))
        return 0
    except Exception:
        print(json.dumps({"assertion":"FAIL", "reason":"wave1 capture rejected; private data suppressed"}))
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
