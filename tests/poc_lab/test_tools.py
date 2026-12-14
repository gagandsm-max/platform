import copy
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from guard import (CanonicalLock, OWNER, RUN, Refused, validate_config,
                   validate_inventory)
from oracle import DEVICES, counter, interface_speed, oper_status, records
from readiness import REQUIRED, check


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
            lambda c: c["services"]["core"].update(network_mode="host"),
            lambda c: c["services"]["core"]["ports"][0].update(published="28443"),
            lambda c: c["services"]["core"]["ports"][0].update(host_ip="0.0.0.0"),
            lambda c: c["networks"]["internal"].update(external=True),
            lambda c: c["networks"]["internal"].update(name="platform_net"),
            lambda c: c["services"]["core"].update(volumes=[{
                "type": "bind", "source": "/etc", "target": "/host", "read_only": True}]),
            lambda c: c["services"]["core"].update(volumes=[{
                "type": "volume", "source": "foreign", "target": "/data"}]),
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


if __name__ == "__main__":
    unittest.main()
