#!/usr/bin/env python3
"""Backup, restore, upgrade and rollback for the one-node install.

POC / NOT_CERTIFIED. See docs/stage1/INSTALL_ONE_NODE_BACKUP_UPGRADE.md.
"""
import argparse
import datetime
import fcntl
import hashlib
import hmac
import io
import json
import os
import platform
import re
import secrets
import shutil
import signal
import stat
import subprocess
import sys
import tarfile
import tempfile
import time

SOURCE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
FORMAT = "platform-install-backup/1"
CIPHER = "aes-256-cbc+hmac-sha256"
KDF_ITERATIONS = "10000"
STORES = ("postgres", "clickhouse", "kafka", "valkey")
BASE_FILES = ["compose.yaml", "deploy/install/compose.install.yaml"]
PG_DIR = "core/src/main/resources/db/migrations"
CH_DIR = "deploy/docker/clickhouse/migrations"
REQUIRED = ("state", "install.env", "secrets/secret.key", "certs/ca.crt", "certs/ca.key", "admin/password")
CACHE_SUFFIX = "keycloak_build"
STOP_SECONDS = "120"
DISK_LIMIT = 0.80
# compose.yaml sets no log directory, so the broker keeps its data inside the container.
KAFKA_LEGACY = "/tmp/kafka-logs"
KAFKA_SCRATCH = ("/etc/kafka/secrets", "/mnt/shared/config", "/var/lib/kafka/data")

RUN_ID = secrets.token_hex(6)
AUDIT = None


