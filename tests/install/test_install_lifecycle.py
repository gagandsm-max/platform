"""Checks for scripts/install-one-node-lifecycle.py against a fake docker. Starts no containers."""
import contextlib
import hashlib
import importlib.util
import io
import json
import os
import runpy
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import types
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
TOOL = os.path.join(HERE, "..", "..", "scripts", "install-one-node-lifecycle.py")
INSTALLER = os.path.join(HERE, "..", "..", "scripts", "install-one-node.sh")
PG = "core/src/main/resources/db/migrations"
CH = "deploy/docker/clickhouse/migrations"

FAKE_INSTALLER = r'''#!/usr/bin/env bash
set -e
src="$(cd "$(dirname "$0")/.." && pwd)"
root="$PLATFORM_INSTALL_ROOT"
test -f "$root/secrets/secret.key"
grep -q "PLATFORM_INSTALL_VALKEY_START=$src/" "$root/install.env"
grep -q "PLATFORM_INSTALL_CERT_DIR=$root/certs" "$root/install.env"
test "$PLATFORM_UI_HOST_PORT" = 8443
docker compose -p t --env-file "$root/install.env" -f "$src/compose.yaml" \
  -f "$src/deploy/install/compose.install.yaml" up -d
if grep -q '"fail": "installer"' "$src/compose.yaml"; then echo broken > "$root/ui.conf"; exit 1; fi
if grep -q '"fail": "secret"' "$src/compose.yaml"; then chmod 600 "$root/secrets/secret.key"; echo other > "$root/secrets/secret.key"; fi
'''


