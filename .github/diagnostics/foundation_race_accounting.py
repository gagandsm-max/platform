#!/usr/bin/env python3
"""Diagnostic-only accounting for the immutable 2026-11-30 foundation probes."""
import argparse
import collections
import json
from pathlib import Path
import sys
import tempfile
import unittest


REQUIRED = {
    "sensor": {
        "platform/sensor/internal/integration/snmp": [
            "TestSEC_SEN_001_CrossTenantEntityIsolation",
            "TestSEC_SEN_001_IdentityRequiresTenant",
            "TestSEC_SEN_001_SysUpTimesBoundedWithSeriesEviction",
            "TestSEC_SEN_002_TargetValidation",
            "TestSEC_SEN_002_HostnameDestinationPinnedBeforeDial",
            "TestSEC_SEN_002_DNSFailureAndWhollyProhibitedPreventExecution",
        ],
        "platform/sensor/internal/protocol/snmp": [
            "TestContextCancellationClosesTransportAndTerminatesWatcher",
            "TestDeadlineExpirationTerminatesWatcher",
            "TestConnectionCloseOnCompletion",
            "TestConnectionCloseAfterOperationError",
            "TestConnectionCloseAfterConnectError",
            "TestTransientRetryUsesFreshSession",
            "TestConcurrentIndependentRequestsDoNotShareCredentialsOrSessions",
            "TestSchedulerContextCancellationPropagates",
        ],
        "platform/sensor/internal/protocol/synthetic": [
            "TestSEC_SEN_002_SyntheticDestinationPolicy",
            "TestSEC_SEN_002_SyntheticResolvedDestinationPolicy",
            "TestSEC_SEN_002_DNSResolverResolvedDestinationPolicy",
            "TestSEC_SEN_002_DNSResolverPermittedResolvedDestination",
        ],
        "platform/sensor/internal/integration/icmp": [
            "TestSEC_SEN_002_ICMPDestinationPolicy",
        ],
    },
    "agent": {
        "platform/agent/common/telemetry": [
            "TestTelemetryNormalizeSuccess",
            "TestTelemetryNormalizeRejections",
            "TestNormalizeCounter64PreservesExactOne",
            "TestObservationNumericZeroWireCompatibility",
            "TestNormalizeCounter64RejectsDualNumericValue",
            "TestObservationMarshalRejectsMalformedCounterState",
            "TestObservationUnmarshalRejectsMalformedCounter64JSON",
        ],
        "platform/agent/common/client": [
            "TestCounter64ExactOneSurvivesQueueReopenAndHTTPSTransport",
        ],
        "platform/agent/common": [
            "TestAgentSchedulerPersistsExactOneWithOrdinaryScalar",
        ],
    },
}

PLANS = {
    "sensor": [
        {
            "name": "sensor-race",
            "format": "jsonl",
            "argv": [
                "go", "test", "-race", "-count=1", "-json", "-timeout=8m",
                "./internal/integration/snmp", "./internal/protocol/snmp",
                "./internal/protocol/synthetic", "./internal/integration/icmp",
            ],
            "packages": list(REQUIRED["sensor"]),
        },
    ],
    "agent": [
        {
            "name": "agent-race-telemetry-client",
            "format": "jsonl",
            "argv": [
                "go", "test", "-race", "-count=1", "-json", "-timeout=8m",
                "./common/telemetry", "./common/client",
            ],
            "packages": [
                "platform/agent/common/telemetry", "platform/agent/common/client",
            ],
        },
        {
            "name": "agent-race-scheduler",
            "format": "jsonl",
            "argv": [
                "go", "test", "-race", "-count=1", "-json", "-timeout=4m",
                "-run", "^TestAgentSchedulerPersistsExactOneWithOrdinaryScalar$",
                "./common",
            ],
            "packages": ["platform/agent/common"],
        },
        {
            "name": "agent-vet",
            "format": "log",
            "argv": [
                "go", "vet", "./common/telemetry", "./common/client", "./common",
            ],
            "packages": [],
        },
    ],
}


def reject_constant(value):
    raise ValueError("non-JSON numeric constant: " + value)


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON key: " + key)
        result[key] = value
    return result