class Fail(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


def now():
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def log(event, **fields):
    line = json.dumps({"time": now(), "run": RUN_ID, "event": event, **fields})
    print(line, file=sys.stderr, flush=True)
    if AUDIT:
        with open(AUDIT, "a", encoding="utf-8") as fh:
            fh.write(line + "\n")


def run(cmd, code="COMMAND_FAILED", env=None, data=None, check=True, timeout=None):
    try:
        res = subprocess.run(cmd, env=env, input=data, capture_output=True, text=True, timeout=timeout,
                             stdin=None if data is not None else subprocess.DEVNULL)
    except subprocess.TimeoutExpired:
        raise Fail(code, f"{' '.join(cmd[:2])} timed out")
    if check and res.returncode != 0:
        tail = "\n".join((res.stderr or res.stdout).strip().splitlines()[-15:])
        raise Fail(code, f"{' '.join(cmd[:3])} exited {res.returncode}: {tail}")
    return res


def docker(*args, **kw):
    return run(["docker", *args], **kw).stdout


def read_kv(text):
    out = {}
    for line in text.splitlines():
        if "=" in line and not line.startswith("#"):
            key, value = line.split("=", 1)
            out[key] = value
    return out


def read_env(text):
    # The installer sources this file as root, so only plain assignments are accepted.
    for line in text.splitlines():
        if line and not line.startswith("#") and not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*=[A-Za-z0-9_./:,@%+=-]*", line):
            raise Fail("ENV_UNSUPPORTED", "install.env holds a line that is not a plain KEY=value assignment")
    return read_kv(text)


def read_file(path):
    with open(path, encoding="utf-8") as fh:
        return fh.read()


def write_private(path, text):
    tmp = path + ".tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        fh.write(text)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def inside(path, parent):
    path, parent = os.path.realpath(path), os.path.realpath(parent)
    return path == parent or path.startswith(parent.rstrip("/") + "/")


def safe_path(path):
    path = os.path.abspath(path)
    if not re.fullmatch(r"/[A-Za-z0-9_./-]+", path) or path == "/":
        raise Fail("PATH_UNSUPPORTED", "paths may contain only letters, digits, '.', '_', '-' and '/'")
    return path


def private_dir(path):
    if not os.path.isdir(path):
        os.makedirs(path, mode=0o700)
        os.chmod(path, 0o700)
    info = os.lstat(path)
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
        raise Fail("DIR_NOT_PRIVATE", f"{path} must be a directory owned by the caller with mode 0700")
    return path


def need_space(path, extra):
    usage = shutil.disk_usage(path)
    if os.environ.get("PLATFORM_INSTALL_TEST") == "1" and os.environ.get("PLATFORM_LIFECYCLE_TEST_USED"):
        usage = usage._replace(total=1 << 40, used=int(os.environ["PLATFORM_LIFECYCLE_TEST_USED"]))
    if usage.used + extra > usage.total * DISK_LIMIT:
        raise Fail("DISK_SPACE", f"writing {extra >> 20} MiB under {path} would pass 80% disk use")


# ---------------------------------------------------------------- keys and encryption

def load_key(path):
    try:
        info = os.lstat(path)
    except OSError:
        raise Fail("KEY_MISSING", f"backup key file {path} not found; create one with 'keygen'")
    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
        raise Fail("KEY_NOT_PRIVATE", f"backup key file {path} must be owned by the caller with mode 0600 or 0400")
    key = read_file(path).strip()
    if not re.fullmatch(r"[0-9a-f]{64}", key):
        raise Fail("KEY_INVALID", "backup key file does not hold a key made by 'keygen'")
    return bytes.fromhex(key)


def derive(key, salt, purpose):
    return hmac.new(key, f"{FORMAT}:{salt}:{purpose}".encode(), hashlib.sha256).hexdigest()


def openssl(mode, passphrase, stdin, stdout):
    rfd, wfd = os.pipe()
    os.write(wfd, (passphrase + "\n").encode())
    os.close(wfd)
    try:
        return subprocess.Popen(
            ["openssl", "enc", mode, "-aes-256-cbc", "-salt", "-pbkdf2", "-iter", KDF_ITERATIONS,
             "-md", "sha256", "-pass", f"fd:{rfd}"],
            stdin=stdin, stdout=stdout, stderr=subprocess.DEVNULL, pass_fds=(rfd,))
    finally:
        os.close(rfd)


def pipe(producer, consumer):
    """Run producer | consumer, where each is a callable(stdin, stdout) returning a Popen."""
    rfd, wfd = os.pipe()
    try:
        first = producer(wfd)
    finally:
        os.close(wfd)
    try:
        second = consumer(rfd)
    finally:
        os.close(rfd)
    codes = (second.wait(), first.wait())
    return codes == (0, 0)


def canonical(manifest):
    return json.dumps({k: v for k, v in manifest.items() if k != "hmac"}, sort_keys=True,
                      separators=(",", ":")).encode()


def seal(manifest, key):
    manifest["hmac"] = hmac.new(bytes.fromhex(derive(key, manifest["salt"], "mac")), canonical(manifest),
                                hashlib.sha256).hexdigest()
    return manifest


def open_backup(path, key):
    """Authenticate the manifest and check every part before anything is decrypted or changed."""
    try:
        manifest = json.loads(read_file(os.path.join(path, "manifest.json")))
        if manifest["format"] != FORMAT or manifest["cipher"] != CIPHER:
            raise Fail("BACKUP_FORMAT", "this backup format is not supported")
        expected = seal(dict(manifest), key)["hmac"]
        if not hmac.compare_digest(expected, str(manifest.get("hmac", ""))):
            raise Fail("BACKUP_AUTH", "wrong backup key, or the backup manifest was changed")
    except (OSError, ValueError, KeyError, TypeError):
        raise Fail("BACKUP_FORMAT", f"{path} is not a readable backup")
    for name, part in manifest["parts"].items():
        file = os.path.join(path, name + ".enc")
        if not os.path.isfile(file) or sha256_file(file) != part["sha256"]:
            raise Fail("BACKUP_CORRUPT", f"backup part {name} is missing or damaged")
    return manifest


def decrypt_to(path, manifest, key, name, consumer):
    with open(os.path.join(path, name + ".enc"), "rb") as src:
        passphrase = derive(key, manifest["salt"], name)
        if not pipe(lambda out: openssl("-d", passphrase, src, out), consumer):
            raise Fail("BACKUP_DECRYPT", f"could not restore backup part {name}")


def read_part(path, manifest, key, name):
    with open(os.path.join(path, name + ".enc"), "rb") as src:
        proc = openssl("-d", derive(key, manifest["salt"], name), src, subprocess.PIPE)
        data = proc.communicate()[0]
    if proc.returncode != 0:
        raise Fail("BACKUP_DECRYPT", f"could not read backup part {name}")
    return data


def root_members(data):
    """Return checked (member, bytes) pairs from an install root archive."""
    out = []
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:") as tar:
        for member in tar:
            parts = [p for p in member.name.split("/") if p not in ("", ".")]
            if member.name.startswith("/") or ".." in parts or not (member.isfile() or member.isdir()):
                raise Fail("BACKUP_UNSAFE", "the install root archive holds an unsupported entry")
            out.append(("/".join(parts), member, tar.extractfile(member).read() if member.isfile() else None))
    names = {name for name, _, body in out if body is not None}
    missing = [name for name in REQUIRED if name not in names]
    if missing:
        raise Fail("BACKUP_INCOMPLETE", "the backup lacks " + ", ".join(missing))
    return out


def pack_root(root):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w", format=tarfile.PAX_FORMAT) as tar:
        for base, dirs, files in os.walk(root):
            dirs.sort()
            for entry in ([base] if base == root else []) + [os.path.join(base, n) for n in dirs + sorted(files)]:
                info = tar.gettarinfo(entry, arcname=os.path.relpath(entry, root))
                if not (info.isfile() or info.isdir()):
                    raise Fail("ROOT_UNSUPPORTED", f"{info.name} in the install root is not a plain file or directory")
                info.uname = info.gname = ""
                if info.isfile():
                    with open(entry, "rb") as fh:
                        tar.addfile(info, fh)
                else:
                    tar.addfile(info)
    return buf.getvalue()


def unpack_root(members, root):
    os.mkdir(root, 0o700)
    dirs = []
    for name, member, body in members:
        target = os.path.join(root, name) if name else root
        if body is None:
            if name:
                os.mkdir(target, 0o700)
            dirs.append((target, member))
            continue
        fd = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as fh:
            fh.write(body)
        set_owner(target, member)
        os.utime(target, (member.mtime, member.mtime))
    for target, member in reversed(dirs):
        set_owner(target, member)
    os.chmod(root, 0o700)


def set_owner(target, member):
    if os.geteuid() == 0:
        os.chown(target, member.uid, member.gid)
    os.chmod(target, member.mode & 0o777)


def rewrite_env(text, old_root, new_root, old_source, new_source):
    lines = []
    for line in text.splitlines():
        key, sep, value = line.partition("=")
        if sep and not line.startswith("#"):
            for old, new in ((old_root, new_root), (old_source, new_source)):
                if old and value.startswith(old + "/"):
                    value = new + value[len(old):]
                    break
        lines.append(key + sep + value)
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------- source and compatibility

def pg_catalog(source):
    catalog = {}
    for line in read_file(os.path.join(source, PG_DIR, "manifest.txt")).splitlines():
        line = line.strip()
        if line and not line.startswith("#"):
            name = line.split("|", 1)[0].strip()
            catalog[name.split("__")[0]] = sha256_file(os.path.join(source, PG_DIR, name))
    return catalog


def ch_catalog(source):
    return sorted(n for n in os.listdir(os.path.join(source, CH_DIR)) if re.match(r"V\d+__", n))


def fingerprint(source, files):
    digest = hashlib.sha256()
    for name in list(files) + ["scripts/install-one-node.sh"]:
        digest.update(sha256_file(os.path.join(source, name)).encode())
    digest.update(json.dumps([pg_catalog(source), ch_catalog(source)], sort_keys=True).encode())
    return digest.hexdigest()


def commit_of(source):
    if not os.path.exists(os.path.join(source, ".git")) or not shutil.which("git"):
        return "unknown"
    res = run(["git", "-c", f"safe.directory={source}", "-C", source, "rev-parse", "HEAD"], check=False)
    return res.stdout.strip() if res.returncode == 0 else "unknown"


def check_source(source):
    for name in BASE_FILES + ["scripts/install-one-node.sh", PG_DIR + "/manifest.txt", CH_DIR]:
        if not os.path.exists(os.path.join(source, name)):
            raise Fail("SOURCE_INVALID", f"{source} lacks {name}")


def image_version(image):
    repo, _, tag = image.split("@")[0].rpartition(":")
    if not repo or "/" in tag:
        return image.split("@")[0], ()
    return repo, tuple(int(n) for n in re.findall(r"\d+", tag))


def check_compatible(have, source, config):
    """Refuse a target that cannot run on the recorded data."""
    if have["arch"] != platform.machine():
        raise Fail("INCOMPATIBLE_ARCH", f"data is from {have['arch']}, this host is {platform.machine()}")
    target = pg_catalog(source)
    for version, checksum in sorted(have["pg_schema"].items()):
        if version not in target:
            raise Fail("DOWNGRADE_REFUSED", f"PostgreSQL migration {version} is applied but this source lacks it")
        if target[version] != checksum.lower():
            raise Fail("INCOMPATIBLE_SCHEMA", f"PostgreSQL migration {version} differs in this source")
    gone = sorted(set(have["ch_schema"]) - set(ch_catalog(source)))
    if gone:
        raise Fail("DOWNGRADE_REFUSED", f"this source lacks ClickHouse migration {gone[0]}")
    for service in STORES + ("keycloak",):
        old_repo, old = image_version(have["images"][service])
        new_repo, new = image_version(config["services"].get(service, {}).get("image", ""))
        width = 2 if service in ("clickhouse", "kafka") else 1
        if old_repo != new_repo or not old or not new:
            raise Fail("INCOMPATIBLE_IMAGE", f"the {service} image changed family")
        if service == "keycloak":
            if new < old:
                raise Fail("DOWNGRADE_REFUSED", "this source uses an older Keycloak")
        elif old[:width] != new[:width]:
            raise Fail("INCOMPATIBLE_IMAGE", f"moving {service} to another major version is not supported")
    kafka_env = config["services"]["kafka"].get("environment") or {}
    if have.get("kafka_legacy") and ("KAFKA_LOG_DIRS" in kafka_env or config["services"]["kafka"].get("entrypoint")):
        raise Fail("INCOMPATIBLE_KAFKA", "this source moves Kafka storage; that migration is a separate procedure")
    volumes = volume_map(config)
    for logical in have["volumes"]:
        if logical not in volumes:
            raise Fail("INCOMPATIBLE_VOLUMES", f"this source no longer uses volume {logical}")


# ---------------------------------------------------------------- docker

def volume_map(config):
    return {k: v.get("name", k) for k, v in (config.get("volumes") or {}).items()}


def is_cache(logical):
    return logical.endswith(CACHE_SUFFIX)


class Stack:
    def __init__(self, source, files, project, env_file):
        self.source, self.files, self.project, self.env_file = source, list(files), project, env_file

    def cmd(self, *args):
        cmd = ["docker", "compose", "-p", self.project, "--env-file", self.env_file]
        for name in self.files:
            cmd += ["-f", os.path.join(self.source, name)]
        return cmd + list(args)

    def env(self):
        return {**os.environ, **read_env(read_file(self.env_file))}

    def compose(self, *args, code="COMPOSE_FAILED", timeout=None):
        return run(self.cmd(*args), code=code, env=self.env(), timeout=timeout).stdout

    def config(self):
        return json.loads(self.compose("config", "--format", "json", code="COMPOSE_CONFIG"))

    def prepare_images(self, config):
        # A service may run an image that another one builds; no registry has it.
        built = {s["image"] for s in config["services"].values() if s.get("build")}
        for image in sorted({s["image"] for s in config["services"].values()} - built):
            if run(["docker", "image", "inspect", image], check=False).returncode != 0:
                docker("pull", "-q", image, code="IMAGE_PULL_FAILED")
        log("BUILD_STARTED")
        self.compose("build", code="BUILD_FAILED")


def containers(project):
    ids = docker("ps", "-aq", "--no-trunc", "--filter", f"label=com.docker.compose.project={project}").split()
    return json.loads(docker("inspect", *ids)) if ids else []


def service_of(container):
    return container["Config"]["Labels"]["com.docker.compose.service"]


def by_service(project):
    return {service_of(c): c for c in containers(project)
            if c["Config"]["Labels"].get("com.docker.compose.oneoff", "False") != "True"}


def existing_volumes():
    return set(docker("volume", "ls", "-q").split())


def helper(image, volume, script, readonly=False):
    mount = f"{volume}:/v" + (":ro" if readonly else "")
    return ["docker", "run", "--rm", "-i", "--network", "none", "--user", "0:0", "--pull", "never",
            "-v", mount, "--entrypoint", "sh", image, "-c", script]


def stop(group):
    # kafka-flow-topic only sleeps once its topic exists and ignores SIGTERM.
    for seconds, chosen in ((STOP_SECONDS, STORES), ("30", None), ("2", ("kafka-flow-topic",))):
        ids = [c["Id"] for c in group if c["State"]["Running"] and (
            service_of(c) in chosen if chosen else service_of(c) not in STORES + ("kafka-flow-topic",))]
        if ids:
            docker("stop", "-t", seconds, *ids, code="STOP_FAILED")


def remove_containers(project):
    found = containers(project)
    stop([c for c in found if service_of(c) not in STORES])
    stop(found)
    if found:
        docker("rm", "-f", "-v", *[c["Id"] for c in found], code="REMOVE_FAILED")
    for net in docker("network", "ls", "-q", "--filter", f"label=com.docker.compose.project={project}").split():
        docker("network", "rm", net, code="REMOVE_FAILED")


def is_healthy(container):
    state = container["State"]
    return state["Running"] and state.get("Health", {}).get("Status", "healthy") == "healthy"


def already_unhealthy(found):
    """Optional services that were unhealthy beforehand only have to be running afterwards."""
    return sorted(n for n, c in found.items() if c["State"]["Running"] and not is_healthy(c)
                  and n not in STORES + ("keycloak", "core", "ui"))


def wait_healthy(project, expected, limit, lenient=()):
    deadline = time.monotonic() + limit
    while True:
        found, waiting = by_service(project), []
        for service, one_shot in expected.items():
            c = found.get(service)
            if c is None:
                waiting.append(service)
                continue
            state = c["State"]
            if one_shot:
                if state["Status"] == "exited" and state["ExitCode"] != 0:
                    raise Fail("MIGRATION_FAILED", f"{service} exited {state['ExitCode']}")
                if state["Status"] != "exited":
                    waiting.append(service)
            elif not (state["Running"] if service in lenient else is_healthy(c)):
                waiting.append(service)
        if not waiting:
            return found
        if time.monotonic() > deadline:
            raise Fail("UNHEALTHY", "not healthy in time: " + ", ".join(sorted(waiting)))
        time.sleep(float(os.environ.get("PLATFORM_LIFECYCLE_POLL", "3")))


def expected_services(config):
    return {name: s.get("restart") == "no" for name, s in config["services"].items()}


def psql(container, db, sql):
    script = 'psql -XAtq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "${1:-$POSTGRES_DB}"'
    return run(["docker", "exec", "-i", container, "sh", "-c", script, "sh", db], data=sql,
               code="QUERY_FAILED").stdout.splitlines()


IDENTITY_QUERIES = {
    "tenant": ("", "select tenant_id from platform.tenant"),
    "subject": ("", "select subject_id from platform.platform_subject"),
    "mapping": ("", "select provider_instance_id||'/'||external_subject||'/'||subject_id from platform.identity_mapping"),
    "sensor": ("", "select sensor_id||'/'||extract(epoch from created_at) from platform.sensor"),
    "sensor_certificate": ("", "select credential_id||'/'||fingerprint_sha256 from platform.sensor_certificate_credential"),
    "keycloak_realm": ("keycloak", "select id from realm"),
    "keycloak_user": ("keycloak", "select id from user_entity"),
    "keycloak_client": ("keycloak", "select id from client"),
}


def identities(container):
    return {name: sorted(psql(container, db, sql)) for name, (db, sql) in IDENTITY_QUERIES.items()}


def pg_schema(container):
    return dict(row.split("|") for row in psql(container, "", "select version, checksum from platform.schema_history"))


def check_identities(before, after):
    for name, rows in before.items():
        lost = set(rows) - set(after.get(name, []))
        if lost:
            raise Fail("IDENTITY_CHANGED", f"{len(lost)} {name} identities were lost or re-created")


def secret_digests(root):
    out = {}
    for top in ("secrets", "certs", "admin/password", "keycloak-realm.json"):
        path = os.path.join(root, top)
        files = [path] if os.path.isfile(path) else [os.path.join(b, f) for b, _, fs in os.walk(path) for f in fs]
        for file in files:
            out[os.path.relpath(file, root)] = sha256_file(file)
    return out


def check_root_kept(before_digests, before_env, before_state, root):
    after = secret_digests(root)
    changed = [n for n, d in before_digests.items() if after.get(n) != d]
    env = read_env(read_file(os.path.join(root, "install.env")))
    changed += [k for k, v in before_env.items() if env.get(k) != v]
    state = read_kv(read_file(os.path.join(root, "state")))
    changed += [k for k, v in before_state.items() if state.get(k) != v]
    if changed:
        raise Fail("IDENTITY_CHANGED", "the upgrade changed " + ", ".join(sorted(changed)))


def run_installer(source, root, env, limit):
    child = {k: v for k, v in os.environ.items() if not k.startswith(("PLATFORM_INSTALL_", "COMPOSE_"))}
    child.update(PLATFORM_INSTALL_ROOT=root, PLATFORM_INSTALL_PROJECT=env["COMPOSE_PROJECT_NAME"],
                 PLATFORM_UI_HOST_PORT=env.get("PLATFORM_UI_HOST_PORT", "443"),
                 PLATFORM_LIFECYCLE_RUN=RUN_ID)
    os.umask(0o022)  # the installer expects the usual root umask
    try:
        proc = subprocess.Popen(["bash", os.path.join(source, "scripts/install-one-node.sh")], env=child,
                                stdin=subprocess.DEVNULL, stdout=2, start_new_session=True)
    finally:
        os.umask(0o077)
    try:
        code = proc.wait(timeout=limit)
    except BaseException as exc:
        os.killpg(proc.pid, signal.SIGKILL)
        proc.wait()
        if isinstance(exc, subprocess.TimeoutExpired):
            raise Fail("INSTALLER_TIMEOUT", f"the installer did not finish in {limit}s")
        raise
    if code != 0:
        raise Fail("INSTALLER_FAILED", f"the installer exited {code}")


# ---------------------------------------------------------------- operations

class Ctx:
    def __init__(self, args):
        self.args = args
        self.root = safe_path(os.environ.get("PLATFORM_INSTALL_ROOT", "/var/lib/platform-install"))
        self.home = self.root + "-lifecycle"
        self.journal_path = os.path.join(self.home, "upgrade.json")
        self.limit = int(os.environ.get("PLATFORM_LIFECYCLE_TIMEOUT", "900"))

    def journal(self):
        return json.loads(read_file(self.journal_path)) if os.path.exists(self.journal_path) else None

    def save(self, journal, status):
        journal["status"], journal["updated"] = status, now()
        write_private(self.journal_path, json.dumps(journal, indent=1))
        log("UPGRADE_STATE", status=status)

    def require_settled(self):
        journal = self.journal()
        if journal and journal["status"] in ("IN_PROGRESS", "ROLLBACK_FAILED", "ROLLING_BACK"):
            raise Fail("UPGRADE_UNFINISHED", "an earlier upgrade did not finish; run 'rollback'")

    def key(self, backup_dir):
        path = os.path.abspath(self.args.key_file)
        if inside(path, self.root) or inside(path, backup_dir):
            raise Fail("KEY_LOCATION", "keep the backup key outside the install root and the backup directory")
        return load_key(path)


def running_install(ctx):
    for name in REQUIRED:
        if not os.path.isfile(os.path.join(ctx.root, name)):
            raise Fail("NOT_INSTALLED", f"{ctx.root}/{name} is missing")
    env = read_env(read_file(os.path.join(ctx.root, "install.env")))
    project = env.get("COMPOSE_PROJECT_NAME", "")
    if not project or not env.get("PLATFORM_INSTALL_CERT_DIR", "").startswith(ctx.root + "/"):
        raise Fail("NOT_INSTALLED", "install.env does not describe this install root")
    found = by_service(project)
    for service in STORES + ("keycloak", "core"):
        if service not in found or not found[service]["State"]["Running"]:
            raise Fail("NOT_RUNNING", f"{service} is not running; start the install first")
    labels = found["core"]["Config"]["Labels"]
    source = os.path.realpath(labels["com.docker.compose.project.working_dir"])
    files = [os.path.relpath(os.path.realpath(f), source)
             for f in labels["com.docker.compose.project.config_files"].split(",")]
    check_source(source)
    stack = Stack(source, files, project, os.path.join(ctx.root, "install.env"))
    config = stack.config()
    volumes = {}
    scratch = set()
    for c in found.values():
        for m in c.get("Mounts", []):
            if m["Type"] == "bind" and m.get("RW") and not inside(m["Source"], ctx.root):
                raise Fail("UNCOVERED_DATA", f"{service_of(c)} writes to {m['Source']}, outside the install root")
            if m["Type"] == "volume":
                volumes[m["Name"]] = service_of(c)
                # The Kafka image declares these volumes itself. Kafka's log directory is a named volume.
                if m.get("Destination") in KAFKA_SCRATCH:
                    scratch.add(m["Name"])
    mapped = volume_map(config)
    for name in sorted(set(volumes) - set(mapped.values())):
        if name not in scratch or not re.fullmatch(r"[0-9a-f]{64}", name):
            raise Fail("UNCOVERED_DATA", "unnamed data volume in use by " + volumes[name])
    return stack, config, found


def describe(stack, config, found):
    pg = found["postgres"]["Id"]
    legacy = kafka_legacy_size(found["kafka"]["Id"])
    return {
        "kafka_legacy": legacy is not None,
        "kafka_legacy_bytes": legacy or 0,
        "arch": platform.machine(),
        "project": stack.project,
        "source": stack.source,
        "commit": commit_of(stack.source),
        "fingerprint": fingerprint(stack.source, stack.files),
        "compose_files": stack.files,
        "pg_schema": pg_schema(pg),
        "ch_schema": ch_catalog(stack.source),
        "images": {name: c["Config"]["Image"] for name, c in found.items()},
        "unhealthy_before": already_unhealthy(found),
        "volumes": {k: v for k, v in volume_map(config).items() if not is_cache(k)},
    }


def kafka_legacy_size(container):
    res = run(["docker", "exec", container, "sh", "-c",
               f"if [ -f {KAFKA_LEGACY}/meta.properties ]; then du -sk {KAFKA_LEGACY}; fi"], code="SIZE_FAILED")
    return int(res.stdout.split()[0]) * 1024 if res.stdout.strip() else None


def backup_size(ctx, manifest):
    image = manifest["images"]["postgres"]
    total = manifest.get("kafka_legacy_bytes") or 0
    for name in manifest["volumes"].values():
        total += int(run(helper(image, name, "du -sk /v", True), code="SIZE_FAILED").stdout.split()[0]) * 1024
    return total


def take_backup(ctx, stack, found, manifest, dest, key):
    """Stop everything, copy it, and leave it stopped. Returns (path, identities)."""
    size = backup_size(ctx, manifest)
    need_space(dest, size)
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    final = os.path.join(dest, f"platform-backup-{stamp}-{secrets.token_hex(3)}")
    work = tempfile.mkdtemp(prefix=".partial-", dir=dest)
    try:
        log("STOPPING")
        stop([c for n, c in found.items() if n not in STORES])
        pg = found["postgres"]["Id"]
        ids = identities(pg)
        manifest = dict(manifest, format=FORMAT, cipher=CIPHER, created=now(), install_root=ctx.root,
                        salt=secrets.token_hex(16), data_bytes=size, pg_schema=pg_schema(pg), parts={})
        stop([found[n] for n in STORES])
        for name, c in by_service(stack.project).items():
            if c["State"]["Running"]:
                raise Fail("STOP_FAILED", f"{name} is still running")
            if name in STORES and c["State"]["ExitCode"] == 137:
                raise Fail("STOP_UNCLEAN", f"{name} had to be killed; no backup was taken")

        def add(name, producer, **extra):
            file = os.path.join(work, name + ".enc")
            with open(file, "wb") as out:
                passphrase = derive(key, manifest["salt"], name)
                if not pipe(producer, lambda src: openssl("-e", passphrase, src, out)):
                    raise Fail("BACKUP_WRITE", f"could not write backup part {name}")
                out.flush()
                os.fsync(out.fileno())
            manifest["parts"][name] = {"sha256": sha256_file(file), "bytes": os.path.getsize(file), **extra}

        def add_bytes(name, data):
            file = os.path.join(work, name + ".enc")
            with open(file, "wb") as out:
                proc = openssl("-e", derive(key, manifest["salt"], name), subprocess.PIPE, out)
                proc.communicate(data)
                out.flush()
                os.fsync(out.fileno())
            if proc.returncode != 0:
                raise Fail("BACKUP_WRITE", f"could not write backup part {name}")
            manifest["parts"][name] = {"sha256": sha256_file(file), "bytes": os.path.getsize(file)}

        add_bytes("install-root", pack_root(ctx.root))
        add_bytes("identities", json.dumps(ids).encode())
        for index, (logical, name) in enumerate(sorted(manifest["volumes"].items())):
            log("COPYING", volume=logical)
            cmd = helper(manifest["images"]["postgres"], name, "set -o pipefail; tar -C /v -cf - . | gzip -1", True)
            add(f"volume-{index}", lambda out: subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=out),
                volume=logical)
        if manifest["kafka_legacy"]:
            log("COPYING", volume="kafka-container-logs")
            cmd = ["bash", "-o", "pipefail", "-c", 'docker cp -a "$0:$1" - | gzip -1', found["kafka"]["Id"], KAFKA_LEGACY]
            add("kafka-logs", lambda out: subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=out), kafka=True)
        write_private(os.path.join(work, "manifest.json"), json.dumps(seal(manifest, key), indent=1))
        verify_backup(work, key)
        os.rename(work, final)
    except BaseException:
        shutil.rmtree(work, ignore_errors=True)
        raise
    log("BACKUP_WRITTEN", path=final)
    return final, ids


