#!/usr/bin/env python3
"""Fail-closed, non-mutating Stage A admission checks for the POC lab.

This module has no Docker mutation entry point. runtime.py provides admission
and a lock spanning an entire Stage B session, not just `up`.
"""
import argparse
import fcntl
import json
import os
import re
import stat
from pathlib import Path

PROJECT = "poc-lab"
LOCK = Path("/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock")
DEFAULT_PORTS = {25432, 28123, 29000, 26379, 28443, 23000}
OWNER = "poc.lab.owner"
RUN = "poc.lab.run"


class Refused(ValueError):
    pass


def require_project(project):
    if project != PROJECT:
        raise Refused("project must be exactly poc-lab")


def require_run(run):
    if not isinstance(run, str) or not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,31}", run):
        raise Refused("invalid run identifier")


def owned(labels, run):
    return (isinstance(labels, dict)
            and labels.get("com.docker.compose.project") == PROJECT
            and labels.get(OWNER) == PROJECT and labels.get(RUN) == run)


def validate_output_dir(output_dir, run, private_root, repo_root, harness_root=None):
    """Validate an existing, canonical, run-owned 0700 evidence output directory."""
    require_run(run)
    if not isinstance(output_dir, (str, Path)) or not str(output_dir):
        raise Refused("fixed session output directory required")
    raw = Path(output_dir)
    if not raw.is_absolute() or ".." in raw.parts or raw == Path("/"):
        raise Refused("session output directory must be a non-root canonical absolute path")
    cur = raw
    while True:
        if cur.is_symlink():
            raise Refused("session output directory and its ancestors must not be symlinks")
        if cur == cur.parent:
            break
        cur = cur.parent
    try:
        info = raw.lstat()
    except OSError as exc:
        raise Refused("session output directory must already exist") from exc
    if not stat.S_ISDIR(info.st_mode) or stat.S_ISLNK(info.st_mode):
        raise Refused("session output directory must be a real directory")
    if info.st_uid != os.getuid() or (info.st_mode & 0o077) != 0:
        raise Refused("session output directory must be owned by caller with 0700 mode")
    if Path(os.path.realpath(raw)) != raw:
        raise Refused("session output directory must already be canonical")
    if not re.fullmatch(rf"{re.escape(PROJECT)}-{re.escape(run)}-[a-z0-9][a-z0-9-]{{0,31}}", raw.name):
        raise Refused("session output directory name must be bound to this run")
    disallowed = [
        Path("/home/gagan/nms"),
        Path("/home/gagan/amrudai-evidence/runtime"),
        Path(private_root),
        Path(private_root).resolve(),
        Path(repo_root),
        Path(repo_root).resolve(),
    ]
    if harness_root is not None:
        disallowed.extend([Path(harness_root), Path(harness_root).resolve()])
    for bad in disallowed:
        if raw == bad or raw.is_relative_to(bad) or bad.is_relative_to(raw):
            raise Refused("session output directory overlaps protected, private, or source root")
    return raw


def validate_inventory(project, run, resources):
    """Check a proposed affected-resource list, including attached consumers.

    This function does not discover resources: a runtime caller must supply a
    complete live inventory while holding CanonicalLock. Unknown types refuse.
    """
    require_project(project)
    require_run(run)
    if not resources:
        raise Refused("empty affected-resource inventory")
    seen = set()
    for resource in resources:
        key = (resource.get("kind"), resource.get("id"))
        if key[0] not in {"container", "volume", "network"} or not key[1] or key in seen:
            raise Refused("invalid or duplicate resource identity")
        seen.add(key)
        if not owned(resource.get("labels"), run):
            raise Refused("unlabelled or foreign affected resource: " + str(resource.get("name")))
        # A labelled volume/network may still be used by a foreign container.
        for consumer in resource.get("consumers", []):
            if not owned(consumer.get("labels"), run):
                raise Refused("foreign consumer attached to affected resource")
    return len(seen)


