"""Synthetic controls for partial SEC03 preparation, never a product run."""
import copy
import json
from pathlib import Path
import subprocess
import sys
import unittest
from sec03_preparation import (Blocked, create_requests, edit_requests, ack_requests,
                               assess_created, assess_edited, assess_acknowledged,
                               assess_denied_status, preparation_status)

TENANT = "018f0e0a-0000-7000-8000-000000000001"
ENTITY = "018f0e0a-0000-7000-8000-000000000002"
ALERT = "018f0e0a-0000-7000-8000-000000000003"
ACTOR = "018f0e0a-0000-7000-8000-000000000004"


class Sec03Tests(unittest.TestCase):
    def entity(self, name="poc-sec03-fixture-created"):
        return {"tenantId": TENANT, "entityId": ENTITY, "entityType": "NETWORK_DEVICE",
                "displayName": name, "description": "synthetic SEC03 fixture", "lifecycleState": "DISCOVERED"}

    def alert(self):
        return {"alertId": ALERT, "entityId": ENTITY, "policyId": ACTOR,
                "lifecycleState": "NEW", "version": 7, "occurrenceCount": 2}

    def ack_fixture(self):
        before = self.alert()
        after = {**before, "lifecycleState": "ACKNOWLEDGED", "version": 8}
        old = [{"seq": 1, "toState": "NEW"}]
        new = old + [{"seq": 2, "fromState": "NEW", "toState": "ACKNOWLEDGED",
                      "actorId": ACTOR, "reason": "poc-sec03-fixture-ack"}]
        return before, after, old, new

    def test_requests_use_only_existing_routes_and_exact_versions(self):
        create = create_requests(TENANT, ACTOR, "fixture")
        self.assertEqual(["administrator", "read-only"], [r["role"] for r in create])
        self.assertTrue(all(r["method"] == "POST" for r in create))
        self.assertTrue(all(r["body"]["lifecycleState"] == "DISCOVERED" for r in create))
        edits = edit_requests(TENANT, ENTITY, "fixture")
        self.assertTrue(all(r["method"] == "PUT" and r["path"].endswith(ENTITY) for r in edits))
        acks = ack_requests(TENANT, self.alert(), "fixture")
        self.assertEqual(["read-only", "administrator"], [r["role"] for r in acks])
        self.assertTrue(all(r["path"].endswith(ALERT + ":acknowledge") and r["body"]["expectedVersion"] == 7 for r in acks))
        self.assertFalse(any(r["method"] == "DELETE" for r in create + edits + acks))

    def test_create_requires_real_identity_fields_and_persisted_readback(self):
        expected = create_requests(TENANT, ACTOR, "fixture")[0]["body"]
        response = {**expected, "tenantId": TENANT, "entityId": ENTITY}
        self.assertEqual({"created_readback_matches": True}, assess_created(TENANT, expected, 201, response, 200, response))
        for code, readcode, changed in ((200, 200, response), (201, 404, {}), (201, 200, {**response, "tenantId": ACTOR}), (201, 200, {})):
            with self.subTest():
                with self.assertRaises(Blocked): assess_created(TENANT, expected, code, response, readcode, changed)

    def test_edit_must_change_then_persist_the_exact_entity(self):
        before = self.entity("old fixture name")
        expected = edit_requests(TENANT, ENTITY, "fixture")[0]["body"]
        after = {**before, **expected}
        self.assertTrue(assess_edited(TENANT, ENTITY, before, expected, 200, after, 200, after)["edited_readback_matches"])
        for changed in (before, {**after, "entityId": ACTOR}, {**after, "tenantId": ACTOR}):
            with self.subTest():
                with self.assertRaises(Blocked): assess_edited(TENANT, ENTITY, before, expected, 200, after, 200, changed)
        with self.assertRaises(Blocked): assess_edited(TENANT, ENTITY, after, expected, 200, after, 200, after)

    def test_ack_requires_new_persisted_state_version_and_own_actor_event(self):
        before, after, old, new = self.ack_fixture()
        self.assertTrue(assess_acknowledged(before, 200, after, 200, after, old, new, ACTOR, "fixture")["ack_readback_and_event_match"])
        for changed in (before, {**after, "alertId": ACTOR}, {**after, "version": 7}, {**after, "occurrenceCount": 3}):
            with self.subTest():
                with self.assertRaises(Blocked): assess_acknowledged(before, 200, after, 200, changed, old, new, ACTOR, "fixture")
        for events in (old, [*old, {**new[-1], "actorId": ENTITY}], [*old, {**new[-1], "toState": "NEW"}]):
            with self.assertRaises(Blocked): assess_acknowledged(before, 200, after, 200, after, old, events, ACTOR, "fixture")

    def test_already_acknowledged_or_resolved_is_not_a_positive_control(self):
        for state in ("ACKNOWLEDGED", "RESOLVED", "CLOSED", "INVESTIGATING", "MONITORING_RECOVERY"):
            with self.subTest(state=state):
                with self.assertRaises(Blocked): ack_requests(TENANT, {**self.alert(), "lifecycleState": state}, "fixture")

    def test_ack_cannot_drop_or_replace_prior_events(self):
        before, after, old, new = self.ack_fixture()
        for events in ([new[-1]], [{**old[0], "toState": "CHANGED"}, new[-1]], [*old, *new]):
            with self.subTest():
                with self.assertRaises(Blocked): assess_acknowledged(before, 200, after, 200, after, old, events, ACTOR, "fixture")

    def test_empty_create_expectation_cannot_accept_an_unrelated_entity(self):
        with self.assertRaises(Blocked): assess_created(TENANT, {}, 201, self.entity(), 200, self.entity())

    def test_404_401_409_and_csrf_403_never_count_as_permission_denial(self):
        before = self.entity()
        for status in (200, 201, 401, 404, 409):
            with self.assertRaises(Blocked): assess_denied_status(status, before, before)
        # Even exact403 + unchanged state only observes HTTP; no RBAC verdict.
        result = assess_denied_status(403, before, copy.deepcopy(before))
        self.assertEqual("UNVERIFIED", result["rbac_permission_denial"])
        self.assertNotIn("PASS", str(result))
        with self.assertRaises(Blocked): assess_denied_status(403, before, {**before, "displayName": "changed"})
        with self.assertRaises(Blocked): assess_denied_status(403, {}, {})

    def test_delete_and_whole_case_stay_blocked(self):
        status = preparation_status()
        self.assertEqual("BLOCKED", status["parent_case_outcome"])
        self.assertEqual("BLOCKED", status["literal_delete"])
        self.assertEqual("PROPOSAL_ONLY", status["retire_variant"])
        self.assertFalse(status["live_adapter"])

    def test_bad_identity_or_run_refuses_before_any_request_plan(self):
        for tenant, run in (("not-uuid", "fixture"), (TENANT, "../escape"), (TENANT, "")):
            with self.assertRaises(Blocked): create_requests(tenant, ACTOR, run)
        for version in (True, 0, -1, "7"):
            with self.assertRaises(Blocked): ack_requests(TENANT, {**self.alert(), "version": version}, "fixture")

    def test_real_plan_reports_partial_blocked_case_without_live_adapter(self):
        repo = Path(__file__).resolve().parents[2]
        result = subprocess.run([sys.executable, str(Path(__file__).with_name("run_a.py")),
                                 "--workbook", str(repo / "project_documentation/poc/AmrudAi NMS POC Test Cases v2.2.xlsx"),
                                 "--evidence-root", "/tmp/sec03-plan-must-not-write", "--plan", "--test-id", "POC-SEC-03"],
                                capture_output=True, timeout=5)
        self.assertEqual(0, result.returncode)
        row = json.loads(result.stdout)["cases"][0]
        self.assertFalse(row["live_adapter"])
        self.assertEqual("NOT_RUN", row["product_outcome"])
        self.assertEqual("BLOCKED", row["partial_preparation"]["parent_case_outcome"])
        self.assertFalse(Path("/tmp/sec03-plan-must-not-write").exists())

    def test_live_cli_refuses_before_loading_even_a_missing_workbook(self):
        result = subprocess.run([sys.executable, str(Path(__file__).with_name("run_a.py")),
                                 "--workbook", "/nonexistent", "--evidence-root", "/tmp/sec03-no-live", "--live"],
                                capture_output=True, timeout=5)
        self.assertEqual(2, result.returncode)
        self.assertIn(b"remains disabled", result.stderr)
        self.assertFalse(Path("/tmp/sec03-no-live").exists())