def verify_backup(path, key):
    manifest = open_backup(path, key)
    root_members(read_part(path, manifest, key, "install-root"))
    for name, part in manifest["parts"].items():
        if "volume" in part or part.get("kafka"):
            decrypt_to(path, manifest, key, name,
                       lambda src: subprocess.Popen(["gzip", "-t"], stdin=src, stderr=subprocess.DEVNULL))
    return manifest


def restart(found):
    """Start the containers that were running before a backup, stores first."""
    order = [found[n] for n in STORES] + [found[n] for n in ("keycloak", "core") if n in found]
    order += [c for c in found.values() if c not in order]
    for c in order:
        if c["State"]["Running"]:
            docker("start", c["Id"], code="START_FAILED")


def resume(ctx, stack, found):
    log("RESTARTING")
    restart(found)
    wait_healthy(stack.project, {n: False for n, c in found.items() if c["State"]["Running"]}, ctx.limit,
                 already_unhealthy(found))


def target_files(manifest, source):
    files = list(BASE_FILES)
    for name in manifest["compose_files"]:
        if name not in files:
            if name.startswith("..") or not os.path.isfile(os.path.join(source, name)):
                raise Fail("INCOMPATIBLE_SOURCE", f"this source lacks the Compose file {name}")
            files.append(name)
    return files


