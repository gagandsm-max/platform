#!/usr/bin/env python3
"""Guarded Stage B session. --dry-run is read-only and needs no Stage B GO.

Real sessions require the exact Lead approval comment, a pinned candidate,
validated standalone configuration and the existing host-global flock. The lock
remains held from inventory through startup, interactive faults and cleanup.
"""
import argparse
import copy
from contextlib import contextmanager
from types import SimpleNamespace
import hashlib
import json
from pathlib import Path
import socket
import subprocess
import ipaddress
import re
import os
import time
import datetime

from guard import (CanonicalLock, OWNER, PROJECT, RUN, Refused, require_project,
                   require_run, validate_config, validate_inventory, validate_output_dir)
from oracle import DEVICES

REPOSITORY = "gagandsm-max/platform"
PROTECTED_PROJECT = "amrudai-dev-20261201-lr02"
FAULTS = {"stop", "start", "restart", "pause", "unpause"}
MODEL_ACTIONS = {"model-rate": "POC_RATE_OCTETS_PER_SECOND", "model-name": "POC_SYS_NAME",
                 "model-interfaces": "POC_INTERFACE_COUNT", "model-speed-fixed": "POC_VALID_SPEED"}


def model_value(action, service, value):
    device = DEVICES.get(service.upper())
    if device is None or device.snmp == "none":
        raise Refused("model action requires D01–D09")
    if action == "model-name":
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}", value):
            raise Refused("invalid model sysName")
    elif action == "model-rate":
        if not re.fullmatch(r"[0-9]{1,12}", value) or not 0 <= int(value) <= device.speed // 8:
            raise Refused("model rate exceeds link capacity")
    elif action == "model-interfaces":
        if not re.fullmatch(r"[0-9]{1,3}", value) or not 1 <= int(value) <= 256:
            raise Refused("model interface count outside 1..256")
    elif action == "model-speed-fixed":
        if service != "d06" or value not in {"0", "1"}:
            raise Refused("speed correction applies to D06 with 0 or 1")
    else:
        raise Refused("unsupported model action")
    return value


def read_command(argv):
    result = subprocess.run(argv, capture_output=True, text=True)
    if result.returncode:
        raise Refused("read-only discovery failed: " + argv[0])
    return result.stdout


class Docker:
    lease = None
    approved = False
    def inventory(self):
        resources = []
        # Select metadata only; never read container environment or command lines.
        templates = {
            "container": '{"id":{{json .Id}},"name":{{json .Name}},"labels":{{json .Config.Labels}},"mounts":{{json .Mounts}},"networks":{{json .NetworkSettings.Networks}},"running":{{json .State.Running}}}',
            "volume": '{"id":{{json .Name}},"name":{{json .Name}},"labels":{{json .Labels}}}',
            "network": '{"id":{{json .Id}},"name":{{json .Name}},"labels":{{json .Labels}},"ipam":{{json .IPAM.Config}}}',
        }
        for kind, listing in (("container", ["docker", "ps", "-aq"]),
                              ("volume", ["docker", "volume", "ls", "-q"]),
                              ("network", ["docker", "network", "ls", "-q"])):
            ids = read_command(listing).split()
            for offset in range(0, len(ids), 50):
                raw = read_command(["docker", kind, "inspect", "--format", templates[kind],
                                    *ids[offset:offset + 50]])
                for line in raw.splitlines():
                    item = json.loads(line)
                    item["kind"] = kind
                    item["name"] = item["name"].lstrip("/")
                    item["labels"] = item.get("labels") or {}
                    resources.append(item)
        containers = [r for r in resources if r["kind"] == "container"]
        for resource in resources:
            if resource["kind"] == "container":
                continue
            consumers = []
            for c in containers:
                attached = (resource["kind"] == "volume" and any(
                    m.get("Type") == "volume" and m.get("Name") == resource["name"]
                    for m in c.get("mounts", []))) or (
                    resource["kind"] == "network" and resource["name"] in (c.get("networks") or {}))
                if attached:
                    consumers.append({"id": c["id"], "labels": c["labels"]})
            resource["consumers"] = consumers
        return resources

    def image_cache(self, config):
        if not self.approved or self.lease is None or self.lease.fd is None:
            raise Refused("image metadata collection requires the admitted lease")
        seen, result = {}, {}
        for name, definition in config["services"].items():
            ref = definition.get("image")
            if not isinstance(ref, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._/:@+-]{1,255}", ref):
                result[name] = {"confirmed": False}
                continue
            if ref not in seen:
                read = subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}}", ref],
                                      capture_output=True, timeout=5)
                identifier = read.stdout.decode().strip()
                seen[ref] = ({"confirmed": True, "image_id": identifier}
                             if read.returncode == 0 and re.fullmatch(r"sha256:[0-9a-f]{64}", identifier)
                             else {"confirmed": False})
            result[name] = dict(seen[ref])
        return result

    def mutate(self, config, args):
        if not self.approved or self.lease is None or self.lease.fd is None:
            raise Refused("Docker mutation needs an approved live session lease")
        held, current = os.fstat(self.lease.fd), self.lease.path.stat(follow_symlinks=False)
        if (held.st_dev, held.st_ino) != (current.st_dev, current.st_ino):
            raise Refused("canonical lock inode changed during session")
        # Use the validated in-memory bytes, never re-read an editable config.
        result = subprocess.run(["docker", "compose", "-p", PROJECT, "--profile", "dev",
                                 "-f", "-", *args], input=json.dumps(config).encode(),
                                capture_output=True)
        if result.returncode:
            # Raw CLI errors can contain environment/secret values.
            raise Refused("guarded Compose action failed; exit=" + str(result.returncode))


