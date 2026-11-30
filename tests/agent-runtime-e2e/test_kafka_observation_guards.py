#!/usr/bin/env python3
"""Behavioral checks of the actual Kafka observation helpers; no broker or Docker.

Only the named helper definitions are extracted, so importing a test never starts
the E2E campaign. Consumer stdout/stderr/exit are controlled command-boundary
fixtures, not claimed native Kafka evidence.
"""

import ast
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from types import SimpleNamespace
import unittest


HERE = Path(__file__).resolve().parent
TARGET = "guard.target.metric"
# Source-derived fixture for apache/kafka:3.8.0 (compose.yaml), not a captured run.
# tools/.../ConsoleConsumer.java:process/receive/reportRecordCount and
# config/tools-log4j.properties define this normal idle timeout shape.
IDLE_STDERR = (
    "[2026-11-30 12:00:00,000] ERROR Error processing message, terminating consumer process:  "
    "(org.apache.kafka.tools.consumer.ConsoleConsumer)\n"
    "org.apache.kafka.common.errors.TimeoutException\n"
    "\tat org.apache.kafka.tools.consumer.ConsoleConsumer$ConsumerWrapper.receive(ConsoleConsumer.java:196)\n"
    "\tat org.apache.kafka.tools.consumer.ConsoleConsumer.process(ConsoleConsumer.java:103)\n"
    "Processed a total of 0 messages\n"
)


def record(metric=TARGET):
    return json.dumps({
        "tenantId": "fixture-tenant", "entityId": "fixture-entity",
        "sensorId": "fixture-sensor", "metricId": metric,
        "timestamp": "2026-11-30T12:00:00Z", "value": 1.0,
        "quality": 1, "flags": 0, "sequenceId": "fixture-sequence",
        "sourceProtocol": "AGENT_HOST", "labels": {"interface": "a|b"},
    }, separators=(",", ":")) + "\n"


def fixtures(stdout="", stderr=IDLE_STDERR, rc=0):
    return [{"stdout": stdout, "stderr": stderr, "rc": rc} for _ in range(3)]


def load_python_helpers():
    path = HERE / "sequence_disposition.py"
    parsed = ast.parse(path.read_text(), filename=str(path))
    definitions = []
    for node in parsed.body:
        if isinstance(node, ast.Assign) and any(
            isinstance(target, ast.Name) and target.id.startswith("_KAFKA_")
            for target in node.targets
        ):
            definitions.append(node)
        elif isinstance(node, ast.FunctionDef) and node.name == "_stderr_only_idle_timeout":
            definitions.append(node)
        elif isinstance(node, ast.ClassDef) and node.name == "Matrix":
            definitions.extend(child for child in node.body
                               if isinstance(child, ast.FunctionDef) and child.name == "kafka_metric")
    names = {node.name for node in definitions if isinstance(node, ast.FunctionDef)}
    if names != {"_stderr_only_idle_timeout", "kafka_metric"}:
        raise AssertionError("actual Python Kafka helpers were not found")
    namespace = {"re": re, "json": json}
    exec(compile(ast.Module(body=definitions, type_ignores=[]), str(path), "exec"), namespace)
    return namespace


def observe_python(parts):
    namespace = load_python_helpers()
    calls = []

    def fake_run(args, **kwargs):
        partition = int(args[args.index("--partition") + 1])
        calls.append(partition)
        part = parts[partition]
        if part.get("timeout"):
            raise subprocess.TimeoutExpired(args, kwargs["timeout"])
        return SimpleNamespace(returncode=part["rc"], stdout=part["stdout"], stderr=part["stderr"])

    namespace["subprocess"] = SimpleNamespace(run=fake_run, TimeoutExpired=subprocess.TimeoutExpired)
    try:
        hits = namespace["kafka_metric"](SimpleNamespace(prefix="guard-fixture"), TARGET)
        return True, len(hits), calls, ""
    except RuntimeError as error:
        return False, None, calls, str(error)


def observe_shell(parts, inventory_partitions=3):
    source = (HERE / "run.sh").read_text()
    start = source.index("_kafka_obs_validate_inventory() {")
    end = source.index("\ndump_evidence() {", start)
    # Run the complete current helpers, including caller failure propagation.
    helpers = source[start:end]
    with tempfile.TemporaryDirectory(prefix="kafka-observation-guard-") as temporary:
        root = Path(temporary)
        for partition, part in enumerate(parts):
            for field in ("stdout", "stderr", "rc"):
                (root / f"{field}-{partition}").write_text(str(part[field]))
        (root / "offsets").write_text("".join(
            f"telemetry.numeric.v1:{partition}:0\n" for partition in range(inventory_partitions)))
        script = "set -euo pipefail\nKAFKA_NUMERIC_PARTITIONS=3\n" + helpers + r'''
docker() {
    local partition=""
    while (( $# )); do
        if [[ "$1" == "--partition" ]]; then partition="$2"; break; fi
        shift
    done
    [[ "$partition" =~ ^[0-2]$ ]] || return 97
    printf '%s\n' "$partition" >> "$GUARD_ROOT/calls"
    cat "$GUARD_ROOT/stdout-$partition"
    cat "$GUARD_ROOT/stderr-$partition" >&2
    return "$(cat "$GUARD_ROOT/rc-$partition")"
}
count_kafka_since "$GUARD_TARGET" "$GUARD_ROOT/offsets"
'''
        env = dict(os.environ, LC_ALL="C", PLATFORM_E2E_PREFIX="guard-fixture",
                   EVIDENCE_DIR=temporary, GUARD_ROOT=temporary, GUARD_TARGET=TARGET)
        result = subprocess.run(["bash", "-c", script], env=env,
                                text=True, capture_output=True, timeout=10)
        calls = [int(line) for line in (root / "calls").read_text().splitlines()] \
            if (root / "calls").exists() else []
        value = int(result.stdout.strip()) if result.returncode == 0 else None
        return result.returncode == 0, value, calls, result.stderr


