import copy
import json
import subprocess
import sys
import tempfile
import unittest
import runpy
from unittest.mock import patch
from pathlib import Path

from guard import (CanonicalLock, OWNER, RUN, Refused, validate_config,
                   validate_inventory)
from oracle import DEVICES, counter, interface_speed, oper_status, records
from readiness import REQUIRED, check
from runtime import Docker, Session, affected, authority, foreign_digest, check_subnets, require_lab_checkout, coexistence_authorised, model_value
from prepare import add_simulators, transform
from projection_permissions import FILES, plan as projection_plan


class SessionEntryTest(unittest.TestCase):
    def test_wrong_project_context_refuses_before_files_or_lock(self):
        from runtime import admitted_session
        with patch("runtime.CanonicalLock") as lock:
            with self.assertRaises(Refused):
                with admitted_session(project="amrudai-dev-20261201-lr02", run="fixture",
                                      config="/must-not-be-opened", private_root="/private",
                                      candidate="0" * 40, approval_comment=1):
                    self.fail("wrong-project session yielded")
            lock.assert_not_called()

    def test_no_go_context_never_acquires_lock_or_discovers_docker(self):
        from runtime import admitted_session
        with tempfile.TemporaryDirectory() as name:
            root = Path(name)
            repo = Path(__file__).resolve().parents[2]
            candidate = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()
            labels = {OWNER: "poc-lab", RUN: "fixture"}
            config = {"name": "poc-lab", "services": {"core": {
                "container_name": "poc-lab-fixture-core", "labels": labels,
                "image": "approved-test-image", "networks": {"internal": {}}}},
                "networks": {"internal": {"name": "poc-lab-fixture-network", "labels": labels}}}
            path = root / "config.json"
            path.write_text(json.dumps(config))
            with patch("runtime.CanonicalLock") as lock, patch("runtime.Docker.inventory") as discovery:
                with self.assertRaisesRegex(Refused, "Stage B GO comment required"):
                    with admitted_session(project="poc-lab", run="fixture", config=path,
                                          private_root=root, candidate=candidate, approval_comment=None):
                        self.fail("session without GO yielded")
                lock.assert_not_called()
                discovery.assert_not_called()


class IdentityPreparationTest(unittest.TestCase):
    def test_normal_permission_catalog_and_readonly_denials(self):
        from identity import bindings, directory_sql, OPERATOR, VIEWER
        repo = Path(__file__).resolve().parents[2]
        self.assertTrue(OPERATOR <= bindings(repo).keys())
        self.assertTrue(VIEWER < OPERATOR)
        self.assertTrue({"discovery.run", "credential.edit", "profile.assign"}.isdisjoint(VIEWER))
        sql = directory_sql(repo)
        self.assertIn("subject_tenant_scope", sql)
        self.assertIn("BEGIN;", sql)
        self.assertTrue(sql.endswith("COMMIT;\n"))
        self.assertNotIn("platform.entity ", sql)
        self.assertNotIn("platform.licence", sql)
        self.assertNotIn("credential.reveal", sql)
        self.assertNotIn("observation", sql)
        self.assertNotIn("*", sql)