def affected(resources, run, config):
    prefix = PROJECT + "-" + run + "-"
    expected = {s["container_name"] for s in config["services"].values()}
    for kind in ("volumes", "networks"):
        expected.update(v["name"] for v in config.get(kind, {}).values())
    selected = [r for r in resources if r["labels"].get("com.docker.compose.project") == PROJECT
                or r["name"] in expected or r["name"].startswith(prefix)]
    if selected:
        validate_inventory(PROJECT, run, selected)
    return selected


def foreign_digest(resources, run, config):
    selected = {r["id"] for r in affected(resources, run, config)}
    # Ignore uptime/state and ephemeral endpoint metadata. Retain actual foreign
    # identities, labels, mounted volumes and network membership for comparison.
    rows = []
    for r in resources:
        if r["id"] in selected:
            continue
        rows.append({"kind": r["kind"], "id": r["id"], "name": r["name"],
                     "labels": r["labels"],
                     "mounts": sorted(r.get("mounts", []), key=lambda m: json.dumps(m, sort_keys=True)),
                     "networks": sorted((r.get("networks") or {}).keys())})
    return hashlib.sha256(json.dumps(sorted(rows, key=lambda r: (r["kind"], r["id"])),
                                     sort_keys=True).encode()).hexdigest()


def authority(comment, candidate, host):
    if comment.get("user", {}).get("login") != "gagandsm-max":
        raise Refused("approval is not from the Lead account")
    body = comment.get("body", "")
    lines = body.splitlines()
    if not lines or not re.match(r"^STAGE B GO\b", lines[0].strip().lstrip("#* ")):
        raise Refused("comment is not an explicit Stage B GO")
    quoted = "\n".join(line.lstrip()[1:] for line in lines if line.lstrip().startswith(">"))
    host_matches = re.search(r"(?<![\w.-])" + re.escape(host) + r"(?![\w.-])", quoted)
    host_matches = host_matches or ("this laptop" in quoted.lower() and host == socket.gethostname())
    if candidate not in quoted or not host_matches or "Founder" not in body:
        raise Refused("approval does not pin Founder, host and candidate")
    if not any(line.lstrip().startswith(">") for line in lines):
        raise Refused("Founder decision must be quoted")
    if "poc-lab" not in quoted or "fault" not in quoted.lower():
        raise Refused("approval does not include the requested lab/fault scope")
    if re.search(r"\b(?:no|without|excluded?)\s+fault|\bfault(?:s| injection)?\s+(?:are |is )?(?:not|excluded|forbidden)", quoted, re.I):
        raise Refused("approval excludes faults; this session includes fault commands")
    return body