class KafkaObservationGuardTests(unittest.TestCase):
    def assert_observation(self, parts, *, accepted, count=0):
        for name, observe in (("shell", observe_shell), ("python", observe_python)):
            with self.subTest(helper=name):
                ok, observed, calls, detail = observe(parts)
                self.assertEqual(accepted, ok, detail)
                if accepted:
                    self.assertEqual(count, observed)
                    self.assertEqual([0, 1, 2], calls)
                else:
                    self.assertIn("KAFKA_OBS_", detail)

    def test_normal_pinned_idle_timeout_is_valid_empty_observation(self):
        self.assert_observation(fixtures(), accepted=True)

    def test_empty_stderr_and_summary_only_remain_valid(self):
        for stderr in ("", "Processed a total of 0 messages\n"):
            with self.subTest(stderr=stderr):
                self.assert_observation(fixtures(stderr=stderr), accepted=True)

    def test_valid_matching_records_and_key_prefix_are_preserved(self):
        parts = fixtures(record(), IDLE_STDERR.replace("0 messages", "1 messages"))
        parts[1]["stdout"] = "fixture-key|" + record()
        self.assert_observation(parts, accepted=True, count=3)

    def test_valid_unrelated_records_are_observed_without_target_hits(self):
        self.assert_observation(fixtures(record("other.metric")), accepted=True)

    def test_missing_metric_id_cannot_prove_absence(self):
        self.assert_observation(fixtures("{}\n"), accepted=False)

    def test_empty_null_and_nonstring_metric_ids_cannot_prove_absence(self):
        for value in ("", " \t ", None, 7, True, [], {}):
            with self.subTest(metric_id=value):
                self.assert_observation(fixtures(json.dumps({"metricId": value}) + "\n"),
                                        accepted=False)

    def test_invalid_last_partition_cannot_be_masked_by_earlier_match(self):
        parts = fixtures()
        parts[0]["stdout"] = record()
        parts[2]["stdout"] = "{}\n"
        self.assert_observation(parts, accepted=False)

    def test_malformed_json_and_nonobject_lines_remain_fail_closed(self):
        for invalid in ('{"metricId":', "[]", "not-json"):
            with self.subTest(invalid=invalid):
                self.assert_observation(fixtures(invalid + "\n"), accepted=False)

    def test_extra_error_before_or_after_timeout_cannot_prove_absence(self):
        for extra in ("ERROR incomplete broker fetch\n",
                      "[2026-11-30 12:00:00,001] ERROR incomplete broker fetch (other.Logger)\n",
                      "error incomplete broker fetch\n", "FATAL incomplete broker fetch\n"):
            for stderr in (extra + IDLE_STDERR, IDLE_STDERR + extra):
                with self.subTest(extra=extra.strip(), placement=stderr.startswith(extra)):
                    self.assert_observation(fixtures(stderr=stderr), accepted=False)

    def test_foreign_logger_cannot_impersonate_idle_error_wrapper(self):
        self.assert_observation(fixtures(stderr=IDLE_STDERR.replace(
            "(org.apache.kafka.tools.consumer.ConsoleConsumer)", "(other.Logger)")), accepted=False)

    def test_timeout_token_does_not_hide_different_exception(self):
        stderr = IDLE_STDERR + "Caused by: org.apache.kafka.common.errors.RecordDeserializationException\n"
        self.assert_observation(fixtures(stderr=stderr), accepted=False)

    def test_error_without_idle_exception_is_rejected(self):
        self.assert_observation(fixtures(stderr="ERROR incomplete broker fetch\n"), accepted=False)

    def test_authentication_failure_remains_rejected(self):
        self.assert_observation(fixtures(stderr=IDLE_STDERR + "Authentication failed\n"), accepted=False)

    def test_nonzero_exit_rejects_even_a_valid_record(self):
        for rc in (1, 2):
            with self.subTest(rc=rc):
                parts = fixtures(record())
                parts[2]["rc"] = rc
                self.assert_observation(parts, accepted=False)

    def test_incomplete_shell_partition_inventory_is_not_empty_success(self):
        ok, _, calls, detail = observe_shell(fixtures(), inventory_partitions=2)
        self.assertFalse(ok)
        self.assertEqual([], calls)
        self.assertIn("KAFKA_OBS_MISSING_PARTITION", detail)

    def test_python_outer_timeout_is_not_empty_success(self):
        parts = fixtures()
        parts[1]["timeout"] = True
        ok, _, calls, detail = observe_python(parts)
        self.assertFalse(ok)
        self.assertEqual([0, 1], calls)
        self.assertIn("KAFKA_OBS_TIMEOUT", detail)


if __name__ == "__main__":
    unittest.main()