def check(evidence, plan, required):
    errors, skipped, summaries, receipts = [], [], {}, []
    for command in plan:
        name = command["name"]

        def read(suffix):
            try:
                return (evidence / (name + suffix)).read_text(encoding="utf-8")
            except (OSError, UnicodeError) as exc:
                errors.append(f"{name}{suffix}: {exc}")
                return ""

        argv = read(".argv").splitlines()
        if argv != command["argv"]:
            errors.append(f"{name}: command argv differs from the fixed plan")
        exit_text = read(".exit").strip()
        exit_code = int(exit_text) if exit_text.isdecimal() else None
        receipts.append({"command": name, "argv": argv, "exit": exit_code})
        if exit_code != 0:
            errors.append(f"{name}: nonzero or missing command exit {exit_code}")
        stderr = read(".stderr.log")
        raw = read("." + command["format"])
        if "WARNING: DATA RACE" in stderr or "WARNING: DATA RACE" in raw:
            errors.append(f"{name}: race detector warning present")
        if command["format"] != "jsonl":
            continue
        if not raw or not raw.endswith("\n"):
            errors.append(f"{name}: empty or unterminated JSONL stream")
        states = {
            package: {"started": False, "terminal": None, "tests": {}, "output": collections.defaultdict(list)}
            for package in command["packages"]
        }
        for number, line in enumerate(raw.splitlines(), 1):
            where = f"{name}:{number}"
            try:
                event = json.loads(line, object_pairs_hook=unique_object, parse_constant=reject_constant)
            except (ValueError, TypeError) as exc:
                errors.append(f"{where}: invalid JSON: {exc}")
                continue
            if not isinstance(event, dict):
                errors.append(f"{where}: event is not an object")
                continue
            action, package, test = event.get("Action"), event.get("Package"), event.get("Test")
            if action in ("build-start", "build-output", "build-fail"):
                if not isinstance(event.get("ImportPath"), str) or not event["ImportPath"]:
                    errors.append(f"{where}: malformed build event")
                if action == "build-fail":
                    errors.append(f"{where}: build failure")
                continue
            if action == "fail":
                errors.append(f"{where}: FAIL event for {package}/{test or '<package>'}")
            if package not in states:
                errors.append(f"{where}: unexpected or missing package {package!r}")
                continue
            if test is not None and (not isinstance(test, str) or not test):
                errors.append(f"{where}: invalid test name")
                continue
            state = states[package]
            if state["terminal"] is not None:
                errors.append(f"{where}: event after package terminal result")
            if action == "output":
                if not isinstance(event.get("Output"), str):
                    errors.append(f"{where}: output event without string Output")
                else:
                    state["output"][test].append(event["Output"])
                continue
            if action == "start":
                if test is not None or state["started"]:
                    errors.append(f"{where}: duplicate or malformed package start")
                state["started"] = True
                continue
            if not state["started"]:
                errors.append(f"{where}: event before package start")
            if action == "run" and test:
                if test in state["tests"]:
                    errors.append(f"{where}: duplicate test run {test}")
                state["tests"][test] = None
            elif action in ("pause", "cont") and test:
                if test not in state["tests"] or state["tests"][test] is not None:
                    errors.append(f"{where}: invalid test lifecycle for {test}")
            elif action in ("pass", "skip", "fail"):
                if test:
                    if test not in state["tests"] or state["tests"][test] is not None:
                        errors.append(f"{where}: terminal result without one live test {test}")
                    state["tests"][test] = action
                else:
                    state["terminal"] = action
            else:
                errors.append(f"{where}: unsupported or malformed event action {action!r}")
        for package, state in states.items():
            if not state["started"] or state["terminal"] != "pass":
                errors.append(f"{name}: package {package} did not start and finish PASS")
            expected = required.get(package, [])
            for test in expected:
                if state["tests"].get(test) != "pass":
                    errors.append(f"{name}: required test {package}/{test} did not PASS")
            for test, status in state["tests"].items():
                if status is None:
                    errors.append(f"{name}: unterminated test {package}/{test}")
                if status == "skip":
                    critical = test.split("/", 1)[0] in expected
                    skipped.append({
                        "package": package, "test": test, "critical": critical,
                        "accepted_coverage": False,
                        "reason_output": "".join(state["output"][test])[-4000:],
                    })
                    if critical:
                        errors.append(f"{name}: skipped required test or its subcase {package}/{test}")
            counts = collections.Counter(state["tests"].values())
            summaries[package] = {
                "package_terminal": state["terminal"],
                "top_level_pass": sum(status == "pass" and "/" not in test for test, status in state["tests"].items()),
                "subtest_pass": sum(status == "pass" and "/" in test for test, status in state["tests"].items()),
                "test_event_counts": {str(key): value for key, value in counts.items()},
                "required_top_level_count": len(expected),
                "required_top_level_pass": sum(state["tests"].get(test) == "pass" for test in expected),
            }
    return {
        "status": "PASS" if not errors else "FAIL",
        "scope": "Existing tests at immutable source commits; not native collector or full E2E certification.",
        "commands": receipts, "packages": summaries, "skipped_uncovered": skipped, "errors": errors,
    }


class AccountingTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name)
        self.package = "platform/fixture"
        self.plan = [{"name": "race", "format": "jsonl", "argv": ["go", "test", "-race"], "packages": [self.package]}]
        self.required = {self.package: ["TestRequired"]}
        self.events = [
            {"Action": "start", "Package": self.package},
            {"Action": "run", "Package": self.package, "Test": "TestRequired"},
            {"Action": "pass", "Package": self.package, "Test": "TestRequired"},
            {"Action": "pass", "Package": self.package},
        ]

    def result(self, events=None, raw=None, exit_code="0\n", argv="go\ntest\n-race\n", stderr=""):
        if raw is None:
            raw = "".join(json.dumps(event) + "\n" for event in (self.events if events is None else events))
        for suffix, value in {".jsonl": raw, ".exit": exit_code, ".argv": argv, ".stderr.log": stderr}.items():
            (self.path / ("race" + suffix)).write_text(value)
        return check(self.path, self.plan, self.required)

    def test_valid_pass(self):
        self.assertEqual(self.result()["status"], "PASS")

    def test_missing_required_test(self):
        self.assertEqual(self.result(events=[self.events[0], self.events[-1]])["status"], "FAIL")

    def test_required_skip(self):
        self.events[2]["Action"] = "skip"
        self.assertEqual(self.result()["status"], "FAIL")

    def test_noncritical_skip_is_uncovered(self):
        self.events[-1:-1] = [
            {"Action": "run", "Package": self.package, "Test": "TestOptional"},
            {"Action": "skip", "Package": self.package, "Test": "TestOptional"},
        ]
        result = self.result()
        self.assertEqual(result["status"], "PASS")
        self.assertEqual(result["skipped_uncovered"][0]["accepted_coverage"], False)

    def test_critical_subcase_skip(self):
        self.events[2:2] = [
            {"Action": "run", "Package": self.package, "Test": "TestRequired/subcase"},
            {"Action": "skip", "Package": self.package, "Test": "TestRequired/subcase"},
        ]
        self.assertEqual(self.result()["status"], "FAIL")

    def test_failure_anywhere(self):
        self.events[2]["Action"] = "fail"
        self.assertEqual(self.result()["status"], "FAIL")

    def test_missing_package_terminal(self):
        self.assertEqual(self.result(events=self.events[:-1])["status"], "FAIL")

    def test_truncated_stream(self):
        raw = "".join(json.dumps(event) + "\n" for event in self.events).rstrip("\n")
        self.assertEqual(self.result(raw=raw)["status"], "FAIL")

    def test_invalid_json(self):
        self.assertEqual(self.result(raw='{"Action":\n')["status"], "FAIL")

    def test_duplicate_json_key(self):
        raw = '{"Action":"fail","Action":"pass","Package":"platform/fixture"}\n'
        self.assertEqual(self.result(raw=raw)["status"], "FAIL")

    def test_nonzero_exit(self):
        self.assertEqual(self.result(exit_code="1\n")["status"], "FAIL")

    def test_changed_command(self):
        self.assertEqual(self.result(argv="go\ntest\n")["status"], "FAIL")

    def test_race_warning_on_stderr(self):
        self.assertEqual(self.result(stderr="WARNING: DATA RACE\n")["status"], "FAIL")

    def test_unterminated_test(self):
        self.assertEqual(self.result(events=[self.events[0], self.events[1], self.events[-1]])["status"], "FAIL")

    def test_missing_second_package(self):
        self.plan[0]["packages"].append("platform/missing")
        self.assertEqual(self.result()["status"], "FAIL")

    def test_no_package_start(self):
        self.assertEqual(self.result(events=self.events[1:])["status"], "FAIL")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--component", choices=sorted(PLANS))
    parser.add_argument("--evidence", type=Path)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        suite = unittest.defaultTestLoader.loadTestsFromTestCase(AccountingTests)
        return 0 if unittest.TextTestRunner(verbosity=2).run(suite).wasSuccessful() else 1
    if not args.component or not args.evidence:
        parser.error("--component and --evidence are required outside --self-test")
    report = check(args.evidence, PLANS[args.component], REQUIRED[args.component])
    report["component"] = args.component
    encoded = json.dumps(report, indent=2, sort_keys=True) + "\n"
    (args.evidence / "accounting.json").write_text(encoded)
    print(encoded, end="")
    return 0 if report["status"] == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main())