def validate_config(project, run, config, private_root, repo_root, harness_root=None):
    """Validate fully rendered Compose JSON, never a source YAML fragment."""
    require_project(project)
    require_run(run)
    if config.get("name") != PROJECT:
        raise Refused("rendered project mismatch")
    prefix = PROJECT + "-" + run + "-"
    private_root, repo_root = Path(private_root).resolve(), Path(repo_root).resolve()
    harness_root = Path(harness_root).resolve() if harness_root is not None else None
    if private_root == repo_root or private_root.is_relative_to(repo_root):
        raise Refused("private runtime directory must be outside checkout")
    if harness_root is not None and (private_root == harness_root or private_root.is_relative_to(harness_root)):
        raise Refused("private runtime directory must be outside harness checkout")
    services = config.get("services")
    if not services:
        raise Refused("no services")
    names, ports, spools = set(), set(), set()
    for kind in ("volumes", "networks"):
        for resource in config.get(kind, {}).values():
            if resource.get("external") or resource.get("driver_opts"):
                raise Refused("external resource or driver options")
            if not resource.get("name", "").startswith(prefix):
                raise Refused("shared resource name")
            labels = resource.get("labels", {})
            if labels.get(OWNER) != PROJECT or labels.get(RUN) != run:
                raise Refused("resource ownership labels missing")
    for service in services.values():
        name = service.get("container_name", "")
        if not name.startswith(prefix) or name in names:
            raise Refused("shared or duplicate container name")
        names.add(name)
        labels = service.get("labels", {})
        if labels.get(OWNER) != PROJECT or labels.get(RUN) != run:
            raise Refused("service ownership labels missing")
        if (service.get("privileged") or service.get("network_mode")
                or service.get("pid") or service.get("ipc") or service.get("devices")
                or service.get("volumes_from") or service.get("external_links")
                or service.get("cap_add") or service.get("userns_mode")
                or service.get("uts") or service.get("cgroup") or service.get("cgroup_parent")):
            raise Refused("host namespace, device or privilege escape")
        if any("unconfined" in str(option).lower() for option in service.get("security_opt", [])):
            raise Refused("unconfined security profile")
        if "build" in service and not service.get("image", "").startswith(prefix):
            raise Refused("build would overwrite a shared image tag")
        if "build" in service:
            build = service["build"]
            context = Path(build.get("context", "")).resolve() if isinstance(build, dict) else None
            harness_simulator = (harness_root is not None and context == harness_root / "tests/poc_lab"
                                 and build.get("dockerfile") == "simulator/Dockerfile")
            if not isinstance(build, dict) or not (context.is_relative_to(repo_root) or harness_simulator):
                raise Refused("build context must be within the isolated checkout")
            if build.get("additional_contexts") or build.get("dockerfile_inline") or build.get("privileged"):
                raise Refused("unreviewed build context/privilege override")
            dockerfile = Path(build.get("context", "")) / build.get("dockerfile", "Dockerfile")
            if not (dockerfile.resolve().is_relative_to(repo_root) or
                    (harness_simulator and dockerfile.resolve() == harness_root / "tests/poc_lab/simulator/Dockerfile")):
                raise Refused("Dockerfile escapes isolated checkout")
        for port in service.get("ports", []):
            if not isinstance(port, dict) or port.get("host_ip") != "127.0.0.1":
                raise Refused("published port must bind IPv4 loopback")
            try:
                published = int(port["published"])
            except (ValueError, TypeError, KeyError):
                raise Refused("non-numeric published port") from None
            if not 1024 <= published <= 65535 or published in DEFAULT_PORTS or published in ports:
                raise Refused("unsafe or duplicate published port")
            ports.add(published)
        for mount in service.get("volumes", []):
            if not isinstance(mount, dict):
                raise Refused("unrendered mount")
            if mount.get("type") == "volume":
                if mount.get("source") not in config.get("volumes", {}):
                    raise Refused("undeclared volume")
                if mount.get("target") == "/var/lib/platform/sensor/spool":
                    if mount["source"] in spools:
                        raise Refused("Sensor spool must be exclusive per service")
                    spools.add(mount["source"])
            elif mount.get("type") == "bind":
                source = mount.get("source")
                if not isinstance(source, str) or not source or not Path(source).is_absolute():
                    raise Refused("bind source must be nonempty and absolute")
                path = Path(source).resolve()
                if not (path.is_relative_to(private_root) or
                        (mount.get("read_only") is True and (path.is_relative_to(repo_root) or
                         (harness_root is not None and path == harness_root / "tests/poc_lab/projection_permissions.py")))):
                    raise Refused("bind mount escapes read-only source/private runtime directory")
                if path.name == "docker.sock":
                    raise Refused("Docker socket mount")
            else:
                raise Refused("unsupported mount type")
        networks = service.get("networks", {})
        if not networks or any(n not in config.get("networks", {}) for n in networks):
            raise Refused("implicit or undeclared network")
    return {"services": len(services), "published_ports": sorted(ports)}


class CanonicalLock:
    """Open the existing lock without write access, creation or replacement."""
    def __init__(self, path=LOCK):
        self.path, self.fd = Path(path), None

    def __enter__(self):
        try:
            self.fd = os.open(self.path, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC)
            before = os.fstat(self.fd)
            if not stat.S_ISREG(before.st_mode) or before.st_nlink != 1:
                raise Refused("lock must be an existing regular, singly-linked file")
            fcntl.flock(self.fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            current = self.path.stat(follow_symlinks=False)
            if (before.st_dev, before.st_ino) != (current.st_dev, current.st_ino):
                raise Refused("lock inode changed")
        except (OSError, Refused) as exc:
            if self.fd is not None:
                os.close(self.fd)
                self.fd = None
            raise Refused("runtime-busy or invalid canonical lock") from exc
        return self

    def __exit__(self, *_):
        os.close(self.fd)
        self.fd = None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--run", required=True)
    parser.add_argument("--config", type=Path)
    parser.add_argument("--private-root", type=Path)
    parser.add_argument("--repo-root", type=Path)
    parser.add_argument("--inventory", type=Path)
    args = parser.parse_args()
    try:
        require_project(args.project)  # Before reading any file or invoking Docker.
        require_run(args.run)
        if args.inventory and not args.config:
            result = {"affected_resources": validate_inventory(
                args.project, args.run, json.loads(args.inventory.read_text()))}
        elif args.config and args.private_root and args.repo_root and not args.inventory:
            result = validate_config(args.project, args.run,
                                     json.loads(args.config.read_text()),
                                     args.private_root, args.repo_root)
        else:
            raise Refused("provide either rendered config and roots or an inventory")
        print(json.dumps({"admission": "STATIC_ONLY", **result}, sort_keys=True))
        return 0
    except (Refused, OSError, ValueError) as exc:
        print("REFUSED: " + str(exc))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