def coexistence_authorised(body):
    quoted = "\n".join(line.lstrip()[1:] for line in body.splitlines() if line.lstrip().startswith(">"))
    # Require an affirmative decision, not a proposal containing an 'or' fallback.
    if re.search(r"\bor\b|\bif\b", quoted, re.I):
        return False
    return bool(re.search(
        r"\b(?:dev stack|amrudai-dev-20261201-lr02)\s+(?:(?:must|will|shall)\s+)?(?:stay|remain)\s+running\b"
        r"|\bkeep (?:the |my )?dev stack running\b"
        r"|\bI (?:need|require|want) (?:the |my )?dev stack (?:to remain |to stay |kept )?running\b",
        quoted, re.I))


def planned(config):
    result = [{"kind": "container", "name": service["container_name"]}
              for service in config["services"].values()]
    result += [{"kind": kind[:-1], "name": resource["name"]}
               for kind in ("volumes", "networks") for resource in config.get(kind, {}).values()]
    result += [{"kind": "image-build", "name": name} for name in sorted({
        service["image"] for service in config["services"].values() if "build" in service})]
    return result


def check_subnets(config, resources, routes):
    desired = [ipaddress.ip_network(item["subnet"]) for network in config.get("networks", {}).values()
               for item in network.get("ipam", {}).get("config", []) if "subnet" in item]
    existing = [ipaddress.ip_network(item["Subnet"]) for resource in resources if resource["kind"] == "network"
                for item in resource.get("ipam") or [] if item.get("Subnet")]
    existing += [ipaddress.ip_network(route["dst"], strict=False) for route in routes
                 if route.get("dst") and route["dst"] != "default"]
    for new in desired:
        if any(old.version == new.version and new.overlaps(old) for old in existing):
            raise Refused("simulator subnet overlaps an existing Docker network or host route")


def require_lab_checkout(repo, candidate):
    if repo.resolve() == Path("/home/gagan/nms").resolve() or not (repo / ".git").is_dir():
        raise Refused("Stage B requires a separate fresh clone, not a development checkout/worktree")
    if read_command(["git", "-C", str(repo), "rev-parse", "HEAD"]).strip() != candidate:
        raise Refused("lab HEAD must equal the approved candidate")
    status = read_command(["git", "-C", str(repo), "status", "--porcelain"])
    for line in status.splitlines():
        # When testing the AS-IS baseline, reviewed harness files may be supplied
        # separately. Product/build changes and other untracked files refuse.
        if not line.startswith("?? tests/poc_lab/"):
            raise Refused("lab clone is dirty outside separately supplied harness")
    worktrees = read_command(["git", "-C", str(repo), "worktree", "list", "--porcelain"])
    if sum(line.startswith("worktree ") for line in worktrees.splitlines()) != 1:
        raise Refused("lab clone must not share worktrees with another lane")