def plan_restore(ctx, path, key, source, files=None):
    """Validate a backup against a target source without changing the host."""
    check_source(source)
    manifest = open_backup(path, key)
    members = root_members(read_part(path, manifest, key, "install-root"))
    original = next(body for name, _, body in members if name == "install.env").decode()
    read_env(original)
    env_text = rewrite_env(original, manifest["install_root"], ctx.root, manifest["source"], source)
    env = read_env(env_text)
    if env.get("COMPOSE_PROJECT_NAME") != manifest["project"]:
        raise Fail("BACKUP_FORMAT", "the backup names two different projects")
    with tempfile.TemporaryDirectory(dir=ctx.home) as tmp:
        write_private(os.path.join(tmp, "env"), env_text)
        stack = Stack(source, files or target_files(manifest, source), manifest["project"], os.path.join(tmp, "env"))
        config = stack.config()
        check_compatible(manifest, source, config)
        if ctx.args.command == "restore":
            check_clean(ctx, manifest, config)
            need_space(docker_root(ctx), manifest["data_bytes"])
            stack.prepare_images(config)
    return manifest, members, env_text, config, stack.files


def docker_root(ctx):
    path = docker("info", "--format", "{{.DockerRootDir}}").strip()
    return path if os.path.isdir(path) else ctx.home


