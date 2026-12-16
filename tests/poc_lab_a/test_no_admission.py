"""Offline synthetic captures only; never records parent successes."""
import copy
import unittest
from no_admission import (Blocked, preparation, assess_deployment, assess_sensor_restarts,
                          assess_ingress_denial, assess_anonymous_routes, assess_discovery,
                          assess_scope, assess_duplicate)


class NoAdmissionTests(unittest.TestCase):
    def test_inventory_and_boundary_are_literal(self):
        rows = preparation()
        self.assertEqual(20, len(rows))
        self.assertTrue(all(r["live_adapter"] is False and r["product_outcome"] == "NOT_RUN" for r in rows))
        self.assertEqual(3, sum(r["licence_classification"] == "A_INGRESS_ONLY" for r in rows))
        self.assertTrue(next(r for r in rows if r["id"] == "POC-PRV-05")["precondition"])

    def test_deployment_requires_all_exact_health_states_and_exit_zero(self):
        rows = [{"Service": s, "Health": "healthy", "State": "running"} for s in
                ("postgres", "clickhouse", "kafka", "valkey", "core", "ui", "sensor-net")]
        rows += [{"Service": "clickhouse-migrate", "State": "exited", "ExitCode": 0}]
        self.assertTrue(assess_deployment(rows, 0, 300)["component_assertions_satisfied"])
        for bad in (rows[1:], [{**r, "Health": "unhealthy"} if r["Service"] == "core" else r for r in rows], rows + [rows[0]]):
            with self.assertRaises(Blocked): assess_deployment(bad, 0, 299)
        for code, elapsed in ((1, 1), (0, 300.001), (0, float("nan")), (0, -1)):
            with self.assertRaises(Blocked): assess_deployment(rows, code, elapsed)

    def test_enrollment_requires_two_restarts_and_new_real_contact_each_time(self):
        snaps = [[{"sensorId": "sensor-net", "tenantId": "tenant", "status": "ACTIVE",
                   "lastSeenAt": "2026-12-14T14:00:0" + str(i) + "Z", "livenessStatus": "ONLINE"}] for i in (1, 3, 5)]
        now = ["2026-12-14T14:00:0" + str(i) + "Z" for i in (2, 4, 6)]
        self.assertTrue(assess_sensor_restarts(snaps, now, "tenant", "sensor-net")["component_assertions_satisfied"])
        for bad in (snaps[:2], [snaps[0]] * 3, [snaps[0], snaps[1] + snaps[1], snaps[2]]):
            with self.assertRaises(Blocked): assess_sensor_restarts(bad, now, "tenant", "sensor-net")
        bad = copy.deepcopy(snaps); bad[2][0]["tenantId"] = "foreign"
        with self.assertRaises(Blocked): assess_sensor_restarts(bad, now, "tenant", "sensor-net")

    def test_negative_ingress_needs_same_route_positive_and_unchanged_real_snapshot(self):
        before = {"entities": [{"entityId": "fixture"}], "sensors": [], "observations": []}
        args = dict(test_id="POC-ENR-02", denial={"status": 403}, positive={"status": 200},
                    denial_route="/api/v1/telemetry", positive_route="/api/v1/telemetry",
                    before=before, after=copy.deepcopy(before), persisted_for_rejected_identity=0)
        self.assertTrue(assess_ingress_denial(**args)["component_assertions_satisfied"])
        for update in ({"positive": {"status": 404}}, {"denial": {"status": 404}},
                       {"positive_route": "/unrelated"}, {"persisted_for_rejected_identity": 1},
                       {"after": {}}, {"persisted_for_rejected_identity": False}):
            with self.subTest(update=update):
                with self.assertRaises(Blocked): assess_ingress_denial(**{**args, **update})
        # A local TLS client failure does not prove rejection by the server.
        with self.assertRaises(Blocked): assess_ingress_denial(**{**args, "denial": {"tls_error": "NO_CIPHERS_AVAILABLE"}})
        self.assertTrue(assess_ingress_denial(**{**args, "denial": {"tls_server_alert": "TLSV1_ALERT_UNKNOWN_CA"}})["component_assertions_satisfied"])
        with self.assertRaises(Blocked): assess_ingress_denial(**{**args, "test_id": "POC-ENR-03", "denial": {"tls_server_alert": "TLSV1_ALERT_UNKNOWN_CA"}})
        self.assertTrue(assess_ingress_denial(**{**args, "test_id": "POC-ENR-03", "denial": {"tls_server_alert": "SSLV3_ALERT_CERTIFICATE_EXPIRED"}})["component_assertions_satisfied"])
        with self.assertRaises(Blocked): assess_ingress_denial(**{**args, "test_id": "POC-ENR-04", "denial": {"tls_server_alert": "TLSV1_ALERT_UNKNOWN_CA"}})

    def test_anonymous_protection_needs_both_directions_on_all_four_routes(self):
        routes = [{"name": name, "anonymous_status": 401, "authenticated_status": status}
                  for name, status in (("device-list", 200), ("device-create", 201), ("alert-list", 200), ("sensor-list", 200))]
        state = {"entities": [{"entityId": "fixture"}], "alerts": [], "sensors": []}
        self.assertTrue(assess_anonymous_routes(routes, state, state)["component_assertions_satisfied"])
        for bad in (routes[:3], [{**r, "anonymous_status": 200} for r in routes],
                    [{**r, "authenticated_status": 404} for r in routes], routes + [routes[0]]):
            with self.assertRaises(Blocked): assess_anonymous_routes(bad, state, state)

    def fixtures(self):
        return [{"id": "id-" + str(i), "managementIp": "192.0.2." + str(i),
                 "sysName": "D" + str(i).zfill(2), "sysObjectID": "1.3.6.1.4.1.8072"} for i in range(1, 11)]

    def test_discovery_exact_identity_and_immutable_candidate_ids(self):
        expected = self.fixtures(); baseline = copy.deepcopy(expected)
        self.assertTrue(assess_discovery("POC-DSC-01", expected, baseline, elapsed_seconds=299,
                        monitored_ids=[], capacity_before={"used": 0}, capacity_after={"used": 0})["component_assertions_satisfied"])
        with self.assertRaises(Blocked): assess_discovery("POC-DSC-01", expected, baseline[:-1], elapsed_seconds=299,
                        monitored_ids=[], capacity_before={"used": 0}, capacity_after={"used": 0})
        for update in ({"elapsed_seconds": 301}, {"monitored_ids": ["id-1"]},
                       {"capacity_after": {"used": 1}}, {"capacity_before": {}}):
            args = dict(elapsed_seconds=1, monitored_ids=[], capacity_before={"used": 0}, capacity_after={"used": 0})
            with self.subTest(update=update):
                with self.assertRaises(Blocked): assess_discovery("POC-DSC-01", expected, baseline, **{**args, **update})
        self.assertTrue(assess_discovery("POC-DSC-02", expected, baseline, reruns=[baseline, baseline])["component_assertions_satisfied"])
        changed = copy.deepcopy(baseline); changed[0]["id"] = "new-id"
        with self.assertRaises(Blocked): assess_discovery("POC-DSC-02", expected, baseline, reruns=[baseline, changed])

    def test_scope_negative_requires_widened_positive_and_no_inventory_leak(self):
        self.assertTrue(assess_scope("192.0.2.10", [{"managementIp": "192.0.2.1"}], [],
                                    [{"managementIp": "192.0.2.10"}])["component_assertions_satisfied"])
        with self.assertRaises(Blocked): assess_scope("192.0.2.10", [], [], [])
        with self.assertRaises(Blocked): assess_scope("192.0.2.10", [], [{"managementIp": "192.0.2.10"}], [{"managementIp": "192.0.2.10"}])

    def test_duplicate_needs_both_attempts_and_different_ip_positive(self):
        before = [{"id": "D01", "managementIp": "192.0.2.1"}]
        different = before + [{"id": "new", "managementIp": "192.0.2.2"}]
        self.assertTrue(assess_duplicate("192.0.2.1", before, [before, before], different)["component_assertions_satisfied"])
        for stages, positive in (([before], different), ([before, before], before), ([before, different], different)):
            with self.assertRaises(Blocked): assess_duplicate("192.0.2.1", before, stages, positive)

    def test_bootstrap_flag_is_not_a_founder_acknowledgement(self):
        from no_admission import assess_bootstrap_declaration
        self.assertEqual("NOT_RUN", assess_bootstrap_declaration(True, "DEV_BOOTSTRAP")["parent_case_outcome"])
        self.assertTrue(assess_bootstrap_declaration(False, "GOVERNED_ENROLLMENT")["component_assertions_satisfied"])
        for flag, mechanism in (("false", "DEV_BOOTSTRAP"), (False, "DEV_BOOTSTRAP"), (True, "unknown")):
            with self.assertRaises(Blocked): assess_bootstrap_declaration(flag, mechanism)