class Session:
    def __init__(self, backend, config, run):
        self.backend, self.config, self.run = backend, config, run
        self.startup_attempted = False
        self.saved_valkey_healthcheck = None

    def cleanup_if_started(self):
        if self.startup_attempted:
            self.act("down")

    def inspect(self):
        resources = self.backend.inventory()
        owned = affected(resources, self.run, self.config)
        for r in owned:
            print(json.dumps({"affected_kind": r["kind"], "affected_name": r["name"],
                              "affected_id": r["id"]}, sort_keys=True))
        return resources, owned

    def act(self, action, service=None, argument=None):
        binding = getattr(self, "source_binding", None)
        if binding is not None and action != "down":
            binding.verify()
        _, current = self.inspect()  # Live re-attestation before EACH mutation.
        if action == "up":
            if current:
                raise Refused("startup requires an empty run; no implicit adoption/recreation")
            args = ["up", "-d", "--build"]
            for resource in planned(self.config):
                print(json.dumps({"planned_resource": resource}, sort_keys=True))
        elif action == "down":
            if not current:
                return
            args = ["down", "--volumes", "--remove-orphans"]
        elif action in FAULTS and service in self.config["services"]:
            target = self.config["services"][service]["container_name"]
            if not any(r["kind"] == "container" and r["name"] == target for r in current):
                raise Refused("fault target does not exist in owned inventory")
            args = [action, service]
        elif action in {"force-unhealthy", "restore-health"} and service == "valkey":
            target = self.config["services"][service]["container_name"]
            if not any(r["kind"] == "container" and r["name"] == target for r in current):
                raise Refused("health fault target does not exist in owned inventory")
            current_health = self.config["services"][service].get("healthcheck")
            if action == "force-unhealthy":
                if self.saved_valkey_healthcheck is not None or not current_health:
                    raise Refused("health fault already active or original healthcheck missing")
                self.saved_valkey_healthcheck = copy.deepcopy(current_health)
                self.config["services"][service]["healthcheck"] = {
                    "test": ["CMD", "/bin/false"], "interval": "1s", "timeout": "1s",
                    "retries": 1, "start_period": "0s"}
            else:
                if self.saved_valkey_healthcheck is None:
                    raise Refused("no active health fault to restore")
                self.config["services"][service]["healthcheck"] = self.saved_valkey_healthcheck
                self.saved_valkey_healthcheck = None
            args = ["up", "-d", "--no-build", "--no-deps", "--force-recreate", service]
        elif action in MODEL_ACTIONS and service in self.config["services"] and isinstance(argument, str):
            value = model_value(action, service, argument)
            target = self.config["services"][service]["container_name"]
            if not any(r["kind"] == "container" and r["name"] == target for r in current):
                raise Refused("model target does not exist in owned inventory")
            self.config["services"][service].setdefault("environment", {})[MODEL_ACTIONS[action]] = value
            args = ["up", "-d", "--no-build", "--no-deps", "--force-recreate", service]
        else:
            raise Refused("unsupported action/service")
        print(json.dumps({"guarded_action": args}))
        if action == "up":
            self.startup_attempted = True
            self.startup_started_monotonic = time.monotonic()
            self.startup_started_utc = datetime.datetime.now(datetime.timezone.utc).isoformat()
        self.backend.mutate(self.config, args)


def _session_inputs(args):
    require_project(args.project)  # Wrong project refuses before ANY discovery.
    require_run(args.run)
    binding = getattr(args, "source_binding", None)
    if binding is not None:
        binding.verify()
    repo = binding.product_root if binding is not None else Path(__file__).resolve().parents[2]
    config = json.loads(args.config.read_text())
    summary = validate_config(PROJECT, args.run, config, args.private_root, repo,
                              harness_root=binding.harness_root if binding is not None else None)
    if binding is not None and args.candidate != binding.manifest["candidate_commit"]:
        raise Refused("session candidate differs from source manifest")
    if len(args.candidate) != 40 or any(c not in "0123456789abcdef" for c in args.candidate):
        raise Refused("candidate must be a full 40-hex SHA")
    # No changed product/build source can be silently attributed to baseline.
    changed = read_command(["git", "-C", str(repo), "diff", "--name-only", args.candidate, "--",
                            "core", "ui", "sensor", "analytics", "deploy", "compose.yaml"])
    if changed.strip():
        raise Refused("runtime product/build source differs from candidate")
    backend = Docker()
    session = Session(backend, config, args.run)
    session.source_binding = binding
    session.private_root = Path(args.private_root).resolve()
    raw_output_dir = getattr(args, "output_dir", None)
    if raw_output_dir is not None:
        canonical_out = validate_output_dir(
            raw_output_dir,
            args.run,
            args.private_root,
            repo,
            harness_root=binding.harness_root if binding is not None else None,
        )
        session.output_dir = canonical_out
        session.output_custody = {"owner": PROJECT, "run": args.run, "path": str(canonical_out)}
    else:
        session.output_dir = None
        session.output_custody = None
    return repo, config, summary, backend, session