def check_clean(ctx, manifest, config):
    if os.path.lexists(ctx.root) and (os.path.islink(ctx.root) or not os.path.isdir(ctx.root) or os.listdir(ctx.root)):
        raise Fail("TARGET_NOT_CLEAN", f"{ctx.root} already exists")
    if containers(manifest["project"]):
        raise Fail("TARGET_NOT_CLEAN", f"containers of project {manifest['project']} already exist")
    taken = set(volume_map(config).values()) & existing_volumes()
    if taken:
        raise Fail("TARGET_NOT_CLEAN", "data volume already exists: " + sorted(taken)[0])
    names = set(docker("ps", "-a", "--format", "{{.Names}}").split())
    clash = {s.get("container_name") for s in config["services"].values()} & names
    if clash:
        raise Fail("TARGET_NOT_CLEAN", "container name already in use: " + sorted(clash)[0])


def place_kafka_logs(path, key, manifest, stack):
    """Create the broker container and put its data back before anything starts it."""
    if not manifest.get("kafka_legacy"):
        return
    stack.compose("create", "--no-build", "--pull", "never", "kafka", code="START_FAILED")
    container = by_service(stack.project)["kafka"]["Id"]
    log("RESTORING", volume="kafka-container-logs")
    cmd = ["bash", "-o", "pipefail", "-c", 'gzip -dc | docker cp -a - "$0:/tmp"', container]
    decrypt_to(path, manifest, key, "kafka-logs",
               lambda src: subprocess.Popen(cmd, stdin=src, stdout=subprocess.DEVNULL))


