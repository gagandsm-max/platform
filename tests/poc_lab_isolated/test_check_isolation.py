#!/usr/bin/env python3
"""Failing-first unit tests for tests/poc_lab_isolated/check_isolation.py."""

from __future__ import annotations

import ast
import copy
import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import check_isolation as ci  # noqa: E402

PINNED_DIGEST = "sha256:" + ("a" * 64)


def make_clean_pinned_compose() -> dict:
    """Return a minimal valid, fully digest-pinned poc-lab compose structure."""
    def res(cpus: str, mem: str, r_cpus: str, r_mem: str) -> dict:
        return {
            "resources": {
                "limits": {"cpus": cpus, "memory": mem},
                "reservations": {"cpus": r_cpus, "memory": r_mem},
            }
        }

    return {
        "name": "poc-lab",
        "networks": {
            "poc-lab-net": {"name": "poc-lab-net", "driver": "bridge"},
        },
        "volumes": {
            "poc-lab-pg-data": {"name": "poc-lab-pg-data"},
            "poc-lab-sensor-net-spool": {"name": "poc-lab-sensor-net-spool"},
        },
        "services": {
            "postgres": {
                "image": f"postgres:16-alpine@{PINNED_DIGEST}",
                "restart": "no",
                "privileged": False,
                "read_only": True,
                "ports": ["127.0.0.1:41432:5432"],
                "volumes": ["poc-lab-pg-data:/var/lib/postgresql/data"],
                "networks": ["poc-lab-net"],
                "deploy": res("1.0", "512M", "0.25", "256M"),
            },
            "sensor-net": {
                "image": f"platform-sensor:poc@{PINNED_DIGEST}",
                "restart": "no",
                "privileged": False,
                "read_only": True,
                "volumes": ["poc-lab-sensor-net-spool:/var/lib/platform/sensor/spool"],
                "networks": ["poc-lab-net"],
                "deploy": res("0.5", "256M", "0.15", "128M"),
            },
            "simulator": {
                "image": f"poc-simulator:poc@{PINNED_DIGEST}",
                "restart": "no",
                "privileged": False,
                "read_only": True,
                "networks": ["poc-lab-net"],
                "deploy": res("0.25", "256M", "0.1", "128M"),
            },
        },
    }


class IsolationCheckerTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.protected = json.loads((HERE / "protected_stack.json").read_text(encoding="utf-8"))

    def test_clean_pinned_compose_passes(self) -> None:
        errors = ci.check_isolation(make_clean_pinned_compose(), self.protected)
        self.assertEqual(errors, [])

    def test_repo_compose_passes_with_all_services_pinned(self) -> None:
        parsed = ci.parse_compose_yaml((HERE / "compose.poc-lab.yaml").read_text(encoding="utf-8"))
        errors = ci.check_isolation(parsed, self.protected)
        self.assertEqual(
            errors,
            [],
            f"Expected all 12 services pinned and compliant, got: {errors}",
        )

    def test_refuses_project_name_collision_with_protected(self) -> None:
        cfg = make_clean_pinned_compose()
        cfg["name"] = "platform"
        errors = ci.check_isolation(cfg, self.protected)
        self.assertTrue(any(e.startswith("PROJECT_NAME:") for e in errors))
        self.assertTrue(any(e.startswith("COLLISION_PROJECT:") for e in errors))

    def test_refuses_fixed_container_name_and_protected_collision(self) -> None:
        cfg = make_clean_pinned_compose()
        cfg["services"]["postgres"]["container_name"] = "poc-lab-postgres"
        errors = ci.check_isolation(cfg, self.protected)
        self.assertTrue(any(e.startswith("FIXED_CONTAINER_NAME:") for e in errors))

        cfg2 = make_clean_pinned_compose()
        cfg2["services"]["postgres"]["container_name"] = "platform-postgres"
        errors2 = ci.check_isolation(cfg2, self.protected)
        self.assertTrue(any(e.startswith("COLLISION_CONTAINER:") for e in errors2))

    def test_refuses_external_volume_and_protected_volume_collision(self) -> None:
        cfg = make_clean_pinned_compose()
        cfg["volumes"]["poc-lab-pg-data"]["external"] = True
        errors = ci.check_isolation(cfg, self.protected)
        self.assertTrue(any(e.startswith("EXTERNAL_VOLUME:") for e in errors))

        cfg2 = make_clean_pinned_compose()
        cfg2["volumes"]["platform_pg_data"] = {"name": "platform_pg_data"}
        cfg2["services"]["postgres"]["volumes"] = ["platform_pg_data:/var/lib/postgresql/data"]
        errors2 = ci.check_isolation(cfg2, self.protected)
        self.assertTrue(any(e.startswith("COLLISION_VOLUME:") for e in errors2))
        self.assertTrue(any(e.startswith("VOLUME_PREFIX:") for e in errors2))

    def test_refuses_external_network_and_protected_network_collision(self) -> None:
        cfg = make_clean_pinned_compose()
        cfg["networks"]["poc-lab-net"]["external"] = True
        errors = ci.check_isolation(cfg, self.protected)
        self.assertTrue(any(e.startswith("EXTERNAL_NETWORK:") for e in errors))

        cfg2 = make_clean_pinned_compose()
        cfg2["networks"]["platform_net"] = {"name": "platform_net"}
        cfg2["services"]["postgres"]["networks"] = ["platform_net"]
        errors2 = ci.check_isolation(cfg2, self.protected)
        self.assertTrue(any(e.startswith("COLLISION_NETWORK:") for e in errors2))
        self.assertTrue(any(e.startswith("NETWORK_PREFIX:") for e in errors2))

    def test_refuses_port_bound_to_0_0_0_0_and_unbound_host_ip(self) -> None:
        for bad_port in (
            "0.0.0.0:41432:5432",
            "41432:5432",
            {"host_ip": "0.0.0.0", "published": 41432, "target": 5432},
            {"published": 41432, "target": 5432},
        ):
            cfg = make_clean_pinned_compose()
            cfg["services"]["postgres"]["ports"] = [bad_port]
            errors = ci.check_isolation(cfg, self.protected)
            self.assertTrue(any(e.startswith("PORT_BIND_NOT_LOOPBACK:") for e in errors), f"{bad_port} -> {errors}")

    def test_imports_stdlib_only(self) -> None:
        tree = ast.parse((HERE / "check_isolation.py").read_text(encoding="utf-8"))
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                for alias in node.names:
                    self.assertIn(alias.name.split(".")[0], sys.stdlib_module_names)
            elif isinstance(node, ast.ImportFrom) and node.module is not None:
                self.assertIn(node.module.split(".")[0], sys.stdlib_module_names)

    def test_refuses_all_six_protected_ports(self) -> None:
        for protected_port in self.protected["protected_ports"]:
            cfg = make_clean_pinned_compose()
            cfg["services"]["postgres"]["ports"] = [f"127.0.0.1:{protected_port}:5432"]
            errors = ci.check_isolation(cfg, self.protected)
            self.assertTrue(any(e.startswith("COLLISION_PORT:") for e in errors), f"{protected_port} -> {errors}")

    def test_refuses_missing_or_unpinned_digest(self) -> None:
        for bad_image in ("NOT_PINNED", "postgres:16-alpine", "", None):
            cfg = make_clean_pinned_compose()
            if bad_image is None:
                del cfg["services"]["postgres"]["image"]
            else:
                cfg["services"]["postgres"]["image"] = bad_image
            errors = ci.check_isolation(cfg, self.protected)
            self.assertTrue(any(e.startswith("MISSING_DIGEST_PIN:") for e in errors), f"{bad_image!r} -> {errors}")

    def test_refuses_cpu_and_memory_limit_sum_above_budget(self) -> None:
        cfg_cpu = make_clean_pinned_compose()
        cfg_cpu["services"]["postgres"]["deploy"]["resources"]["limits"]["cpus"] = "8.0"
        errors_cpu = ci.check_isolation(cfg_cpu, self.protected)
        self.assertTrue(any(e.startswith("CPU_BUDGET_EXCEEDED:") for e in errors_cpu))

        cfg_mem = make_clean_pinned_compose()
        cfg_mem["services"]["postgres"]["deploy"]["resources"]["limits"]["memory"] = "24G"
        errors_mem = ci.check_isolation(cfg_mem, self.protected)
        self.assertTrue(any(e.startswith("MEMORY_BUDGET_EXCEEDED:") for e in errors_mem))

    def test_refuses_restart_privileged_host_network_and_docker_socket(self) -> None:
        cfg_restart = make_clean_pinned_compose()
        cfg_restart["services"]["postgres"]["restart"] = "unless-stopped"
        self.assertTrue(any(e.startswith("RESTART_POLICY:") for e in ci.check_isolation(cfg_restart, self.protected)))

        cfg_priv = make_clean_pinned_compose()
        cfg_priv["services"]["postgres"]["privileged"] = True
        self.assertTrue(any(e.startswith("PRIVILEGED:") for e in ci.check_isolation(cfg_priv, self.protected)))

        cfg_net = make_clean_pinned_compose()
        cfg_net["services"]["postgres"]["network_mode"] = "host"
        self.assertTrue(any(e.startswith("HOST_NETWORK:") for e in ci.check_isolation(cfg_net, self.protected)))

        cfg_sock = make_clean_pinned_compose()
        cfg_sock["services"]["postgres"]["volumes"].append("/var/run/docker.sock:/var/run/docker.sock:ro")
        self.assertTrue(any(e.startswith("DOCKER_SOCKET_MOUNT:") for e in ci.check_isolation(cfg_sock, self.protected)))

    def test_refuses_sensor_simulator_not_on_shared_network(self) -> None:
        cfg = make_clean_pinned_compose()
        cfg["networks"]["poc-lab-sim-net"] = {"name": "poc-lab-sim-net", "driver": "bridge"}
        cfg["services"]["simulator"]["networks"] = ["poc-lab-sim-net"]
        errors = ci.check_isolation(cfg, self.protected)
        self.assertTrue(any(e.startswith("SENSOR_SIMULATOR_SEPARATION:") for e in errors))

    def test_refuses_c1_escape_vectors_and_non_allowlisted_keys(self) -> None:
        # Top-level include
        cfg_inc = make_clean_pinned_compose()
        cfg_inc["include"] = ["../../compose.yaml"]
        self.assertTrue(any(e.startswith("FORBIDDEN_TOP_LEVEL_KEY:") for e in ci.check_isolation(cfg_inc, self.protected)))

        # Non-allowlisted service keys: extends, cgroup, cgroup_parent, device_cgroup_rules
        for bad_key, bad_val in (
            ("extends", {"file": "../../compose.yaml", "service": "postgres"}),
            ("cgroup", "host"),
            ("cgroup_parent", "/system.slice"),
            ("device_cgroup_rules", ["c 1:3 mr"]),
        ):
            cfg_svc = make_clean_pinned_compose()
            cfg_svc["services"]["postgres"][bad_key] = bad_val
            self.assertTrue(
                any(e.startswith("FORBIDDEN_SERVICE_KEY:") for e in ci.check_isolation(cfg_svc, self.protected)),
                f"{bad_key} not refused",
            )

        # deploy.replicas forbidden
        cfg_rep = make_clean_pinned_compose()
        cfg_rep["services"]["postgres"]["deploy"]["replicas"] = 8
        self.assertTrue(any(e.startswith("FORBIDDEN_DEPLOY_KEY:") for e in ci.check_isolation(cfg_rep, self.protected)))

        # Truthy/string privileged values
        for bad_priv in ("true", "yes", "on", 1):
            cfg_priv = make_clean_pinned_compose()
            cfg_priv["services"]["postgres"]["privileged"] = bad_priv
            self.assertTrue(
                any(e.startswith("PRIVILEGED:") for e in ci.check_isolation(cfg_priv, self.protected)),
                f"privileged={bad_priv!r} not refused",
            )

        # Forbidden host bind mounts and writable allowlisted bind mount
        for bad_mount in (
            "/:/host:ro",
            "/var/run:/h:ro",
            "/var/lib/docker/volumes/platform_pg_data/_data:/pg:ro",
            "../../../../etc/passwd:/etc/passwd:ro",
        ):
            cfg_bind = make_clean_pinned_compose()
            cfg_bind["services"]["postgres"]["volumes"].append(bad_mount)
            self.assertTrue(
                any(e.startswith("FORBIDDEN_BIND_MOUNT:") for e in ci.check_isolation(cfg_bind, self.protected)),
                f"{bad_mount} not refused",
            )

        cfg_rw = make_clean_pinned_compose()
        cfg_rw["services"]["postgres"]["volumes"].append("../../deploy/docker/postgres/init.sql:/docker-entrypoint-initdb.d/01-init.sql")
        self.assertTrue(any(e.startswith("WRITABLE_BIND_MOUNT:") for e in ci.check_isolation(cfg_rw, self.protected)))

        # Volume driver / driver_opts and network driver_opts
        cfg_vd = make_clean_pinned_compose()
        cfg_vd["volumes"]["poc-lab-pg-data"]["driver"] = "local"
        self.assertTrue(any(e.startswith("VOLUME_DRIVER:") for e in ci.check_isolation(cfg_vd, self.protected)))

        cfg_vdo = make_clean_pinned_compose()
        cfg_vdo["volumes"]["poc-lab-pg-data"]["driver_opts"] = {"type": "none", "o": "bind", "device": "/tmp"}
        self.assertTrue(any(e.startswith("VOLUME_DRIVER_OPTS:") for e in ci.check_isolation(cfg_vdo, self.protected)))

        cfg_ndo = make_clean_pinned_compose()
        cfg_ndo["networks"]["poc-lab-net"]["driver_opts"] = {"com.docker.network.bridge.name": "platform0"}
        self.assertTrue(any(e.startswith("NETWORK_DRIVER_OPTS:") for e in ci.check_isolation(cfg_ndo, self.protected)))

    def test_refuses_remaining_c3_rules_and_allows_allowlisted_ro_bind(self) -> None:
        # Allowlisted repo bind mount (:ro) succeeds
        cfg_ok = make_clean_pinned_compose()
        cfg_ok["services"]["postgres"]["volumes"].append("../../deploy/docker/postgres/init.sql:/docker-entrypoint-initdb.d/01-init.sql:ro")
        self.assertEqual(ci.check_isolation(cfg_ok, self.protected), [])

        # DUPLICATE_PORT
        cfg_dup_port = make_clean_pinned_compose()
        cfg_dup_port["services"]["simulator"]["ports"] = ["127.0.0.1:41432:8080"]
        self.assertTrue(any(e.startswith("DUPLICATE_PORT:") for e in ci.check_isolation(cfg_dup_port, self.protected)))

        # PORT_RANGE
        cfg_port_range = make_clean_pinned_compose()
        cfg_port_range["services"]["postgres"]["ports"] = ["127.0.0.1:80:5432"]
        self.assertTrue(any(e.startswith("PORT_RANGE:") for e in ci.check_isolation(cfg_port_range, self.protected)))

        # SHARED_SPOOL
        cfg_spool = make_clean_pinned_compose()
        cfg_spool["services"]["sensor-flow"] = copy.deepcopy(cfg_spool["services"]["sensor-net"])
        self.assertTrue(any(e.startswith("SHARED_SPOOL:") for e in ci.check_isolation(cfg_spool, self.protected)))

        # ANONYMOUS_VOLUME & UNDECLARED_VOLUME
        cfg_anon = make_clean_pinned_compose()
        cfg_anon["services"]["postgres"]["volumes"].append("/var/lib/postgresql/anon")
        self.assertTrue(any(e.startswith("ANONYMOUS_VOLUME:") for e in ci.check_isolation(cfg_anon, self.protected)))

        cfg_undec_vol = make_clean_pinned_compose()
        cfg_undec_vol["services"]["postgres"]["volumes"].append("poc-lab-ghost:/ghost")
        self.assertTrue(any(e.startswith("UNDECLARED_VOLUME:") for e in ci.check_isolation(cfg_undec_vol, self.protected)))

        # UNDECLARED_NETWORK & IMPLICIT_NETWORK
        cfg_undec_net = make_clean_pinned_compose()
        cfg_undec_net["services"]["postgres"]["networks"] = ["poc-lab-ghost-net"]
        self.assertTrue(any(e.startswith("UNDECLARED_NETWORK:") for e in ci.check_isolation(cfg_undec_net, self.protected)))

        cfg_imp_net = make_clean_pinned_compose()
        del cfg_imp_net["services"]["postgres"]["networks"]
        self.assertTrue(any(e.startswith("IMPLICIT_NETWORK:") for e in ci.check_isolation(cfg_imp_net, self.protected)))

        # PRIVILEGE_ESCAPE & UNCONFINED_SECURITY
        for priv_key, priv_val in (("pid", "host"), ("ipc", "host"), ("cap_add", ["NET_ADMIN"]), ("devices", ["/dev/kmsg:/dev/kmsg"])):
            cfg_pe = make_clean_pinned_compose()
            cfg_pe["services"]["postgres"][priv_key] = priv_val
            self.assertTrue(any(e.startswith("PRIVILEGE_ESCAPE:") for e in ci.check_isolation(cfg_pe, self.protected)), priv_key)

        cfg_sec = make_clean_pinned_compose()
        cfg_sec["services"]["postgres"]["security_opt"] = ["seccomp:unconfined"]
        self.assertTrue(any(e.startswith("UNCONFINED_SECURITY:") for e in ci.check_isolation(cfg_sec, self.protected)))

        # RESERVATION_EXCEEDS_LIMIT
        cfg_res = make_clean_pinned_compose()
        cfg_res["services"]["postgres"]["deploy"]["resources"]["reservations"]["cpus"] = "2.0"
        self.assertTrue(any(e.startswith("RESERVATION_EXCEEDS_LIMIT:") for e in ci.check_isolation(cfg_res, self.protected)))

        # Non-finite CPU limits/reservations (NaN / Inf)
        for bad_cpu in ("NaN", "inf", "-inf", float("nan"), float("inf")):
            cfg_nan = make_clean_pinned_compose()
            cfg_nan["services"]["postgres"]["deploy"]["resources"]["limits"]["cpus"] = bad_cpu
            self.assertTrue(
                any(e.startswith("RESOURCES_INVALID:") for e in ci.check_isolation(cfg_nan, self.protected)),
                f"expected RESOURCES_INVALID for limit cpus={bad_cpu!r}",
            )
            cfg_nan_res = make_clean_pinned_compose()
            cfg_nan_res["services"]["postgres"]["deploy"]["resources"]["reservations"]["cpus"] = bad_cpu
            self.assertTrue(
                any(e.startswith("RESOURCES_INVALID:") for e in ci.check_isolation(cfg_nan_res, self.protected)),
                f"expected RESOURCES_INVALID for reservation cpus={bad_cpu!r}",
            )

        # READ_ONLY_REQUIRED (missing or false)
        cfg_ro_false = make_clean_pinned_compose()
        cfg_ro_false["services"]["postgres"]["read_only"] = False
        self.assertTrue(any(e.startswith("READ_ONLY_REQUIRED:") for e in ci.check_isolation(cfg_ro_false, self.protected)))
        cfg_ro_missing = make_clean_pinned_compose()
        del cfg_ro_missing["services"]["postgres"]["read_only"]
        self.assertTrue(any(e.startswith("READ_ONLY_REQUIRED:") for e in ci.check_isolation(cfg_ro_missing, self.protected)))

        # DEVICE_RESERVATION_FORBIDDEN & FORBIDDEN_RESOURCE_KEY
        cfg_dev = make_clean_pinned_compose()
        cfg_dev["services"]["postgres"]["deploy"]["resources"]["reservations"]["devices"] = [{"driver": "nvidia"}]
        self.assertTrue(
            any(e.startswith("DEVICE_RESERVATION_FORBIDDEN:") for e in ci.check_isolation(cfg_dev, self.protected))
        )
        cfg_rkey = make_clean_pinned_compose()
        cfg_rkey["services"]["postgres"]["deploy"]["resources"]["limits"]["pids"] = 100
        self.assertTrue(
            any(e.startswith("FORBIDDEN_RESOURCE_KEY:") for e in ci.check_isolation(cfg_rkey, self.protected))
        )

        # Per-sensor simulator network overlap
        cfg_iso_sensor = make_clean_pinned_compose()
        cfg_iso_sensor["networks"]["poc-lab-other"] = {"name": "poc-lab-other", "driver": "bridge"}
        cfg_iso_sensor["volumes"]["poc-lab-sensor-infra-spool"] = {"name": "poc-lab-sensor-infra-spool"}
        cfg_iso_sensor["services"]["sensor-infra"] = copy.deepcopy(cfg_iso_sensor["services"]["sensor-net"])
        cfg_iso_sensor["services"]["sensor-infra"]["volumes"] = [
            "poc-lab-sensor-infra-spool:/var/lib/platform/sensor/spool"
        ]
        cfg_iso_sensor["services"]["sensor-infra"]["networks"] = ["poc-lab-other"]
        iso_errs = ci.check_isolation(cfg_iso_sensor, self.protected)
        self.assertTrue(
            any(e.startswith("SENSOR_SIMULATOR_SEPARATION:") and "sensor-infra" in e for e in iso_errs),
            iso_errs,
        )

        # Effective project name override (e.g., COMPOSE_PROJECT_NAME=platform or -p platform)
        eff_errs = ci.check_isolation(make_clean_pinned_compose(), self.protected, effective_project="platform")
        self.assertTrue(any(e.startswith("EFFECTIVE_PROJECT_NAME:") for e in eff_errs), eff_errs)
        self.assertTrue(any(e.startswith("COLLISION_PROJECT:") for e in eff_errs), eff_errs)
        self.assertEqual(ci.check_isolation(make_clean_pinned_compose(), self.protected, effective_project="poc-lab"), [])

    def test_cli_exit_codes_and_yaml_parser(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = Path(tmpdir)
            clean_yaml = (HERE / "compose.poc-lab.yaml").read_text(encoding="utf-8")
            # Pin all NOT_PINNED lines and materialize repo bind mounts as absolute repo paths for /tmp test copy
            pinned_yaml = clean_yaml.replace("image: NOT_PINNED", f"image: example/pinned@{PINNED_DIGEST}").replace(
                "../../deploy/", f"{HERE.parents[1].as_posix()}/deploy/"
            ).replace(
                "../../tests/poc_lab_isolated/ui-oidc-config.json",
                f"{HERE.as_posix()}/ui-oidc-config.json",
            )
            pinned_path = tmp / "clean.yaml"
            pinned_path.write_text(pinned_yaml, encoding="utf-8")
            pass_proc = subprocess.run(
                [sys.executable, str(HERE / "check_isolation.py"), "--compose", str(pinned_path)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(pass_proc.returncode, 0, pass_proc.stderr)
            self.assertIn("PASS:", pass_proc.stdout)

            # Mutate port to 0.0.0.0 and verify CLI exits non-zero
            mutated_path = tmp / "mutated.yaml"
            mutated_path.write_text(
                pinned_yaml.replace("127.0.0.1:41432:5432", "0.0.0.0:41432:5432"),
                encoding="utf-8",
            )
            fail_proc = subprocess.run(
                [sys.executable, str(HERE / "check_isolation.py"), "--compose", str(mutated_path)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(fail_proc.returncode, 1)
            self.assertIn("PORT_BIND_NOT_LOOPBACK", fail_proc.stderr)

            # Mutate simulator back to NOT_PINNED and verify CLI refuses
            unpinned_path = tmp / "unpinned.yaml"
            unpinned_path.write_text(
                clean_yaml.replace(
                    f"image: platform-poc-simulator:dev@sha256:4703537edae293ee118eafafd365b7e1768001859efae4fa3a21c307607fe674",
                    "image: NOT_PINNED",
                ).replace("../../deploy/", f"{HERE.parents[1].as_posix()}/deploy/").replace(
                    "../../tests/poc_lab_isolated/ui-oidc-config.json",
                    f"{HERE.as_posix()}/ui-oidc-config.json",
                ),
                encoding="utf-8",
            )
            unpinned_proc = subprocess.run(
                [sys.executable, str(HERE / "check_isolation.py"), "--compose", str(unpinned_path)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(unpinned_proc.returncode, 1)
            self.assertIn("MISSING_DIGEST_PIN", unpinned_proc.stderr)

            # Verify repo compose.poc-lab.yaml passes cleanly (exit 0)
            repo_proc = subprocess.run(
                [sys.executable, str(HERE / "check_isolation.py"), "--project-name", "poc-lab"],
                capture_output=True,
                text=True,
            )
            self.assertEqual(repo_proc.returncode, 0, repo_proc.stderr)
            self.assertIn("PASS:", repo_proc.stdout)

            # Verify effective project override is rejected by CLI
            override_proc = subprocess.run(
                [sys.executable, str(HERE / "check_isolation.py"), "--project-name", "platform"],
                capture_output=True,
                text=True,
            )
            self.assertEqual(override_proc.returncode, 1)
            self.assertIn("EFFECTIVE_PROJECT_NAME", override_proc.stderr)


class OperatorLoginConfigurationTests(unittest.TestCase):
    def test_lab_uses_https_keycloak_and_persistent_core_directory(self):
        parsed = ci.parse_compose_yaml((HERE / "compose.poc-lab.yaml").read_text(encoding="utf-8"))
        services = parsed["services"]
        kc = services["keycloak"]
        core = services["core"]
        self.assertFalse(kc.get("ports"))
        self.assertIn("--http-enabled=false", kc["command"])
        self.assertIn("--import-realm", kc["command"])
        self.assertEqual(core["depends_on"]["keycloak"]["condition"], "service_healthy")
        env = core["environment"]
        self.assertEqual(env["PLATFORM_OIDC_ISSUER_URI"], "https://keycloak:8443/realms/poc-lab")
        self.assertEqual(env["PLATFORM_SECURITY_DIRECTORIES_PERSISTENCE_ENABLED"], "true")
        self.assertNotIn("JAVA_TOOL_OPTIONS", env)
        self.assertNotIn("JDK_JAVA_OPTIONS", env)
        self.assertIn("-Djavax.net.ssl.trustStore=/certs/core-truststore.p12", " ".join(core["entrypoint"]))

    def test_realm_template_and_directory_seed_match(self):
        realm = json.loads((HERE / "keycloak-realm.json").read_text(encoding="utf-8"))
        seed = (HERE / "operator-directory.sql").read_text(encoding="utf-8")
        self.assertEqual(realm["realm"], "poc-lab")
        self.assertEqual(realm["sslRequired"], "all")
        self.assertFalse(realm["registrationAllowed"])
        client = realm["clients"][0]
        self.assertFalse(client["publicClient"])
        self.assertEqual(client["secret"], "__POC_LAB_CLIENT_SECRET__")
        self.assertFalse(client["implicitFlowEnabled"])
        self.assertFalse(client["serviceAccountsEnabled"])
        users = {u["username"]: u for u in realm["users"]}
        self.assertEqual(users["poc-lab-operator"]["credentials"][0]["value"], "__POC_LAB_OPERATOR_PASSWORD__")
        self.assertEqual(users["poc-lab-denied"]["credentials"][0]["value"], "__POC_LAB_DENIED_PASSWORD__")
        for user in users.values():
            self.assertIn(user["id"], seed)
        self.assertNotIn("credential.reveal", seed)
        self.assertNotIn("DO UPDATE", seed)
        self.assertRegex(seed, r"\('018f0e12-0000-7000-8000-000000000211',\s*'alerts\.read',\s*'TENANT'\)")
        ui_client = realm["clients"][1]
        self.assertEqual(ui_client["clientId"], "poc-lab-ui")
        self.assertTrue(ui_client["publicClient"])
        self.assertNotIn("secret", ui_client)
        self.assertTrue(ui_client["standardFlowEnabled"])
        self.assertFalse(ui_client["implicitFlowEnabled"])
        self.assertFalse(ui_client["directAccessGrantsEnabled"])
        self.assertEqual(ui_client["redirectUris"], ["https://127.0.0.1:41300/oidc/callback"])
        self.assertEqual(ui_client["webOrigins"], ["https://127.0.0.1:41300"])
        self.assertEqual(ui_client["attributes"]["pkce.code.challenge.method"], "S256")
        audience = ui_client["protocolMappers"][0]["config"]["included.custom.audience"]
        self.assertEqual(audience, "platform-core-api")
        config = json.loads((HERE / "ui-oidc-config.json").read_text(encoding="utf-8"))
        self.assertEqual(config["issuer"], "https://keycloak:8443/realms/poc-lab")
        self.assertEqual(config["audience"], "platform-core-api")
        self.assertEqual(config["redirectUri"], "https://127.0.0.1:41300/oidc/callback")
        self.assertTrue(config["authorizationEndpoint"].startswith("https://127.0.0.1:41300/idp/"))
        nginx = (HERE.parents[1] / "ui" / "nginx.conf").read_text(encoding="utf-8")
        self.assertIn("location = /idp {", nginx)
        self.assertIn("location /idp/ {", nginx)
        self.assertIn("return 404;", nginx)
        self.assertIn("proxy_ssl_verify on;", nginx)
        self.assertIn("proxy_ssl_name keycloak;", nginx)
        self.assertIn("proxy_cookie_path ~^/(.*)$ /idp/$1;", nginx)
        self.assertNotIn("proxy_hide_header Content-Security-Policy", nginx)
        self.assertIn('"$request_method $uri $server_protocol"', nginx)
        self.assertNotIn('"$request"', nginx)
        self.assertIn('"$safe_http_referer"', nginx)
        self.assertNotIn('"$http_referer"', nginx)
        self.assertNotIn("login-actions/.+", nginx)
        self.assertNotIn("resources/.+", nginx)
        self.assertNotIn("client_secret", config)

    def test_nginx_idp_allowlist_and_csp_preservation(self):
        if not shutil.which("docker") or not shutil.which("openssl"):
            self.skipTest("docker or openssl CLI unavailable")
        img = "nginx:1.27-alpine"
        if subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}}", img], capture_output=True).returncode != 0:
            self.skipTest(f"{img} not present locally")
        nginx_src = (HERE.parents[1] / "ui" / "nginx.conf").read_text(encoding="utf-8")
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            certs = root / "certs"
            html = root / "html"
            certs.mkdir(mode=0o755)
            html.mkdir(mode=0o755)
            root.chmod(0o755)
            (html / "index.html").write_text("<html>UI_INDEX</html>", encoding="utf-8")
            (root / "oidc-config.json").write_text('{"issuer":"https://keycloak:8443/realms/poc-lab"}', encoding="utf-8")
            subprocess.run(
                ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                 "-keyout", str(certs / "ca.key"), "-out", str(certs / "ca.crt"),
                 "-days", "1", "-subj", "/CN=LabCA", "-addext", "basicConstraints=critical,CA:TRUE"],
                check=True, capture_output=True,
            )
            for cn, san in [("localhost", "DNS:localhost,IP:127.0.0.1"), ("keycloak", "DNS:keycloak")]:
                ext = f"subjectAltName={san}\nextendedKeyUsage=serverAuth\n"
                (certs / f"{cn}.ext").write_text(ext, encoding="utf-8")
                subprocess.run(
                    ["openssl", "req", "-newkey", "rsa:2048", "-nodes",
                     "-keyout", str(certs / f"{cn}.key"), "-out", str(certs / f"{cn}.csr"),
                     "-subj", f"/CN={cn}"],
                    check=True, capture_output=True,
                )
                subprocess.run(
                    ["openssl", "x509", "-req", "-in", str(certs / f"{cn}.csr"),
                     "-CA", str(certs / "ca.crt"), "-CAkey", str(certs / "ca.key"), "-CAcreateserial",
                     "-out", str(certs / f"{cn}.crt"), "-days", "1", "-extfile", str(certs / f"{cn}.ext")],
                    check=True, capture_output=True,
                )
            (certs / "platform-dev.crt").write_text((certs / "localhost.crt").read_text(encoding="utf-8"), encoding="utf-8")
            (certs / "platform-dev.key").write_text((certs / "localhost.key").read_text(encoding="utf-8"), encoding="utf-8")

            # Use a second server block on 127.0.0.1:19443 inside the same --network none nginx to emulate keycloak:8443 TLS + CSP.
            mock_upstream = (
                "\n    server {\n"
                "        listen 19443 ssl;\n"
                "        server_name keycloak;\n"
                "        ssl_certificate /work/certs/keycloak.crt;\n"
                "        ssl_certificate_key /work/certs/keycloak.key;\n"
                "        location / {\n"
                '            add_header Content-Security-Policy "frame-src \'self\'; frame-ancestors \'self\'; object-src \'none\';" always;\n'
                '            return 200 "KC:$request_uri";\n'
                "        }\n"
                "    }\n"
            )
            patched = (
                "pid /tmp/nginx.pid;\n"
                + nginx_src
                .replace("/var/log/nginx/access.log", "/tmp/access.log")
                .replace("/var/log/nginx/error.log", "/tmp/error.log")
                .replace("/etc/nginx/certs/", "/work/certs/")
                .replace("/etc/nginx/oidc-config.json", "/work/oidc-config.json")
                .replace("/usr/share/nginx/html", "/work/html")
                .replace('set $idp_backend "keycloak:8443";', 'set $idp_backend "127.0.0.1:19443";')
                .replace("listen 443 ssl;", "listen 18443 ssl;")
            )
            idx = patched.rfind("}")
            patched = patched[:idx] + mock_upstream + "}\n"
            (root / "nginx.conf").write_text(patched, encoding="utf-8")

            probe_sh = r'''
set -euo pipefail
nginx -t -c /work/nginx.conf
nginx -c /work/nginx.conf
trap 'nginx -s quit -c /work/nginx.conf >/dev/null 2>&1 || true' EXIT
for _ in $(seq 1 30); do
  if curl -sS --cacert /work/certs/ca.crt https://127.0.0.1:18443/ >/dev/null 2>&1; then
    break
  fi
  sleep 0.1
done
for denied in \
  "/idp" \
  "/idp/" \
  "/idp/admin" \
  "/idp/admin/" \
  "/idp/admin/master/console/" \
  "/idp/realms/master" \
  "/idp/realms/master/" \
  "/idp/realms/poc-lab/account" \
  "/idp/realms/poc-lab/protocol/openid-connect/userinfo" \
  "/idp/realms/poc-lab/protocol/openid-connect/certs" \
  "/idp/realms/poc-lab/.well-known/openid-configuration" \
  "/idp/resources/../admin" \
  "/idp/realms/poc-lab/login-actions/../../admin" \
  "/idp/resources/..;/admin" \
  "/idp/resources/..%3B/admin" \
  "/idp/resources/foo;jsessionid=1/login.css" \
  "/idp/realms/poc-lab/login-actions/..;/admin" \
  "/idp/realms/poc-lab/protocol/openid-connect/auth;jsessionid=1" \
  "/idp/realms/poc-lab/protocol/openid-connect/auth/extra"
do
  code="$(curl -sS --cacert /work/certs/ca.crt -o /dev/null -w '%{http_code}' "https://127.0.0.1:18443${denied}")"
  if [[ "$code" != "404" ]]; then
    echo "FAIL_DENIED ${denied} code=${code}"
    exit 1
  fi
done
for item in \
  "/idp/realms/poc-lab/protocol/openid-connect/auth?client_id=poc-lab-ui|KC:/realms/poc-lab/protocol/openid-connect/auth?client_id=poc-lab-ui" \
  "/idp/realms/poc-lab/protocol/openid-connect/token|KC:/realms/poc-lab/protocol/openid-connect/token" \
  "/idp/realms/poc-lab/protocol/openid-connect/logout|KC:/realms/poc-lab/protocol/openid-connect/logout" \
  "/idp/realms/poc-lab/protocol/openid-connect/logout/logout-confirm|KC:/realms/poc-lab/protocol/openid-connect/logout/logout-confirm" \
  "/idp/realms/poc-lab/login-actions/authenticate?session_code=abc|KC:/realms/poc-lab/login-actions/authenticate?session_code=abc" \
  "/idp/resources/ab12/login/keycloak/css/login.css|KC:/resources/ab12/login/keycloak/css/login.css"
do
  p="${item%%|*}"
  expect="${item#*|}"
  hdrs="/tmp/hdrs"
  body="$(curl -sS --cacert /work/certs/ca.crt -D "$hdrs" -w '\nHTTP=%{http_code}' "https://127.0.0.1:18443${p}")"
  echo "$body" | grep -q "HTTP=200" || { echo "FAIL_ALLOWED_STATUS ${p}: ${body}"; cat /tmp/error.log || true; exit 1; }
  echo "$body" | grep -qF "$expect" || { echo "FAIL_ALLOWED_BODY ${p}: ${body}"; exit 1; }
  grep -iq "Content-Security-Policy:.*frame-ancestors 'self'" "$hdrs" || { echo "FAIL_CSP ${p}"; cat "$hdrs"; exit 1; }
done
curl -sS --cacert /work/certs/ca.crt -o /dev/null "https://127.0.0.1:18443/oidc/callback?state=MARK_STATE_123&code=MARK_QUERY_SECRET_777"
curl -sS --cacert /work/certs/ca.crt -o /dev/null \
  -H "Referer: https://127.0.0.1:18443/oidc/callback?state=MARK_STATE_123&code=MARK_REFERER_SECRET_888#fragment=MARK_FRAG_999" \
  "https://127.0.0.1:18443/"
nginx -s quit -c /work/nginx.conf
for _ in $(seq 1 20); do
  [[ -s /tmp/access.log ]] && grep -q "https://127.0.0.1:18443/oidc/callback" /tmp/access.log && break
  sleep 0.1
done
grep -q '"http_referrer":"https://127.0.0.1:18443/oidc/callback"' /tmp/access.log || { echo "FAIL_SAFE_REFERER"; cat /tmp/access.log; exit 1; }
for leaked in "MARK_STATE_123" "MARK_QUERY_SECRET_777" "MARK_REFERER_SECRET_888" "MARK_FRAG_999"; do
  if grep -qF "$leaked" /tmp/access.log; then
    echo "FAIL_LOG_LEAK ${leaked}"
    cat /tmp/access.log
    exit 1
  fi
done
echo "NGINX_ALLOWLIST_AND_CSP_OK"
'''
            res = subprocess.run(
                ["docker", "run", "--rm", "--pull=never", "--network", "none",
                 "-v", f"{root}:/work:ro", "-i", img, "sh", "-s"],
                input=probe_sh, text=True, capture_output=True, timeout=30,
            )
            self.assertEqual(res.returncode, 0, res.stderr + "\n" + res.stdout)
            self.assertIn("NGINX_ALLOWLIST_AND_CSP_OK", res.stdout)

    def test_smoke_runner_sends_operator_token_to_tenant_requests(self):
        smoke = HERE.parent / "stage1_smoke" / "run_smoke.sh"
        if not smoke.exists():
            self.skipTest("smoke runner is supplied by a separate change")
        text = smoke.read_text(encoding="utf-8")
        self.assertIn("prepare_operator_login.sh", text)
        self.assertIn("operator-directory.sql", text)
        tenant_requests = [line for line in text.splitlines() if "https://core:8443/api/v1/tenants/" in line]
        self.assertGreaterEqual(len(tenant_requests), 5)
        self.assertEqual(text.count("-K /client/auth.conf"), 8)
        polling = text[text.index("# STEP 5a:"):text.index("# STEP 6:")]
        self.assertIn("-K /client/auth.conf", polling)
        self.assertIn('\\"protocol\\":\\"ICMP\\"', polling)
        self.assertIn("created_icmp_entity_id", polling)
        step6ab = text[text.index("# STEP 6a:"):text.index("# STEP 7:")]
        self.assertIn("stage1_tenant_get", step6ab)
        self.assertIn("icmp.packet_loss_pct", step6ab)
        self.assertNotIn("SKIP | step6a_icmp_metrics", step6ab)

    def test_compose_leaves_secret_key_empty_by_default_and_lab_prepare_reuses_key(self):
        import re
        import shutil
        import subprocess

        root = HERE.parents[1]
        lab_parsed = ci.parse_compose_yaml((HERE / "compose.poc-lab.yaml").read_text(encoding="utf-8"))
        lab_core = lab_parsed["services"]["core"]
        self.assertEqual((lab_core.get("environment") or {}).get("PLATFORM_SECRET_KEY_FILE"), "${PLATFORM_SECRET_KEY_FILE:-}")
        self.assertNotIn("/tmp/platform-secret.key", " ".join(lab_core.get("entrypoint") or []))

        main_text = (root / "compose.yaml").read_text(encoding="utf-8")
        self.assertNotIn("/tmp/platform-secret.key", main_text)
        for svc_name in ("core", "core-standby"):
            match = re.search(rf"(?ms)^  {svc_name}:\n(.*?)(?=^  [a-z0-9-]+:\n|\Z)", main_text)
            self.assertIsNotNone(match, svc_name)
            block = match.group(1)
            self.assertIn("PLATFORM_SECRET_KEY_FILE: ${PLATFORM_SECRET_KEY_FILE:-}", block, svc_name)
            self.assertNotIn("entrypoint:", block, svc_name)

        if not shutil.which("openssl"):
            self.skipTest("openssl CLI unavailable")
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pki = tmp_path / "certs"
            pki.mkdir()
            env_file = tmp_path / "lab.env"
            env_file.touch()
            subprocess.run(
                ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                 "-keyout", str(pki / "ca.key"), "-out", str(pki / "ca.crt"),
                 "-days", "1", "-subj", "/CN=test-ca"],
                check=True, capture_output=True, text=True,
            )
            out_dir = tmp_path / "keycloak"
            subprocess.run(
                ["bash", str(HERE / "prepare_operator_login.sh"), str(pki), str(out_dir), str(env_file)],
                check=True, capture_output=True, text=True,
            )
            key_path = out_dir / "core" / "secret.key"
            self.assertTrue(key_path.is_file())
            first_key = key_path.read_text(encoding="utf-8")
            self.assertIn("PLATFORM_SECRET_KEY_FILE=/run/poc-ncm/secret.key", env_file.read_text(encoding="utf-8"))

            subprocess.run(
                ["bash", str(HERE / "prepare_operator_login.sh"), str(pki), str(out_dir), str(env_file)],
                check=True, capture_output=True, text=True,
            )
            self.assertEqual(first_key, key_path.read_text(encoding="utf-8"))


class SensorIdentityConfigurationTests(unittest.TestCase):
    def test_lab_sensor_ids_match_core_development_enrollment(self):
        parsed = ci.parse_compose_yaml((HERE / "compose.poc-lab.yaml").read_text(encoding="utf-8"))
        bootstrap = (HERE.parents[1] / "core/src/main/java/com/platform/core/sensorcontrol/DevSensorEnrollmentBootstrap.java").read_text(encoding="utf-8")
        for service, expected in (("sensor-net", "sensor-net-01"), ("sensor-infra", "sensor-infra-01")):
            self.assertEqual(parsed["services"][service]["environment"]["PLATFORM_SENSOR_ID"], expected)
            self.assertIn('"' + expected + '"', bootstrap)

    def test_smoke_accepts_published_or_empty_desired_state(self):
        smoke = HERE.parent / "stage1_smoke" / "run_smoke.sh"
        if not smoke.exists():
            self.skipTest("smoke runner is supplied by a separate change")
        text = smoke.read_text(encoding="utf-8")
        start = text.index('if [[ "$sensor_status_code" == "200"')
        end = text.index("# STEP 4a: Operator login")
        block = text[start:end]
        block = 'sensor_status_code="$TEST_STATUS"\nsensor_ds_code="$TEST_DESIRED"\n' + block
        cases = [
            ("200", "200", "sensor-net-01", "PASS"),
            ("200", "204", "sensor-net-01", "PASS"),
            ("200", "401", "sensor-net-01", "FAIL"),
            ("200", "404", "sensor-net-01", "FAIL"),
            ("401", "204", "sensor-net-01", "FAIL"),
            ("200", "204", "poc-lab-sensor-net-01", "FAIL"),
            ("200", "204", "", "FAIL"),
        ]
        for status, desired, identity, expected in cases:
            with self.subTest(status=status, desired=desired, identity=identity):
                script = r"""
set -euo pipefail
sensor_status_resp="$TEST_STATUS_RESPONSE"
sensor_ds_resp=$'HTTP_CODE='"$TEST_DESIRED"
sensor_net_logs=""
PROJECT_NAME=poc-lab ENV_FILE=unused COMPOSE_BASE=unused OVERRIDE_FILE=unused
docker() { :; }
record_pass() { echo PASS; }
record_fail() { echo FAIL; }
record_defect() { :; }
""" + block
                import os
                env = dict(os.environ)
                env["TEST_STATUS_RESPONSE"] = json.dumps({"sensor_identity": identity}) + "\nHTTP_CODE=" + status
                env["TEST_STATUS"] = status
                env["TEST_DESIRED"] = desired
                result = subprocess.run(["bash", "-c", script], env=env, text=True, capture_output=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.strip(), expected, result.stderr)

    def test_unit_test_scripts_never_retag_lab_pinned_images(self) -> None:
        import re

        repo_root = HERE.parent.parent
        lab_compose = ci.parse_compose_yaml((HERE / "compose.poc-lab.yaml").read_text(encoding="utf-8"))
        lab_targets = ci.parse_compose_yaml((HERE / "compose.lab-targets.yaml").read_text(encoding="utf-8"))

        for svc_name in ("core", "ui", "sensor-net", "sensor-infra", "analytics"):
            tag = str(lab_compose["services"][svc_name]["image"]).split("@", 1)[0]
            self.assertTrue(
                tag.endswith(":poc-lab"),
                f"compose.poc-lab.yaml service {svc_name} must use a :poc-lab tag, got {tag}",
            )

        pinned_tags: set[str] = set()
        for parsed in (lab_compose, lab_targets):
            for svc in parsed["services"].values():
                pinned_tags.add(str(svc["image"]).split("@", 1)[0])

        compose_files = [
            repo_root / "compose.yaml",
            repo_root / "compose.kafka-guarded.yaml",
        ]
        for candidate in sorted((repo_root / "tests").glob("*/compose*.yaml")):
            if candidate.parent != HERE:
                compose_files.append(candidate)

        def extract_compose_service_images(text: str) -> list[tuple[str, bool, str]]:
            services: list[tuple[str, bool, str]] = []
            in_services = False
            svc_indent: int | None = None
            attr_indent: int | None = None
            cur_svc: str | None = None
            has_build = False
            cur_image = ""

            def flush() -> None:
                if cur_svc is not None and cur_image:
                    services.append((cur_svc, has_build, cur_image))

            for raw_line in text.splitlines():
                stripped = raw_line.strip()
                if not stripped or stripped.startswith("#"):
                    continue
                indent = len(raw_line) - len(raw_line.lstrip(" "))
                if not in_services:
                    if indent == 0 and stripped.startswith("services:"):
                        in_services = True
                    continue
                if indent == 0:
                    break
                if svc_indent is None or indent <= svc_indent:
                    flush()
                    svc_indent = indent
                    attr_indent = None
                    cur_svc = stripped.split(":", 1)[0].strip()
                    has_build = False
                    cur_image = ""
                    continue
                if attr_indent is None:
                    attr_indent = indent
                if indent == attr_indent:
                    key, _, val = stripped.partition(":")
                    key = key.strip()
                    val = val.split("#", 1)[0].strip().strip("\"'")
                    if key == "build":
                        has_build = True
                    elif key == "image" and val:
                        cur_image = val
            flush()
            return services

        for compose_file in compose_files:
            if not compose_file.exists():
                continue
            for svc_name, has_build, image_ref in extract_compose_service_images(
                compose_file.read_text(encoding="utf-8")
            ):
                tag = image_ref.split("@", 1)[0]
                if has_build or tag.startswith("platform-"):
                    self.assertNotIn(
                        tag,
                        pinned_tags,
                        f"{compose_file.relative_to(repo_root)} service {svc_name} uses overwritable lab tag {tag}",
                    )

        script_files = [
            repo_root / "Makefile",
            *sorted((repo_root / "scripts").glob("*.sh")),
            *sorted((repo_root / "tests").glob("*.sh")),
            *sorted((repo_root / "tests").glob("*/*.sh")),
            *sorted((repo_root / ".github" / "workflows").glob("*.yml")),
        ]
        assign_re = re.compile(r'^\s*([A-Za-z_][A-Za-z0-9_]*)=["\']?([^"\'\s#]+)["\']?')
        build_tag_re = re.compile(
            r'(?:^|[\s;|&])docker\s+(?:buildx\s+)?build\b[^\n]*?(?:-t|--tag)(?:=|\s+)["\']?([^"\'\s]+)["\']?'
        )
        retag_re = re.compile(
            r'(?:^|[\s;|&])docker\s+tag\s+["\']?[^"\'\s]+["\']?\s+["\']?([^"\'\s]+)["\']?'
        )

        def expand_vars(token: str, env_map: dict[str, str]) -> str:
            for key, val in env_map.items():
                token = token.replace(f"${{{key}}}", val).replace(f"${key}", val)
            return token

        for script in script_files:
            if not script.exists():
                continue
            body = script.read_text(encoding="utf-8")
            env_map: dict[str, str] = {}
            for line in body.splitlines():
                m = assign_re.match(line)
                if m:
                    env_map[m.group(1)] = m.group(2)

            joined = body.replace("\\\n", " ")
            rel = script.relative_to(repo_root)
            for pattern in (build_tag_re, retag_re):
                for match in pattern.finditer(joined):
                    target = expand_vars(match.group(1), env_map).split("@", 1)[0]
                    self.assertNotIn(
                        target,
                        pinned_tags,
                        f"{rel} builds or retags lab-pinned image {target}",
                    )
            for tag in pinned_tags:
                self.assertNotIn(f"-t {tag}", joined, f"{rel} overwrites lab tag {tag}")
                self.assertNotIn(f'-t "{tag}"', joined, f"{rel} overwrites lab tag {tag}")
                self.assertNotIn(f"--tag {tag}", joined, f"{rel} overwrites lab tag {tag}")
                self.assertNotIn(f"--tag={tag}", joined, f"{rel} overwrites lab tag {tag}")
                self.assertNotIn(f"docker tag {tag}", joined, f"{rel} retags {tag}")

        ui_test = (HERE.parent / "test-ui-core-unavailable-resilience.sh").read_text(encoding="utf-8")
        self.assertIn('UI_IMAGE="platform-ui:resilience-test-$$"', ui_test)
        self.assertIn('docker rmi "${UI_IMAGE}"', ui_test)


if __name__ == "__main__":
    unittest.main(verbosity=2)
