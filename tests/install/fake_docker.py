#!/usr/bin/env python3
"""A small stand-in for docker, used by test_install_lifecycle.py."""
import json
import os
import subprocess
import sys

HOME = os.environ["FAKE_DOCKER"]
STATE = os.path.join(HOME, "state.json")
SERVICES = {"postgres": "postgres:16-alpine", "clickhouse": "clickhouse/clickhouse-server:24.8-alpine",
            "clickhouse-migrate": "clickhouse/clickhouse-server:24.8-alpine", "kafka": "apache/kafka:3.8.0",
            "valkey": "valkey/valkey:7.2-alpine", "keycloak": "quay.io/keycloak/keycloak:26.8.2@sha256:ab",
            "core": "platform-core:dev", "sensor-net": "platform-sensor:dev"}
VOLUMES = {"postgres": "pg_data", "clickhouse": "ch_data", "keycloak": "keycloak_build"}

with open(STATE) as fh:
    st = json.load(fh)
args = sys.argv[1:]


def done(out="", code=0):
    with open(STATE, "w") as fh:
        json.dump(st, fh)
    sys.stdout.write(out)
    sys.exit(code)


def vol(name):
    return os.path.join(HOME, "vol", name)


def opts(flag):
    return [args[i + 1] for i, a in enumerate(args) if a == flag]


def spec(source):
    with open(os.path.join(source, "compose.yaml")) as fh:
        return json.load(fh)


def config(source):
    s = spec(source)
    services = {}
    for name, image in SERVICES.items():
        services[name] = {"image": s.get("images", {}).get(name, image), "container_name": "t-" + name,
                          "restart": "no" if name == "clickhouse-migrate" else "unless-stopped"}
    services["core"]["build"] = {"context": "."}
    return {"services": services, "volumes": {v: {"name": "t_" + v} for v in VOLUMES.values()}}


def container(cid):
    c = st["containers"][cid]
    labels = {"com.docker.compose.service": c["name"], "com.docker.compose.project.working_dir": c["source"],
              "com.docker.compose.project.config_files": ",".join(c["files"])}
    mounts = [{"Type": "volume", "Name": "t_" + VOLUMES[c["name"]]}] if c["name"] in VOLUMES else []
    return {"Id": cid, "Image": c["image_id"], "Mounts": mounts,
            "Config": {"Image": c["image"], "Labels": labels},
            "State": {"Running": c["running"], "Status": "running" if c["running"] else "exited", "ExitCode": 0,
                      "Health": {"Status": c["health"]}}}


cmd = args[0]
if cmd == "compose":
    files = opts("-f")
    source = os.path.dirname(files[0])
    rest = args[args.index(files[-1]) + 1:]
    s = spec(source)
    if rest[0] == "config":
        done(json.dumps(config(source)))
    if rest[0] == "build":
        if s.get("fail") == "build":
            done(code=1)
        st["images"]["platform-core:dev"] = "id-" + s["version"]
        done()
    if rest[0] == "create":
        st["containers"]["kafka"] = {"name": "kafka", "source": source, "files": files, "image": SERVICES["kafka"],
                                     "image_id": "id-base", "running": False, "health": "healthy"}
        done()
    if rest[0] == "up":
        for name, svc in config(source)["services"].items():
            if name in VOLUMES:
                os.makedirs(vol("t_" + VOLUMES[name]), exist_ok=True)
            image_id = st["images"].get(svc["image"], "id-base")
            health = "unhealthy" if s.get("fail") == "health" and name == "valkey" else "healthy"
            if s.get("sick_sensor") and name == "sensor-net":
                health = "unhealthy"
            st["containers"][name] = {"name": name, "source": source, "files": files, "image": svc["image"],
                                      "image_id": image_id, "running": name != "clickhouse-migrate",
                                      "health": health}
        with open(os.path.join(vol("t_pg_data"), "schema"), "w") as fh:
            json.dump(s["schema"], fh)
        if s.get("fail") == "identity":
            with open(os.path.join(vol("t_pg_data"), "ids"), "w") as fh:
                fh.write("recreated\n")
        done()
elif cmd == "ps":
    done("\n".join(("t-" + c) if "--format" in args else c for c in st["containers"]))
elif cmd == "inspect":
    done(json.dumps([container(c) for c in args[1:]]))
elif cmd in ("stop", "start"):
    for c in args[1:]:
        if c in st["containers"]:
            st["containers"][c]["running"] = cmd == "start"
    done()
elif cmd == "rm":
    for c in args[1:]:
        st["containers"].pop(c, None)
        if c == "kafka" and os.path.exists(os.path.join(HOME, "klog")):
            os.remove(os.path.join(HOME, "klog"))
    done()
elif cmd == "network":
    done()
elif cmd == "info":
    done(HOME + "\n")
elif cmd == "volume":
    if args[1] == "ls":
        done("\n".join(os.listdir(os.path.join(HOME, "vol"))))
    if args[1] == "create":
        os.makedirs(vol(args[-1]), exist_ok=True)
        done()
    if args[1] == "rm":
        subprocess.run(["rm", "-rf", vol(args[-1])], check=True)
        done()
elif cmd == "tag":
    st["images"][args[2]] = st["images"].get(args[1], args[1])
    done()
elif cmd == "image":
    if args[1] == "rm":
        st["images"].pop(args[2], None)
        done()
    done(code=0 if args[2] in st["images"] or "rollback" not in args[2] else 1)
elif cmd == "run":
    script = args[-1].replace("/v", vol(opts("-v")[0].split(":")[0]))
    sys.exit(subprocess.run(["bash", "-c", script]).returncode)
elif cmd == "exec" and "du -sk" in args[-1]:
    done("4\t/tmp/kafka-logs\n" if os.path.exists(os.path.join(HOME, "klog")) else "")
elif cmd == "cp":
    klog = os.path.join(HOME, "klog")
    if args[-1] == "-":
        sys.stdout.write(open(klog).read())
    else:
        assert "kafka" in st["containers"]
        open(klog, "w").write(sys.stdin.read())
    sys.exit(0)
elif cmd == "exec":
    sql = sys.stdin.read()
    if "schema_history" in sql:
        with open(os.path.join(vol("t_pg_data"), "schema")) as fh:
            done("".join(f"{k}|{v}\n" for k, v in json.load(fh).items()))
    with open(os.path.join(vol("t_pg_data"), "ids")) as fh:
        done(fh.read())
done(code=99)