def write_data(ctx, path, key, manifest, members, env_text, config, created):
    if os.path.isdir(ctx.root):
        os.rmdir(ctx.root)
    created["root"] = True
    unpack_root(members, ctx.root)
    write_private(os.path.join(ctx.root, "install.env"), env_text)
    volumes = volume_map(config)
    image = config["services"]["postgres"]["image"]
    for part, info in sorted(manifest["parts"].items()):
        logical = info.get("volume")
        if not logical:
            continue
        name = volumes[logical]
        docker("volume", "create", "--label", f"com.docker.compose.project={manifest['project']}",
               "--label", f"com.docker.compose.volume={logical}", name, code="VOLUME_FAILED")
        created["volumes"].append(name)
        log("RESTORING", volume=logical)
        cmd = helper(image, name, "set -o pipefail; gzip -dc | tar -C /v -xpf -")
        decrypt_to(path, manifest, key, part,
                   lambda src: subprocess.Popen(cmd, stdin=src, stdout=subprocess.DEVNULL))


def check_started(ctx, project, config, ids, source, manifest):
    lenient = manifest.get("unhealthy_before", [])
    found = wait_healthy(project, expected_services(config), ctx.limit, lenient)
    still = [n for n in lenient if n in found and not is_healthy(found[n])]
    if still:
        log("STILL_UNHEALTHY", services=still, note="these were unhealthy before the backup")
    pg = found["postgres"]["Id"]
    check_identities(ids, identities(pg))
    missing = set(pg_catalog(source)) - set(pg_schema(pg))
    if missing:
        raise Fail("MIGRATION_MISSING", "migrations not applied: " + ", ".join(sorted(missing)))