@contextmanager
def admitted_session(*, project, run, config, private_root, candidate, approval_comment, source_binding=None, output_dir=None):
    """One admission and one continuous canonical flock for a complete live batch.

    Runners import this context manager and call the yielded Session.act() for
    typed faults. Do not re-open/acquire the canonical lock in the runner.
    The same fresh-clone, GO, ownership, port and cleanup checks as the CLI apply.
    Entering this context starts the integrated lab: Stage B authority required.
    """
    args = SimpleNamespace(project=project, run=run, config=Path(config),
                           private_root=Path(private_root), candidate=candidate,
                           approval_comment=approval_comment, source_binding=source_binding,
                           output_dir=output_dir)
    repo, config, summary, backend, session = _session_inputs(args)
    if not args.approval_comment:
        raise Refused("Stage B GO comment required")
    require_lab_checkout(repo, args.candidate)
    comment = json.loads(read_command(["gh", "api", f"repos/{REPOSITORY}/issues/comments/{args.approval_comment}"]))
    # Bind the comment to #391, not a GO-looking comment on another issue.
    if not comment.get("issue_url", "").endswith("/issues/391"):
        raise Refused("approval comment must be on issue 391")
    body = authority(comment, args.candidate, socket.gethostname())
    if source_binding is not None:
        source_binding.require_approval(body)
    with CanonicalLock() as lease:
        backend.lease, backend.approved = lease, True
        resources, initial = session.inspect()
        if initial:
            raise Refused("existing run requires an explicit handoff; no adoption or cleanup")
        routes = json.loads(read_command(["ip", "-json", "route", "show", "table", "all"]))
        check_subnets(config, resources, routes)
        dev_running = any(r["kind"] == "container" and r.get("running") and
                          r["labels"].get("com.docker.compose.project") == PROTECTED_PROJECT for r in resources)
        if dev_running and not coexistence_authorised(body):
            raise Refused("Founder must stop dev stack, or explicitly authorise coexistence")
        for service in config["services"].values():
            for mount in service.get("volumes", []):
                if mount.get("type") == "bind" and not Path(mount["source"]).exists():
                    raise Refused("required bind source missing; prepare this run's certificates/fixtures first")
        for port in summary["published_ports"]:
            with socket.socket() as probe:
                try:
                    probe.bind(("127.0.0.1", port))
                except OSError as exc:
                    raise Refused("lab port conflict: " + str(port)) from exc
        before = foreign_digest(resources, args.run, config)
        try:
            if source_binding is not None:
                session.startup_image_cache = backend.image_cache(config)
                session.startup_initial_owned_count = len(initial)
            session.act("up")
            yield session
        finally:
            try:
                session.cleanup_if_started()
                after, remaining = session.inspect()
                if remaining or before != foreign_digest(after, args.run, config):
                    raise Refused("cleanup residual or foreign inventory changed; preserve evidence and escalate")
            finally:
                backend.approved, backend.lease = False, None
    if source_binding is not None:
        source_binding.verify()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--run", required=True)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--private-root", type=Path, required=True)
    parser.add_argument("--candidate", required=True)
    parser.add_argument("--approval-comment", type=int)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    try:
        if args.dry_run:
            _, config, summary, _, session = _session_inputs(args)
            resources, _ = session.inspect()
            print(json.dumps({"mode": "DRY_RUN", **summary,
                              "would_touch": planned(config),
                              "foreign_inventory_sha256": foreign_digest(resources, args.run, config)}))
            return 0
        with admitted_session(project=args.project, run=args.run, config=args.config,
                              private_root=args.private_root, candidate=args.candidate,
                              approval_comment=args.approval_comment) as session:
            config = session.config
            print("Session holds canonical lock. Commands: stop/start/restart/pause/unpause SERVICE; model-* SERVICE VALUE; exit.")
            while True:
                try:
                    words = input("poc-lab> ").split()
                except EOFError:
                    break
                if words == ["exit"]:
                    break
                if not ((len(words) == 2 and words[0] in FAULTS) or
                        (len(words) == 3 and words[0] in MODEL_ACTIONS)):
                    print("REFUSED: action must be allowlisted with one service")
                    continue
                if words[1] not in config["services"]:
                    print("REFUSED: unknown service; session preserved")
                    continue
                if words[0] in MODEL_ACTIONS:
                    try:
                        model_value(*words)
                    except Refused as exc:
                        print("REFUSED: " + str(exc))
                        continue
                session.act(*words)
        return 0
    except (Refused, ValueError, OSError) as exc:
        print("REFUSED: " + str(exc))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