class GuardTest(unittest.TestCase):
    def setUp(self):
        self.run = "fixture"
        self.labels = {"com.docker.compose.project": "poc-lab",
                       OWNER: "poc-lab", RUN: self.run}
        self.resource = {"kind": "volume", "id": "fixture-id", "name": "fixture",
                         "labels": self.labels, "consumers": []}
        self.config = {"name": "poc-lab", "services": {"core": {
            "container_name": "poc-lab-fixture-core", "labels": self.labels,
            "networks": {"internal": {}}, "build": {"context": "/source"},
            "image": "poc-lab-fixture-core:test",
            "ports": [{"host_ip": "127.0.0.1", "published": "38443", "target": 8443}],
        }}, "networks": {"internal": {"name": "poc-lab-fixture-network", "labels": self.labels}}}

    def validate(self, config):
        return validate_config("poc-lab", self.run, config, "/private-runtime", "/source")

    def test_wrong_project_rejects_before_file_access(self):
        result = subprocess.run([sys.executable, str(Path(__file__).with_name("guard.py")),
                                 "--project", "amrudai-dev-20261201-lr02", "--run", self.run,
                                 "--inventory", "/file-that-must-not-be-opened"], capture_output=True)
        self.assertEqual(2, result.returncode)
        self.assertIn(b"project must be exactly poc-lab", result.stdout)

    def test_unlabelled_inventory_negative_changes_nothing(self):
        resource = copy.deepcopy(self.resource)
        resource["labels"] = {}
        before = json.dumps(resource, sort_keys=True)
        with self.assertRaises(Refused):
            validate_inventory("poc-lab", self.run, [resource])
        self.assertEqual(before, json.dumps(resource, sort_keys=True))

    def test_foreign_consumer_rejected(self):
        self.resource["consumers"] = [{"labels": {"com.docker.compose.project": "dev"}}]
        with self.assertRaises(Refused):
            validate_inventory("poc-lab", self.run, [self.resource])

    def test_owned_inventory_positive_control(self):
        self.resource["consumers"] = [{"labels": self.labels}]
        self.assertEqual(1, validate_inventory("poc-lab", self.run, [self.resource]))

    def test_empty_inventory_rejected(self):
        with self.assertRaises(Refused):
            validate_inventory("poc-lab", self.run, [])

    def test_good_rendered_config(self):
        self.assertEqual([38443], self.validate(self.config)["published_ports"])

    def test_unsafe_config_cases(self):
        mutations = [
            lambda c: c.update(name="platform"),
            lambda c: c["services"]["core"].update(container_name="platform-core"),
            lambda c: c["services"]["core"].update(image="platform-core:dev"),
            lambda c: c["services"]["core"].update(privileged=True),
            lambda c: c["services"]["core"].update(userns_mode="host"),
            lambda c: c["services"]["core"].update(uts="host"),
            lambda c: c["services"]["core"].update(cgroup="host"),
            lambda c: c["services"]["core"].update(cgroup_parent="foreign"),
            lambda c: c["services"]["core"].update(security_opt=["seccomp:unconfined"]),
            lambda c: c["services"]["core"].update(network_mode="host"),
            lambda c: c["services"]["core"]["ports"][0].update(published="28443"),
            lambda c: c["services"]["core"]["ports"][0].update(host_ip="0.0.0.0"),
            lambda c: c["networks"]["internal"].update(external=True),
            lambda c: c["networks"]["internal"].update(name="platform_net"),
            lambda c: c["services"]["core"].update(volumes=[{
                "type": "bind", "source": "/etc", "target": "/host", "read_only": True}]),
            lambda c: c["services"]["core"].update(volumes=[{
                "type": "volume", "source": "foreign", "target": "/data"}]),
            lambda c: c["services"]["core"].update(volumes=[{
                "type": "bind", "source": "", "target": "/data", "read_only": True}]),
            lambda c: c["services"]["core"].update(volumes=[{
                "type": "bind", "source": "relative", "target": "/data", "read_only": True}]),
        ]
        for mutate in mutations:
            with self.subTest(mutation=mutate):
                config = copy.deepcopy(self.config)
                mutate(config)
                with self.assertRaises(Refused):
                    self.validate(config)

    def test_lock_contention_preserves_inode_and_bytes(self):
        # Only a newly created scratch lock is exercised. Never the real lock.
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "fixture.lock"
            path.write_bytes(b"preserved-owner-fixture\n")
            before = path.stat(), path.read_bytes()
            with CanonicalLock(path):
                with self.assertRaises(Refused):
                    with CanonicalLock(path):
                        self.fail("contention admitted")
            self.assertEqual(before[0].st_ino, path.stat().st_ino)
            self.assertEqual(before[1], path.read_bytes())

    def test_lock_missing_or_symlink_not_created(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "missing"
            with self.assertRaises(Refused):
                with CanonicalLock(path):
                    self.fail("missing lock admitted")
            self.assertFalse(path.exists())
            target = Path(directory) / "target"
            target.write_bytes(b"owner")
            path.symlink_to(target)
            with self.assertRaises(Refused):
                with CanonicalLock(path):
                    self.fail("symlink lock admitted")


class SimulatorTest(unittest.TestCase):
    def test_lab_inventory(self):
        self.assertEqual([f"D{i:02}" for i in range(1, 11)], list(DEVICES))
        self.assertEqual(24, DEVICES["D01"].interfaces)
        self.assertEqual(48, DEVICES["D07"].interfaces)
        self.assertEqual("", records("D10"))

    def test_counter64_exact_above_javascript_safe_integer(self):
        self.assertEqual(9007199254753337, counter("D03", 0))
        self.assertEqual(9007201129753337, counter("D03", 30_000_000_000))
        self.assertEqual(9007199254753338, counter("D03", 16))

    def test_counter32_wrap_and_rates(self):
        self.assertEqual(749_000_000, counter("D08", 30_000_000_000))
        self.assertEqual(375_000_000, counter("D01", 30_000_000_000))
        self.assertEqual(318_750_000, counter("D02", 30_000_000_000))

    def test_missing_speed_is_not_zero_and_traffic_flows(self):
        self.assertEqual(0, interface_speed("D06", 1))
        self.assertIsNone(interface_speed("D06", 2))
        self.assertEqual(375_000_000, counter("D06", 30_000_000_000, 2))
        self.assertEqual(0, counter("D06", 30_000_000_000, 3))
        with patch.dict("os.environ", {"POC_VALID_SPEED": "1"}):
            self.assertEqual(10**9, interface_speed("D06", 1))
            self.assertEqual(10**9, interface_speed("D06", 2))

    def test_flap_two_cycles_down_two_up(self):
        self.assertEqual([2, 2, 1, 1, 2, 2, 1, 1],
                         [oper_status("D09", 1, i * 30_000_000_000) for i in range(8)])
        self.assertEqual(1, oper_status("D09", 2, 0))

    def test_records_unique_sorted_and_unsupported_absent(self):
        for device in DEVICES:
            rows = records(device).splitlines()
            oids = [tuple(map(int, r.split("|", 1)[0].split("."))) for r in rows]
            self.assertEqual(sorted(set(oids)), oids)
        self.assertNotIn("1.3.6.1.2.1.25.3.3", records("D07"))
        self.assertNotIn("1.3.6.1.2.1.2.2.1.5.2|", records("D06"))

    def test_variation_clock_preserves_exact_odd_counter64(self):
        with tempfile.TemporaryDirectory() as directory:
            clock = Path(directory) / "clock.json"
            clock.write_text(json.dumps({"elapsed_ns": 0}))
            module = runpy.run_path(str(Path(__file__).parent / "variation/poc.py"))
            with patch.dict("os.environ", {"POC_MODEL_CLOCK_FILE": str(clock)}):
                module["init"]()
            self.assertEqual(("oid", "70", "9007199254753337"), module["variate"]("oid", "70", "D03,counter,1"))
            clock.write_text(json.dumps({"elapsed_ns": 200_000_000}))
            self.assertEqual(("oid", "70", "9007199267253337"), module["variate"]("oid", "70", "D03,counter,1"))


class ReadinessTest(unittest.TestCase):
    def setUp(self):
        self.rows = [{"Service": name, "State": "running", "Health": "healthy", "ExitCode": 0}
                     for name in REQUIRED]
        self.rows.append({"Service": "clickhouse-migrate", "State": "exited", "ExitCode": 0})

    def test_healthy_positive_control(self):
        self.assertEqual(7, check(json.dumps(self.rows), 0))
        self.assertEqual(7, check("\n".join(map(json.dumps, self.rows)), 0))

    def test_empty_and_command_failure_negative_controls(self):
        for raw, code in (("", 0), ("[]", 0), (json.dumps(self.rows), 1)):
            with self.subTest(raw=raw, code=code), self.assertRaises(ValueError):
                check(raw, code)

    def test_unhealthy_substring_missing_starting_exited_and_duplicate(self):
        for state, health in (("running", "unhealthy"), ("running", "starting"),
                              ("running", ""), ("exited", "healthy")):
            rows = copy.deepcopy(self.rows)
            rows[0].update(State=state, Health=health)
            with self.subTest(state=state, health=health), self.assertRaises(ValueError):
                check(json.dumps(rows), 0)
        for rows in (self.rows[1:], self.rows + [self.rows[0]]):
            with self.assertRaises(ValueError):
                check(json.dumps(rows), 0)

    def test_migration_exit_and_absence_fail(self):
        for exit_code in (1, None, "0"):
            rows = copy.deepcopy(self.rows)
            rows[-1]["ExitCode"] = exit_code
            with self.subTest(exit_code=exit_code), self.assertRaises(ValueError):
                check(json.dumps(rows), 0)
        with self.assertRaises(ValueError):
            check(json.dumps(self.rows[:-1]), 0)

    def test_secondary_sensor_and_pki_are_required_for_lab_profile(self):
        required, completed = REQUIRED + ("sensor-net-02",), ("clickhouse-migrate", "pki-permissions")
        with self.assertRaises(ValueError):
            check(json.dumps(self.rows), 0, required, completed)
        self.rows += [{"Service": "sensor-net-02", "State": "running", "Health": "healthy"},
                      {"Service": "pki-permissions", "State": "exited", "ExitCode": 0}]
        self.assertEqual(8, check(json.dumps(self.rows), 0, required, completed))


class RuntimeGuardTest(unittest.TestCase):
    setUp = GuardTest.setUp
    def backend(self, rows):
        class Fake:
            calls = []
            def inventory(self):
                return copy.deepcopy(rows)
            def mutate(self, config, args):
                self.calls.append(args)
        return Fake()

    def test_unlabelled_actual_target_never_mutates(self):
        row = copy.deepcopy(self.resource)
        row.update(name="poc-lab-fixture-core", kind="container", labels={})
        backend = self.backend([row])
        for action, service in (("down", None), ("up", None), ("stop", "core")):
            with self.subTest(action=action), self.assertRaises(Refused):
                Session(backend, self.config, self.run).act(action, service)
        self.assertEqual([], backend.calls)

    def test_foreign_consumer_prevents_destructive_cleanup(self):
        row = copy.deepcopy(self.resource)
        row["consumers"] = [{"id": "foreign", "labels": {}}]
        backend = self.backend([row])
        with self.assertRaises(Refused):
            Session(backend, self.config, self.run).act("down")
        self.assertEqual([], backend.calls)

    def test_labelled_cleanup_positive_control(self):
        backend = self.backend([self.resource])
        Session(backend, self.config, self.run).act("down")
        self.assertEqual([["down", "--volumes", "--remove-orphans"]], backend.calls)

    def test_refused_start_does_not_cleanup_existing_labelled_run(self):
        backend = self.backend([self.resource])
        session = Session(backend, self.config, self.run)
        with self.assertRaises(Refused):
            session.act("up")
        session.cleanup_if_started()
        self.assertFalse(session.startup_attempted)
        self.assertEqual([], backend.calls)

    def test_fault_allowlist_and_owned_target(self):
        row = copy.deepcopy(self.resource)
        row.update(kind="container", name="poc-lab-fixture-core")
        backend = self.backend([row])
        session = Session(backend, self.config, self.run)
        for action, service in (("kill", "core"), ("stop", "foreign"), ("exec", "core")):
            with self.assertRaises(Refused):
                session.act(action, service)
        self.assertEqual([], backend.calls)
        session.act("stop", "core")
        self.assertEqual([["stop", "core"]], backend.calls)

    def test_health_fault_is_fixed_to_owned_valkey_and_restores_original_probe(self):
        service = copy.deepcopy(self.config["services"]["core"])
        service["container_name"] = "poc-lab-fixture-valkey"
        service["healthcheck"] = {"test": ["CMD", "original-probe"], "interval": "10s"}
        self.config["services"]["valkey"] = service
        row = copy.deepcopy(self.resource)
        row.update(kind="container", name="poc-lab-fixture-valkey")
        backend = self.backend([row])
        session = Session(backend, self.config, self.run)
        with self.assertRaises(Refused):
            session.act("force-unhealthy", "core")
        with self.assertRaises(Refused):
            session.act("restore-health", "valkey")
        self.assertEqual([], backend.calls)
        original = copy.deepcopy(service["healthcheck"])
        session.act("force-unhealthy", "valkey")
        self.assertEqual(["CMD", "/bin/false"], service["healthcheck"]["test"])
        session.act("restore-health", "valkey")
        self.assertEqual(original, service["healthcheck"])
        self.assertEqual([["up", "-d", "--no-build", "--no-deps", "--force-recreate", "valkey"]] * 2,
                         backend.calls)

    def test_model_controls_are_bounded_and_recreate_only_owned_simulator(self):
        self.assertEqual("1250000", model_value("model-rate", "d02", "1250000"))
        for action, service, value in (("model-rate", "d02", "12500001"),
                ("model-rate", "d02", "9" * 1000), ("model-name", "d01", "bad;command"),
                ("model-interfaces", "d01", "0"), ("model-speed-fixed", "d01", "1"),
                ("model-rate", "d10", "1")):
            with self.subTest(action=action, service=service), self.assertRaises(Refused):
                model_value(action, service, value)
        self.config["services"]["d02"] = copy.deepcopy(self.config["services"]["core"])
        self.config["services"]["d02"]["container_name"] = "poc-lab-fixture-d02"
        resource = copy.deepcopy(self.resource)
        resource.update(kind="container", name="poc-lab-fixture-d02")
        backend = self.backend([resource])
        Session(backend, self.config, self.run).act("model-rate", "d02", "1250000")
        self.assertEqual([["up", "-d", "--no-build", "--no-deps", "--force-recreate", "d02"]], backend.calls)
        self.assertEqual("1250000", self.config["services"]["d02"]["environment"]["POC_RATE_OCTETS_PER_SECOND"])

    def test_other_run_same_compose_project_refused(self):
        row = copy.deepcopy(self.resource)
        row["labels"][RUN] = "another-run"
        with self.assertRaises(Refused):
            affected([row], self.run, self.config)

    def test_foreign_inventory_change_detected(self):
        row = copy.deepcopy(self.resource)
        row.update(id="foreign-volume", name="foreign-volume", labels={})
        before = foreign_digest([row], self.run, self.config)
        row["labels"]["changed"] = "yes"
        self.assertNotEqual(before, foreign_digest([row], self.run, self.config))

    def test_mount_order_is_not_resource_change_but_mount_content_is(self):
        row = {"kind": "container", "id": "foreign", "name": "foreign", "labels": {},
               "mounts": [{"Source": "a", "Destination": "/a"}, {"Source": "b", "Destination": "/b"}]}
        before = foreign_digest([row], self.run, self.config)
        row["mounts"].reverse()
        self.assertEqual(before, foreign_digest([row], self.run, self.config))
        row["mounts"][0]["Source"] = "changed"
        self.assertNotEqual(before, foreign_digest([row], self.run, self.config))

    def test_go_requires_explicit_pinned_scope_and_quote(self):
        sha = "a" * 40
        comment = {"user": {"login": "gagandsm-max"},
                   "body": f"STAGE B GO\nFounder decision:\n> host fixture-host, candidate {sha}; poc-lab startup and faults"}
        self.assertIn(sha, authority(comment, sha, "fixture-host"))
        for bad_sha, bad_host in (("b" * 40, "fixture-host"), (sha, "other-host")):
            with self.assertRaises(Refused):
                authority(comment, bad_sha, bad_host)
        comment["body"] = "No Stage B GO. " + comment["body"]
        with self.assertRaises(Refused):
            authority(comment, sha, "fixture-host")

    def test_this_laptop_and_unambiguous_coexistence_decisions(self):
        sha = "a" * 40
        comment = {"user": {"login": "gagandsm-max"},
                   "body": f"STAGE B GO\nFounder:\n> This laptop; candidate {sha}; poc-lab startup and faults. The dev stack must remain running."}
        with patch("runtime.socket.gethostname", return_value="fixture-host"):
            authority(comment, sha, "fixture-host")
        self.assertTrue(coexistence_authorised(comment["body"]))
        self.assertFalse(coexistence_authorised("> Stop dev stack or I need my dev stack running"))
        self.assertFalse(coexistence_authorised("> The dev stack must not remain running"))
        comment["body"] = f"STAGE B GO\nFounder:\n> fixture-host {sha}; poc-lab starts; no faults."
        with self.assertRaises(Refused):
            authority(comment, sha, "fixture-host")

    def test_subnet_overlap_refuses_and_disjoint_positive_control(self):
        self.config["networks"]["internal"]["ipam"] = {"config": [{"subnet": "172.30.145.0/24"}]}
        check_subnets(self.config, [], [{"dst": "default"}, {"dst": "10.0.0.0/24"}])
        with self.assertRaises(Refused):
            check_subnets(self.config, [], [{"dst": "172.30.0.0/16"}])
        with self.assertRaises(Refused):
            check_subnets(self.config, [{"kind": "network", "ipam": [{"Subnet": "172.30.145.0/24"}]}], [])

    def test_ten_simulators_isolated_and_private_credentials(self):
        with tempfile.TemporaryDirectory() as directory:
            config = copy.deepcopy(self.config)
            config["networks"]["platform_net"] = config["networks"].pop("internal")
            config["services"]["core"]["networks"] = {"platform_net": {}}
            root = Path(directory)
            add_simulators(config, self.run, root, Path("/source"), "172.30.145.0/24")
            self.assertEqual(11, len(config["services"]))
            self.assertEqual(10, len(json.loads((root / "devices.json").read_text())))
            communities = set()
            for index in range(1, 11):
                path = root / f"D{index:02}" / "credentials.json"
                self.assertEqual(0o600, path.stat().st_mode & 0o777)
                communities.add(json.loads(path.read_text())["community"])
            self.assertEqual(10, len(communities))
            self.assertEqual("1", config["services"]["d06"]["sysctls"]["net.ipv4.icmp_echo_ignore_all"])
            self.assertNotIn("ports", config["services"]["d01"])

    def test_secondary_sensor_has_separate_spool_and_certificate_projection(self):
        config = copy.deepcopy(self.config)
        config["volumes"] = {"shared": {"name": "old-shared"}}
        for name in ("sensor-net", "sensor-net-02"):
            config["services"][name] = copy.deepcopy(config["services"]["core"])
            config["services"][name]["ports"] = []
            config["services"][name]["volumes"] = [
                {"type": "volume", "source": "shared", "target": "/var/lib/platform/sensor/spool"},
                {"type": "bind", "source": "/source/deploy/docker/certs/readers/sensor-net/sensor-net.key",
                 "target": "/certs/sensor-net.key", "read_only": True}]
        values = {"PLATFORM_DEV_KEYSTORE_PASS": "fixture", "PLATFORM_DEV_TRUSTSTORE_PASS": "fixture"}
        with tempfile.TemporaryDirectory() as directory:
            transform(config, self.run, Path(directory), Path("/source"), values)
        one, two = config["services"]["sensor-net"], config["services"]["sensor-net-02"]
        self.assertNotEqual(one["volumes"][0]["source"], two["volumes"][0]["source"])
        self.assertIn("/readers/sensor-net-02/", two["volumes"][1]["source"])

    def test_shared_spool_refused(self):
        config = copy.deepcopy(self.config)
        config["volumes"] = {"shared": {"name": "poc-lab-fixture-shared", "labels": self.labels}}
        config["services"]["core"]["volumes"] = [
            {"type": "volume", "source": "shared", "target": "/var/lib/platform/sensor/spool"}]
        config["services"]["second"] = copy.deepcopy(config["services"]["core"])
        config["services"]["second"].update(container_name="poc-lab-fixture-second", ports=[])
        with self.assertRaises(Refused):
            validate_config("poc-lab", self.run, config, "/private-runtime", "/source")

    def test_real_backend_cannot_mutate_without_admitted_lease(self):
        with patch("runtime.subprocess.run") as run:
            with self.assertRaises(Refused):
                Docker().mutate(self.config, ["up", "-d"])
            run.assert_not_called()

    def test_real_start_requires_fresh_clone_and_exact_candidate(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with self.assertRaises(Refused):
                require_lab_checkout(root, "a" * 40)
            (root / ".git").mkdir()
            with patch("runtime.read_command", side_effect=["a" * 40 + "\n", "?? tests/poc_lab/\n", "worktree /fixture\n"]):
                require_lab_checkout(root, "a" * 40)
            for responses in (["b" * 40], ["a" * 40, " M core/pom.xml"],
                              ["a" * 40, "", "worktree /fixture\nworktree /foreign\n"]):
                with patch("runtime.read_command", side_effect=responses), self.assertRaises(Refused):
                    require_lab_checkout(root, "a" * 40)

    def test_projection_plan_refuses_unknown_owner_extra_file_and_symlink(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / ".poc-owner.json").write_text(json.dumps({"project": "poc-lab", "run": self.run}))
            for role, names in FILES.items():
                (root / role).mkdir()
                for name in names:
                    (root / role / name).write_bytes(b"synthetic-public-fixture")
            self.assertEqual(sum(map(len, FILES.values())), len(projection_plan(root, self.run)))
            with self.assertRaises(ValueError):
                projection_plan(root, "different-run")
            extra = root / "unexpected"
            extra.write_bytes(b"foreign")
            with self.assertRaises(ValueError):
                projection_plan(root, self.run)
            extra.unlink()  # Scratch fixture only, never runtime/protected files.
            original = root / "core/ca.crt"
            original.unlink()
            original.symlink_to(root / "ui/ca.crt")
            with self.assertRaises(ValueError):
                projection_plan(root, self.run)


if __name__ == "__main__":
    unittest.main()