def cmd_keygen(ctx):
    path = os.path.abspath(ctx.args.key_file)
    if inside(path, ctx.root):
        raise Fail("KEY_LOCATION", "keep the backup key outside the install root")
    os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o400)
    except FileExistsError:
        raise Fail("KEY_EXISTS", f"{path} already exists and was kept")
    with os.fdopen(fd, "w") as fh:
        fh.write(secrets.token_hex(32) + "\n")
    log("KEY_CREATED", path=path, note="store a copy away from this host; backups cannot be read without it")


def backup_dest(ctx):
    dest = safe_path(ctx.args.backup_dir)
    if inside(dest, ctx.root) or inside(ctx.root, dest) or inside(dest, SOURCE):
        raise Fail("BACKUP_LOCATION", "keep backups outside the install root and the source tree")
    return dest


def cmd_backup(ctx):
    ctx.require_settled()
    dest = backup_dest(ctx)
    key = ctx.key(dest)
    stack, config, found = running_install(ctx)
    manifest = describe(stack, config, found)
    private_dir(dest)
    try:
        path, _ = take_backup(ctx, stack, found, manifest, dest, key)
    except BaseException:
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        raise
    finally:
        resume(ctx, stack, found)
    print(path)


def cmd_verify(ctx):
    manifest = verify_backup(os.path.abspath(ctx.args.backup), load_key(os.path.abspath(ctx.args.key_file)))
    log("BACKUP_VERIFIED", created=manifest["created"], commit=manifest["commit"],
        pg_schema=max(manifest["pg_schema"], default="none"), volumes=sorted(manifest["volumes"]))


def cmd_restore(ctx):
    ctx.require_settled()
    path = os.path.abspath(ctx.args.backup)
    key = load_key(os.path.abspath(ctx.args.key_file))
    manifest, members, env_text, config, files = plan_restore(ctx, path, key, SOURCE)
    ids = json.loads(read_part(path, manifest, key, "identities"))
    created = {"root": False, "volumes": []}
    try:
        write_data(ctx, path, key, manifest, members, env_text, config, created)
        place_kafka_logs(path, key, manifest,
                         Stack(SOURCE, files, manifest["project"], os.path.join(ctx.root, "install.env")))
        run_installer(SOURCE, ctx.root, read_env(env_text), ctx.limit)
        check_started(ctx, manifest["project"], config, ids, SOURCE, manifest)
    except BaseException:
        log("RESTORE_FAILED", action="removing what this restore created; the backup is unchanged")
        remove_containers(manifest["project"])
        for name in set(created["volumes"]) | (set(volume_map(config).values()) & existing_volumes()):
            docker("volume", "rm", name, code="VOLUME_FAILED")
        if created["root"]:
            shutil.rmtree(ctx.root, ignore_errors=True)
        raise
    if ctx.journal():
        os.replace(ctx.journal_path, ctx.journal_path + ".superseded")
    log("RESTORE_DONE", backup_created=manifest["created"])


def retag(images):
    for ref, saved in images.items():
        docker("tag", saved, ref, code="IMAGE_MISSING")


def drop_saved(journal):
    for saved in journal.get("saved_images", {}).values():
        run(["docker", "image", "rm", saved], check=False)
    if journal.get("saved_source"):
        shutil.rmtree(journal["saved_source"], ignore_errors=True)


def cmd_upgrade(ctx):
    ctx.require_settled()
    dest = backup_dest(ctx)
    key = ctx.key(dest)
    check_source(SOURCE)
    stack, config, found = running_install(ctx)
    if inside(SOURCE, stack.source) or inside(stack.source, SOURCE):
        raise Fail("SAME_SOURCE", "run the upgrade from a separate checkout of the new version")
    manifest = describe(stack, config, found)
    files = target_files(manifest, SOURCE)
    target = Stack(SOURCE, files, stack.project, stack.env_file)
    new_config = target.config()
    check_compatible(manifest, SOURCE, new_config)
    if any(volume_map(new_config)[k] != v for k, v in manifest["volumes"].items()):
        raise Fail("INCOMPATIBLE_VOLUMES", "this source renames a data volume")
    private_dir(dest)
    need_space(dest, backup_size(ctx, manifest))

    saved_source = os.path.join(ctx.home, f"source-{RUN_ID}")
    shutil.copytree(stack.source, saved_source, symlinks=True,
                    ignore=shutil.ignore_patterns(".git", "node_modules", "__pycache__"))
    journal = {"project": stack.project, "from": manifest["commit"], "to": commit_of(SOURCE),
               "from_source": stack.source, "from_fingerprint": manifest["fingerprint"], "to_source": SOURCE,
               "saved_source": saved_source, "files": stack.files, "saved_images": {},
               "volumes": sorted(set(volume_map(config).values()) | set(volume_map(new_config).values()))}
    try:
        built = {s.get("image") for s in config["services"].values() if s.get("build")}
        for c in found.values():
            ref = c["Config"]["Image"]
            if ref not in built or ref in journal["saved_images"]:
                continue
            repo = ref.rpartition(":")[0] if ":" in ref.rsplit("/", 1)[-1] else ref
            saved = f"{repo}:rollback-{RUN_ID}"
            docker("tag", c["Image"], saved, code="IMAGE_MISSING")
            journal["saved_images"][ref] = saved
        target.prepare_images(new_config)
    except BaseException:
        retag(journal["saved_images"])
        drop_saved(journal)
        raise
    try:
        path, ids = take_backup(ctx, stack, found, manifest, dest, key)
    except BaseException:
        retag(journal["saved_images"])
        drop_saved(journal)
        resume(ctx, stack, found)
        raise

    previous = ctx.journal()
    journal["backup"] = path
    ctx.save(journal, "IN_PROGRESS")
    if previous:
        drop_saved(previous)
    try:
        env_file = os.path.join(ctx.root, "install.env")
        env_text = rewrite_env(read_file(env_file), ctx.root, ctx.root, stack.source, SOURCE)
        write_private(env_file, env_text)
        env = read_env(env_text)
        digests, state = secret_digests(ctx.root), read_kv(read_file(os.path.join(ctx.root, "state")))
        remove_containers(stack.project)
        if new_config["services"]["keycloak"]["image"] != manifest["images"]["keycloak"]:
            for logical, name in volume_map(config).items():
                if is_cache(logical):
                    docker("volume", "rm", name, code="VOLUME_FAILED")
        place_kafka_logs(path, key, open_backup(path, key), target)
        run_installer(SOURCE, ctx.root, env, ctx.limit)
        check_started(ctx, stack.project, new_config, ids, SOURCE, manifest)
        check_root_kept(digests, env, state, ctx.root)
    except BaseException as exc:
        log("UPGRADE_FAILED", code=getattr(exc, "code", type(exc).__name__), detail=str(exc))
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        rollback(ctx, journal, key)
        raise Fail("UPGRADE_ROLLED_BACK", f"the upgrade failed and the previous version is running again ({path})")
    ctx.save(journal, "DONE")
    log("UPGRADE_DONE", backup=path, **{"from": journal["from"], "to": journal["to"]})