if __name__ == "__main__": unittest.main()


class DenyCaptureTests(unittest.TestCase):
    def fixture(self):
        from sec03_preparation import assess_denial_capture
        corr = "poc-sec03-fixture-deny"
        row = {"ts": "2026-12-14T14:00:01.000Z", "component": "platform-core",
               "correlation_id": corr, "message": "security_audit event_id=" + ALERT +
               " correlation_id=" + corr + " tenant_id=" + TENANT +
               " category=AUTHORIZATION action=authorization.deny outcome=DENIED reason=PERMISSION_DENIED metadata={}"}
        state = {"entities": [{"entityId": ENTITY}], "alerts": [], "sensors": []}
        args = dict(status=404, tenant=TENANT, correlation_id=corr,
                    started_utc="2026-12-14T14:00:00Z", ended_utc="2026-12-14T14:00:02Z",
                    response_correlation_id=corr, before=state, after=copy.deepcopy(state),
                    server_logs=json.dumps(row))
        return assess_denial_capture, args, row

    def test_concealment_is_supplementary_never_strict_or_parent_pass(self):
        assess, args, _ = self.fixture()
        actual = assess(**args)
        self.assertTrue(actual["supplementary_concealment404"])
        self.assertFalse(actual["strict_http403"])
        self.assertEqual("BLOCKED", actual["parent_case_outcome"])
        self.assertRegex(actual["protected_state_sha256"], "^[0-9a-f]{64}$")
        self.assertNotIn("PASS", actual.values())
        args["status"] = 403
        strict = assess(**args)
        self.assertTrue(strict["strict_http403"])
        self.assertFalse(strict["supplementary_concealment404"])
        self.assertEqual("BLOCKED", strict["parent_case_outcome"])

    def test_wrong_or_missing_server_permission_deny_never_qualifies(self):
        assess, args, row = self.fixture()
        variants = ["", "not JSON", json.dumps({**row, "component": "ui"}),
                    json.dumps({**row, "ts": "2026-12-14T13:00:00Z"}),
                    json.dumps({**row, "message": row["message"].replace("PERMISSION_DENIED", "CSRF_DENIED")}),
                    json.dumps({**row, "message": row["message"].replace(TENANT, ACTOR)}),
                    json.dumps(row) + "\n" + json.dumps(row)]
        for raw in variants:
            with self.subTest(raw=raw):
                with self.assertRaises(Blocked): assess(**{**args, "server_logs": raw})
        for key, value in (("response_correlation_id", "foreign"), ("status", 200),
                           ("status", 401), ("status", True), ("after", {}),
                           ("before", {}), ("ended_utc", "2026-12-14T13:00:00Z")):
            with self.subTest(key=key):
                with self.assertRaises(Blocked): assess(**{**args, key: value})

    def test_changed_protected_state_and_absent_positive_fixture_refuse(self):
        assess, args, _ = self.fixture()
        changed = copy.deepcopy(args["before"])
        changed["alerts"] = [{"alertId": ALERT}]
        with self.assertRaises(Blocked): assess(**{**args, "after": changed})
        empty = {"entities": [], "alerts": [], "sensors": []}
        with self.assertRaises(Blocked): assess(**{**args, "before": empty, "after": empty})
