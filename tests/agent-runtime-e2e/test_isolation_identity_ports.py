#!/usr/bin/env python3
"""Disposable configuration tests for identity-profile host-port preservation (AUD-CUR-024).

Does not alter the host environment permanently; only sets process env for isolate().
Recorded env vars alone are insufficient — asserts effective rendered port bindings.
"""
from __future__ import annotations

import copy
import importlib.util
import os
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("isolation", ROOT / "isolation.py")
isolation = importlib.util.module_from_spec(spec)
spec.loader.exec_module(isolation)


def _base_config():
    return {
        "name": "compose",
        "services": {
            "sensor-infra": {
                "ports": [{"target": 8444, "published": "28444", "host_ip": "127.0.0.1", "protocol": "tcp"}],
                "volumes": [],
                "environment": {},
                "networks": ["platform"],
            },
            "core": {
                "ports": [{"target": 8443, "published": "28453", "host_ip": "127.0.0.1", "protocol": "tcp"}],
                "volumes": [{"type": "bind", "source": "/repo/deploy/docker/certs", "target": "/certs", "read_only": True}],
                "networks": ["platform"],
            },
            "ui": {
                "ports": [{"target": 443, "published": "23010", "host_ip": "127.0.0.1", "protocol": "tcp"}],
                "volumes": [],
                "networks": ["platform"],
            },
            "keycloak-proxy": {
                "ports": [{"target": 8443, "published": "28445", "host_ip": "127.0.0.1", "protocol": "tcp"}],
                "volumes": [],
                "networks": ["platform"],
            },
            "postgres": {
                "ports": [{"target": 5432, "published": "25432", "host_ip": "127.0.0.1", "protocol": "tcp"}],
                "volumes": [],
                "networks": ["platform"],
            },
        },
        "volumes": {},
        "networks": {"platform": {}},
    }


class IsolationIdentityPortsTest(unittest.TestCase):
    def setUp(self):
        self._prev = os.environ.get("PLATFORM_E2E_IDENTITY")
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name) / "repo"
        self.evidence = Path(self.tmp.name) / "evidence"
        (self.root / "agent").mkdir(parents=True)
        (self.root / "deploy/docker/certs").mkdir(parents=True)
        self.evidence.mkdir(parents=True)

    def tearDown(self):
        if self._prev is None:
            os.environ.pop("PLATFORM_E2E_IDENTITY", None)
        else:
            os.environ["PLATFORM_E2E_IDENTITY"] = self._prev
        self.tmp.cleanup()

    def test_default_profile_wipes_non_receiver_ports(self):
        os.environ["PLATFORM_E2E_IDENTITY"] = "0"
        rendered = isolation.isolate(
            _base_config(), "agent-e2e-testdefault01", self.root, self.evidence
        )
        self.assertEqual(
            rendered["services"]["sensor-infra"]["ports"],
            [{"target": 8444, "published": "0", "host_ip": "127.0.0.1", "protocol": "tcp"}],
        )
        self.assertEqual(rendered["services"]["ui"]["ports"], [])
        self.assertEqual(rendered["services"]["core"]["ports"], [])
        self.assertEqual(rendered["services"]["keycloak-proxy"]["ports"], [])
        self.assertEqual(rendered["services"]["postgres"]["ports"], [])

    def test_identity_profile_preserves_configured_loopback_ports(self):
        os.environ["PLATFORM_E2E_IDENTITY"] = "1"
        rendered = isolation.isolate(
            _base_config(), "agent-e2e-testident001", self.root, self.evidence
        )
        self.assertEqual(
            rendered["services"]["ui"]["ports"][0]["published"], "23010"
        )
        self.assertEqual(
            rendered["services"]["core"]["ports"][0]["published"], "28453"
        )
        self.assertEqual(
            rendered["services"]["keycloak-proxy"]["ports"][0]["published"], "28445"
        )
        for name in ("ui", "core", "keycloak-proxy"):
            port = rendered["services"][name]["ports"][0]
            self.assertEqual(port["host_ip"], "127.0.0.1")
            self.assertNotEqual(str(port["published"]), "0")
        # Default non-identity services still wiped
        self.assertEqual(rendered["services"]["postgres"]["ports"], [])
        # Sensor remains ephemeral
        self.assertEqual(
            rendered["services"]["sensor-infra"]["ports"][0]["published"], "0"
        )

    def test_identity_rejects_ephemeral_keycloak_publish(self):
        os.environ["PLATFORM_E2E_IDENTITY"] = "1"
        cfg = _base_config()
        cfg["services"]["keycloak-proxy"]["ports"] = [
            {"target": 8443, "published": "0", "host_ip": "127.0.0.1", "protocol": "tcp"}
        ]
        with self.assertRaisesRegex(ValueError, "keycloak-proxy"):
            isolation.isolate(cfg, "agent-e2e-testident002", self.root, self.evidence)

    def test_identity_rejects_missing_ui_host_port(self):
        os.environ["PLATFORM_E2E_IDENTITY"] = "1"
        cfg = _base_config()
        cfg["services"]["ui"]["ports"] = []
        with self.assertRaisesRegex(ValueError, "ui"):
            isolation.isolate(cfg, "agent-e2e-testident003", self.root, self.evidence)

    def test_issuer_port_matches_keycloak_publish(self):
        """Effective binding must match configured issuer port 28445."""
        os.environ["PLATFORM_E2E_IDENTITY"] = "1"
        issuer_port = "28445"
        rendered = isolation.isolate(
            _base_config(), "agent-e2e-testident004", self.root, self.evidence
        )
        published = str(rendered["services"]["keycloak-proxy"]["ports"][0]["published"])
        self.assertEqual(published, issuer_port)


if __name__ == "__main__":
    unittest.main()