def rollback(ctx, journal, key):
    path = journal["backup"]
    source = journal["from_source"]
    try:
        intact = os.path.isdir(source) and fingerprint(source, journal["files"]) == journal["from_fingerprint"]
    except OSError:
        intact = False
    if not intact:
        source = journal["saved_source"]
    for saved in journal["saved_images"].values():
        docker("image", "inspect", saved, code="IMAGE_MISSING")
    manifest, members, env_text, config, files = plan_restore(ctx, path, key, source, journal["files"])
    ids = json.loads(read_part(path, manifest, key, "identities"))
    ctx.save(journal, "ROLLING_BACK")
    try:
        remove_containers(journal["project"])
        for name in sorted(set(journal["volumes"]) & existing_volumes()):
            docker("volume", "rm", name, code="VOLUME_FAILED")
        if os.path.isdir(ctx.root):
            shutil.rmtree(ctx.root)
        retag(journal["saved_images"])
        write_data(ctx, path, key, manifest, members, env_text, config, {"root": False, "volumes": []})
        stack = Stack(source, files, journal["project"], os.path.join(ctx.root, "install.env"))
        place_kafka_logs(path, key, manifest, stack)
        stack.compose("up", "-d", "--no-build", "--pull", "never", code="START_FAILED", timeout=ctx.limit)
        check_started(ctx, journal["project"], config, ids, source, manifest)
    except BaseException as exc:
        ctx.save(journal, "ROLLBACK_FAILED")
        raise Fail("ROLLBACK_FAILED", f"{exc}; fix the cause and run 'rollback' again. Backup: {path}")
    ctx.save(journal, "ROLLED_BACK")
    log("ROLLBACK_DONE", source=source)


def cmd_rollback(ctx):
    journal = ctx.journal()
    if not journal or journal["status"] == "ROLLED_BACK":
        raise Fail("NO_UPGRADE", "there is no upgrade to roll back")
    if journal["status"] == "DONE" and not ctx.args.discard_changes:
        raise Fail("CONFIRM_REQUIRED", "rolling back loses data written since the upgrade; add --discard-changes")
    rollback(ctx, journal, load_key(os.path.abspath(ctx.args.key_file)))


def cmd_status(ctx):
    journal = ctx.journal() or {"status": "NONE"}
    print(json.dumps({k: journal.get(k) for k in ("status", "updated", "from", "to", "from_source", "to_source",
                                                  "backup")}, indent=1))


def interrupted(signum, _frame):
    raise Fail("INTERRUPTED", f"stopped by signal {signum}")


def main(argv=None):
    global AUDIT
    parser = argparse.ArgumentParser(description="Backup, restore, upgrade and rollback for the one-node install.")
    sub = parser.add_subparsers(dest="command", required=True)
    for name, text in (("keygen", "create a backup key"), ("backup", "take an encrypted backup"),
                       ("verify", "check a backup without restoring it"),
                       ("restore", "restore a backup onto a clean host"),
                       ("upgrade", "upgrade the running install to this source tree"),
                       ("rollback", "return to the version before the last upgrade"),
                       ("status", "show the last upgrade")):
        p = sub.add_parser(name, help=text)
        if name != "status":
            p.add_argument("--key-file", default=os.environ.get("PLATFORM_BACKUP_KEY_FILE",
                                                                "/etc/platform-backup/backup.key"))
        if name in ("backup", "upgrade"):
            p.add_argument("--backup-dir", default=os.environ.get("PLATFORM_BACKUP_DIR", "/var/backups/platform-install"))
        if name in ("verify", "restore"):
            p.add_argument("backup")
        if name == "rollback":
            p.add_argument("--discard-changes", action="store_true")
    args = parser.parse_args(argv)
    os.umask(0o077)
    signal.signal(signal.SIGTERM, interrupted)
    try:
        if os.geteuid() != 0 and os.environ.get("PLATFORM_INSTALL_TEST") != "1":
            raise Fail("ROOT_REQUIRED", "run this as root")
        for tool in ("openssl", "gzip") + (() if args.command in ("keygen", "verify", "status") else ("docker",)):
            if not shutil.which(tool):
                raise Fail("TOOL_MISSING", f"required command not found: {tool}")
        ctx = Ctx(args)
        if args.command not in ("keygen", "verify"):
            private_dir(ctx.home)
            lock = open(os.path.join(ctx.home, "lock"), "w")
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError:
                raise Fail("BUSY", "another backup, restore or upgrade is running")
            AUDIT = os.path.join(ctx.home, "lifecycle.log")
        globals()["cmd_" + args.command](ctx)
        return 0
    except Fail as exc:
        log("ERROR", code=exc.code, detail=str(exc))
        return 1
    except KeyboardInterrupt:
        log("ERROR", code="INTERRUPTED", detail="interrupted")
        return 130
    except OSError as exc:
        log("ERROR", code="OS_ERROR", detail=str(exc))
        return 1


if __name__ == "__main__":
    sys.exit(main())