def put(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as fh:
        fh.write(text)


def get(path):
    with open(path) as fh:
        return fh.read()


REAL_RUN, REAL_POPEN = subprocess.run, subprocess.Popen


def fake_docker(cmd, data=None, **_):
    """Run the fake docker inside this process; hundreds of interpreter starts are slow."""
    out = io.StringIO()
    with mock.patch.object(sys, "argv", list(cmd)), mock.patch.object(sys, "stdin", io.StringIO(data or "")), \
            contextlib.redirect_stdout(out):
        try:
            runpy.run_path(os.path.join(HERE, "fake_docker.py"))
            code = 0
        except SystemExit as exc:
            code = exc.code
    return subprocess.CompletedProcess(cmd, code, out.getvalue(), "")


def fast_run(cmd, input=None, **kw):
    if cmd[0] == "docker" and cmd[1] != "run":
        return fake_docker(cmd, input)
    return REAL_RUN(cmd, input=input, **kw)


def fast_popen(cmd, **kw):
    if cmd[0] == "docker" and cmd[1] == "run":
        volume = cmd[cmd.index("-v") + 1].split(":")[0]
        cmd = ["bash", "-c", cmd[-1].replace("/v", os.path.join(os.environ["FAKE_DOCKER"], "vol", volume))]
    return REAL_POPEN(cmd, **kw)


class Lifecycle(unittest.TestCase):
    def setUp(self):
        self.tmp = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp)
        self.fake = os.path.join(self.tmp, "fake")
        os.makedirs(self.fake + "/vol/t_pg_data")
        os.makedirs(self.fake + "/vol/t_ch_data")
        os.makedirs(self.tmp + "/bin")
        shutil.copy(os.path.join(HERE, "fake_docker.py"), self.tmp + "/bin/docker")
        os.chmod(self.tmp + "/bin/docker", 0o755)
        put(self.fake + "/state.json", json.dumps({"containers": {}, "images": {"platform-core:dev": "id-old"}}))
        put(self.fake + "/vol/t_pg_data/ids", "admin-1\n")
        put(self.fake + "/vol/t_ch_data/rows", "metric-1\n")
        put(self.fake + "/klog", "offset-7\n")
        self.root, self.key, self.backups = self.tmp + "/root", self.tmp + "/keys/k", self.tmp + "/backups"
        self.old = self.source("old", ["V001"])
        self.new = self.source("new", ["V001", "V002"])
        for name in ("secrets/secret.key", "certs/ca.crt", "certs/ca.key", "admin/password", "ui.conf"):
            put(f"{self.root}/{name}", "s3cret-" + name)
        os.chmod(self.root + "/secrets/secret.key", 0o400)
        put(self.root + "/state", "admin_subject=admin-1\n")
        put(self.root + "/install.env", f"COMPOSE_PROJECT_NAME=t\nPLATFORM_UI_HOST_PORT=8443\n"
            f"POSTGRES_PASSWORD=s3cretpw\nPLATFORM_INSTALL_CERT_DIR={self.root}/certs\n"
            f"PLATFORM_INSTALL_VALKEY_START={self.old}/deploy/install/valkey-start.sh\n")
        self.env = {"PATH": self.tmp + "/bin:" + os.environ["PATH"], "FAKE_DOCKER": self.fake,
                    "PLATFORM_INSTALL_ROOT": self.root, "PLATFORM_INSTALL_TEST": "1",
                    "PLATFORM_BACKUP_KEY_FILE": self.key, "PLATFORM_BACKUP_DIR": self.backups,
                    "PLATFORM_LIFECYCLE_TIMEOUT": "5", "PLATFORM_LIFECYCLE_POLL": "0.1",
                    "PLATFORM_LIFECYCLE_TEST_USED": "0"}
        subprocess.run(["bash", self.old + "/scripts/install-one-node.sh"], check=True,
                       env=dict(self.env, PLATFORM_UI_HOST_PORT="8443"))
        self.ok("keygen")

    def source(self, name, versions, **extra):
        src = f"{self.tmp}/{name}"
        put(src + "/scripts/install-one-node.sh", FAKE_INSTALLER)
        shutil.copy(TOOL, src + "/scripts/tool.py")
        put(src + "/deploy/install/compose.install.yaml", "")
        put(src + f"/{CH}/V002__a.sh", "")
        schema = {}
        for v in versions:
            put(src + f"/{PG}/{v}__m.sql", v)
            schema[v] = hashlib.sha256(v.encode()).hexdigest()
        put(src + f"/{PG}/manifest.txt", "".join(f"{v}__m.sql|m\n" for v in versions))
        put(src + "/compose.yaml", json.dumps({"version": name, "schema": schema, **extra}))
        return src

    def tool(self, *args, src=None, **env):
        spec = importlib.util.spec_from_file_location("lifecycle", (src or self.old) + "/scripts/tool.py")
        tool = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(tool)
        out, err = io.StringIO(), io.StringIO()
        shim = types.SimpleNamespace(**{**vars(subprocess), "run": fast_run, "Popen": fast_popen})
        tool.subprocess = shim
        umask, handler = os.umask(0o022), signal.getsignal(signal.SIGTERM)
        interrupt = signal.getsignal(signal.SIGINT)
        try:
            with mock.patch.dict(os.environ, {**self.env, **env}, clear=True), \
                    contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                code = tool.main(list(args))
        finally:
            os.umask(umask)
            signal.signal(signal.SIGTERM, handler)
            signal.signal(signal.SIGINT, interrupt)
        return subprocess.CompletedProcess(args, code, out.getvalue(), err.getvalue())

    def ok(self, *args, **kw):
        res = self.tool(*args, **kw)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertNotIn("s3cret", res.stdout + res.stderr)
        return res.stdout.strip()

    def refused(self, code, *args, **kw):
        res = self.tool(*args, **kw)
        self.assertNotEqual(res.returncode, 0, res.stderr)
        self.assertIn(f'"code": "{code}"', res.stderr)

    def state(self):
        return json.loads(get(self.fake + "/state.json"))

    def core(self):
        return self.state()["containers"]["core"]["image_id"]

    def wipe(self):
        st = self.state()
        st["containers"] = {}
        put(self.fake + "/state.json", json.dumps(st))
        shutil.rmtree(self.fake + "/vol")
        os.mkdir(self.fake + "/vol")
        shutil.rmtree(self.root)
        os.remove(self.fake + "/klog")

    def test_backup_is_private_and_encrypted(self):
        path = self.ok("backup")
        self.assertEqual(stat.S_IMODE(os.stat(self.key).st_mode), 0o400)
        for d in (self.backups, path):
            self.assertEqual(stat.S_IMODE(os.stat(d).st_mode), 0o700)
        for name in os.listdir(path):
            self.assertEqual(stat.S_IMODE(os.stat(f"{path}/{name}").st_mode), 0o600)
            with open(f"{path}/{name}", "rb") as fh:
                body = fh.read()
            for needle in (b"s3cret", b"metric-1", b"admin-1"):
                self.assertNotIn(needle, body)
        self.assertTrue(self.state()["containers"]["core"]["running"])
        self.ok("verify", path)
        self.refused("KEY_EXISTS", "keygen")

    def test_image_built_by_another_service_is_never_pulled(self):
        spec = importlib.util.spec_from_file_location(
            "lifecycle_images", os.path.join(HERE, "..", "..", "scripts", "install-one-node-lifecycle.py"))
        lifecycle = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lifecycle)
        pulled, builds = [], []
        stack = lifecycle.Stack.__new__(lifecycle.Stack)
        stack.compose = lambda *args, **kw: builds.append(args)
        config = {"services": {"sensor-net": {"image": "platform-sensor:dev", "build": {"context": "."}},
                               "sensor-infra": {"image": "platform-sensor:dev"},
                               "kafka": {"image": "apache/kafka:3.8.0"}}}
        with mock.patch.object(lifecycle, "run", return_value=subprocess.CompletedProcess([], 1, "", "")), \
                mock.patch.object(lifecycle, "docker", side_effect=lambda *args, **kw: pulled.append(args[-1])):
            stack.prepare_images(config)
        self.assertEqual(pulled, ["apache/kafka:3.8.0"])
        self.assertEqual(builds, [("build",)])

    def test_restore_to_clean_host_at_new_path(self):
        path = self.ok("backup")
        self.refused("TARGET_NOT_CLEAN", "restore", path)
        self.wipe()
        other = self.tmp + "/other"
        self.ok("restore", path, PLATFORM_INSTALL_ROOT=other)
        self.assertEqual(get(other + "/secrets/secret.key"), "s3cret-secrets/secret.key")
        self.assertEqual(stat.S_IMODE(os.stat(other + "/secrets/secret.key").st_mode), 0o400)
        self.assertEqual(get(self.fake + "/vol/t_ch_data/rows"), "metric-1\n")
        self.assertEqual(get(self.fake + "/klog"), "offset-7\n")

    def test_bad_backups_change_nothing(self):
        path = self.ok("backup")
        self.wipe()
        self.ok("keygen", PLATFORM_BACKUP_KEY_FILE=self.tmp + "/k2")
        self.refused("BACKUP_AUTH", "restore", path, PLATFORM_BACKUP_KEY_FILE=self.tmp + "/k2")
        older = self.source("older", ["V001"])
        os.remove(older + f"/{CH}/V002__a.sh")
        self.refused("DOWNGRADE_REFUSED", "restore", path, src=older)
        with open(path + "/volume-0.enc", "r+b") as fh:
            fh.seek(40)
            byte = fh.read(1)
            fh.seek(40)
            fh.write(bytes([byte[0] ^ 1]))
        self.refused("BACKUP_CORRUPT", "restore", path)
        self.assertFalse(os.path.exists(self.root))
        self.assertEqual(os.listdir(self.fake + "/vol"), [])

    def test_failed_restore_cleans_up(self):
        path = self.ok("backup")
        self.wipe()
        bad = self.source("bad", ["V001"], fail="installer")
        self.refused("INSTALLER_FAILED", "restore", path, src=bad)
        self.assertFalse(os.path.exists(self.root))
        self.assertEqual(os.listdir(self.fake + "/vol"), [])
        self.assertEqual(self.state()["containers"], {})
        self.ok("restore", path)

    def test_preconditions(self):
        os.chmod(self.key, 0o644)
        self.refused("KEY_NOT_PRIVATE", "backup")
        os.chmod(self.key, 0o400)
        self.refused("KEY_LOCATION", "backup", PLATFORM_BACKUP_DIR=self.tmp + "/keys")
        self.refused("DISK_SPACE", "backup", PLATFORM_LIFECYCLE_TEST_USED=str(1 << 40))
        self.assertTrue(self.state()["containers"]["core"]["running"])
        os.chmod(self.backups, 0o755)
        self.refused("DIR_NOT_PRIVATE", "backup")

    def test_upgrade_and_manual_rollback(self):
        self.refused("SAME_SOURCE", "upgrade")
        self.ok("upgrade", src=self.new)
        self.assertEqual(self.core(), "id-new")
        self.assertEqual(get(self.fake + "/vol/t_pg_data/ids"), "admin-1\n")
        self.assertEqual(get(self.fake + "/klog"), "offset-7\n")
        put(self.fake + "/klog", "offset-9\n")
        self.refused("DOWNGRADE_REFUSED", "upgrade", src=self.old)
        self.refused("CONFIRM_REQUIRED", "rollback", src=self.new)
        put(self.fake + "/vol/t_ch_data/rows", "later\n")
        shutil.rmtree(self.old)  # the saved copy of the old source is used
        self.ok("rollback", "--discard-changes", src=self.new)
        self.assertEqual(self.core(), "id-old")
        self.assertEqual(get(self.fake + "/vol/t_ch_data/rows"), "metric-1\n")
        self.assertEqual(get(self.fake + "/klog"), "offset-7\n")
        self.assertEqual(json.loads(self.ok("status", src=self.new))["status"], "ROLLED_BACK")

    def test_failed_upgrades_roll_back(self):
        for mode in ("secret", "identity", "health"):
            with self.subTest(mode=mode):
                bad = self.source("bad-" + mode, ["V001", "V002"], fail=mode)
                self.refused("UPGRADE_ROLLED_BACK", "upgrade", src=bad, PLATFORM_LIFECYCLE_TIMEOUT="3")
                cause = {"secret": "IDENTITY_CHANGED", "identity": "IDENTITY_CHANGED", "health": "UNHEALTHY"}[mode]
                self.assertIn(f'"code": "{cause}"', get(self.root + "-lifecycle/lifecycle.log").split("BUILD_STARTED")[-1])
                self.assertEqual(self.core(), "id-old")
                self.assertEqual(get(self.root + "/ui.conf"), "s3cret-ui.conf")
                self.assertEqual(get(self.root + "/secrets/secret.key"), "s3cret-secrets/secret.key")
                self.assertEqual(list(json.loads(get(self.fake + "/vol/t_pg_data/schema"))), ["V001"])

    def test_upgrade_refused_before_downtime(self):
        self.refused("BUILD_FAILED", "upgrade", src=self.source("b", ["V001"], fail="build"))
        self.refused("INCOMPATIBLE_IMAGE", "upgrade",
                     src=self.source("c", ["V001"], images={"postgres": "postgres:17-alpine"}))
        changed = self.source("d", ["V001"])
        put(changed + f"/{PG}/V001__m.sql", "edited")
        self.refused("INCOMPATIBLE_SCHEMA", "upgrade", src=changed)
        images = self.state()["images"]
        self.assertEqual(images["platform-core:dev"], "id-old")
        self.assertFalse([i for i in images if "rollback" in i])
        self.assertTrue(self.state()["containers"]["core"]["running"])

    def test_service_unhealthy_before_does_not_block(self):
        self.source("old", ["V001"], sick_sensor=True)
        st = self.state()
        st["containers"]["sensor-net"]["health"] = "unhealthy"
        put(self.fake + "/state.json", json.dumps(st))
        self.ok("backup")
        self.ok("upgrade", src=self.new)
        self.ok("rollback", "--discard-changes", src=self.new)
        self.assertEqual(self.state()["containers"]["sensor-net"]["health"], "unhealthy")

    def test_installer_refuses_unfinished_upgrade(self):
        os.mkdir(self.root + "-lifecycle", 0o700)
        put(self.root + "-lifecycle/upgrade.json", json.dumps({"status": "IN_PROGRESS"}, indent=1))
        self.refused("UPGRADE_UNFINISHED", "backup")
        res = subprocess.run(["bash", INSTALLER], capture_output=True, text=True,
                             env=dict(self.env, PLATFORM_INSTALL_PREPARE_ONLY="1"))
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("an upgrade did not finish", res.stderr)


if __name__ == "__main__":
    sys.dont_write_bytecode = True
    unittest.main()
