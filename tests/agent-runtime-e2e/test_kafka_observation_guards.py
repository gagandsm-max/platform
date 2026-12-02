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

from kafka_observation_boundary import (
    count_identity_matches,
    identity_matches,
    parse_identity_needle,
    parse_inventory,
    parse_record,
    prove_stable_committed_ceiling,
    reconcile_inventories,
)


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


def record(metric=TARGET, **extra):
    body = {
        "tenantId": "fixture-tenant", "entityId": "fixture-entity",
        "sensorId": "fixture-sensor", "metricId": metric,
        "timestamp": "2026-11-30T12:00:00Z", "value": 1.0,
        "quality": 1, "flags": 0, "sequenceId": "fixture-sequence",
        "sourceProtocol": "AGENT_HOST", "labels": {"interface": "a|b"},
    }
    body.update(extra)
    return json.dumps(body, separators=(",", ":")) + "\n"


def fixtures(stdout="", stderr=None, rc=0, partitions=3):
    if stderr is None:
        records = sum(bool(line.strip()) for line in stdout.splitlines())
        stderr = IDLE_STDERR.replace("0 messages", f"{records} messages")
    return [{"stdout": stdout, "stderr": stderr, "rc": rc} for _ in range(partitions)]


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
            definitions.extend(
                child for child in node.body
                if isinstance(child, ast.FunctionDef)
                and child.name in {"kafka_metric_legacy", "_kafka_discover_inventory"}
            )
    names = {node.name for node in definitions if isinstance(node, ast.FunctionDef)}
    if names != {"_stderr_only_idle_timeout", "kafka_metric_legacy", "_kafka_discover_inventory"}:
        raise AssertionError(f"actual Python Kafka helpers were not found: {names}")
    # Import boundary helpers into the extracted namespace the same way the module does.
    import kafka_observation_boundary as boundary
    namespace = {
        "re": re,
        "json": json,
        "KafkaObsError": boundary.KafkaObsError,
        "offsets_map": boundary.offsets_map,
        "parse_inventory": boundary.parse_inventory,
        "parse_record": boundary.parse_record,
        "prove_stable_committed_ceiling": boundary.prove_stable_committed_ceiling,
        "reconcile_inventories": boundary.reconcile_inventories,
    }
    exec(compile(ast.Module(body=definitions, type_ignores=[]), str(path), "exec"), namespace)
    return namespace


def _inventory_text(partitions, end_offset=0, topic="telemetry.numeric.v1"):
    return "".join(f"{topic}:{partition}:{end_offset}\n" for partition in range(partitions))


def observe_python(parts, commands=None, live_before=None, live_after=None,
                   discovery_fail=False):
    namespace = load_python_helpers()
    calls = []
    partitions = len(parts)
    before = live_before if live_before is not None else _inventory_text(partitions)
    after = live_after if live_after is not None else before
    discoveries = {"n": 0}

    def fake_run(args, **kwargs):
        if commands is not None:
            commands.append(list(args))
        joined = " ".join(args)
        if "kafka-get-offsets.sh" in joined:
            discoveries["n"] += 1
            if discovery_fail:
                return SimpleNamespace(returncode=1, stdout="", stderr="discovery failed")
            text = before if discoveries["n"] == 1 else after
            return SimpleNamespace(returncode=0, stdout=text, stderr="")
        partition = int(args[args.index("--partition") + 1])
        calls.append(partition)
        part = parts[partition]
        if part.get("timeout"):
            raise subprocess.TimeoutExpired(args, kwargs["timeout"])
        return SimpleNamespace(returncode=part["rc"], stdout=part["stdout"], stderr=part["stderr"])

    namespace["subprocess"] = SimpleNamespace(run=fake_run, TimeoutExpired=subprocess.TimeoutExpired)
    matrix = SimpleNamespace(prefix="guard-fixture")
    matrix._kafka_discover_inventory = namespace["_kafka_discover_inventory"].__get__(matrix)
    matrix.kafka_metric = namespace["kafka_metric_legacy"].__get__(matrix)
    try:
        hits = matrix.kafka_metric(TARGET)
        return True, len(hits), calls, ""
    except RuntimeError as error:
        return False, None, calls, str(error)


def observe_shell(parts, inventory_partitions=None, commands=None,
                  live_before=None, live_after=None, needle=None,
                  boundary_offsets=None):
    source = (HERE / "run.sh").read_text()
    start = source.index("_kafka_obs_validate_inventory() {")
    end = source.index("\ndump_evidence() {", start)
    helpers = source[start:end]
    partitions = len(parts) if inventory_partitions is None else inventory_partitions
    with tempfile.TemporaryDirectory(prefix="kafka-observation-guard-") as temporary:
        root = Path(temporary)
        for partition, part in enumerate(parts):
            for field in ("stdout", "stderr", "rc"):
                (root / f"{field}-{partition}").write_text(str(part[field]))
        # Pad missing partition fixture files when inventory is smaller than parts list.
        for partition in range(max(partitions, len(parts))):
            for field, default in (("stdout", ""), ("stderr", IDLE_STDERR), ("rc", "0")):
                path = root / f"{field}-{partition}"
                if not path.exists():
                    path.write_text(default)
        boundary = boundary_offsets if boundary_offsets is not None else _inventory_text(partitions)
        (root / "offsets").write_text(boundary)
        before = live_before if live_before is not None else _inventory_text(partitions)
        after = live_after if live_after is not None else before
        (root / "live-before").write_text(before)
        (root / "live-after").write_text(after)
        boundary_py = str(HERE / "kafka_observation_boundary.py")
        script = (
            "set -euo pipefail\n"
            "KAFKA_NUMERIC_PARTITIONS=3\n"
            f"_KAFKA_OBS_BOUNDARY_PY={boundary_py!r}\n"
            + helpers
            + r'''
_kafka_fetch_n=0
docker() {
    local -a args=("$@")
    local joined="${args[*]}"
    if [[ "$joined" == *kafka-get-offsets.sh* ]]; then
        _kafka_fetch_n=$((_kafka_fetch_n + 1))
        if [[ "${_kafka_fetch_n}" -eq 1 ]]; then
            cat "$GUARD_ROOT/live-before"
        else
            cat "$GUARD_ROOT/live-after"
        fi
        return 0
    fi
    local partition=""
    while (( $# )); do
        if [[ "$1" == "--partition" ]]; then partition="$2"; break; fi
        shift
    done
    [[ "$partition" =~ ^[0-9]+$ ]] || return 97
    printf '%s\n' "$partition" >> "$GUARD_ROOT/calls"
    printf '%s\0' "${args[@]}" > "$GUARD_ROOT/argv-$partition"
    cat "$GUARD_ROOT/stdout-$partition"
    cat "$GUARD_ROOT/stderr-$partition" >&2
    return "$(cat "$GUARD_ROOT/rc-$partition")"
}
count_kafka_since "$GUARD_TARGET" "$GUARD_ROOT/offsets"
'''
        )
        env = dict(os.environ, LC_ALL="C", PLATFORM_E2E_PREFIX="guard-fixture",
                   EVIDENCE_DIR=temporary, GUARD_ROOT=temporary,
                   GUARD_TARGET=needle if needle is not None else TARGET)
        result = subprocess.run(["bash", "-c", script], env=env,
                                text=True, capture_output=True, timeout=10)
        calls = [int(line) for line in (root / "calls").read_text().splitlines()] \
            if (root / "calls").exists() else []
        if commands is not None:
            for partition in calls:
                argv_path = root / f"argv-{partition}"
                if argv_path.exists():
                    commands.append(argv_path.read_bytes().decode().split("\0")[:-1])
        value = int(result.stdout.strip()) if result.returncode == 0 and result.stdout.strip().isdigit() else None
        return result.returncode == 0, value, calls, result.stderr


class KafkaObservationGuardTests(unittest.TestCase):
    def assert_observation(self, parts, *, accepted, count=0, error=None, calls=None,
                           needle=None, live_before=None, live_after=None,
                           inventory_partitions=None):
        for name, observe in (("shell", observe_shell), ("python", observe_python)):
            with self.subTest(helper=name):
                kwargs = {}
                if name == "shell":
                    kwargs = dict(needle=needle, live_before=live_before, live_after=live_after,
                                  inventory_partitions=inventory_partitions)
                else:
                    kwargs = dict(live_before=live_before, live_after=live_after)
                ok, observed, actual_calls, detail = observe(parts, **kwargs)
                self.assertEqual(accepted, ok, detail)
                if accepted:
                    self.assertEqual(count, observed)
                    expected_calls = list(range(len(parts) if inventory_partitions is None
                                                else inventory_partitions))
                    # Python discovers from live inventory size.
                    if name == "python" and live_before is not None:
                        expected_calls = sorted(parse_inventory(live_before))
                    elif name == "shell" and inventory_partitions is not None:
                        expected_calls = list(range(inventory_partitions))
                    else:
                        expected_calls = list(range(len(parts)))
                    self.assertEqual(expected_calls, actual_calls)
                else:
                    self.assertIn("KAFKA_OBS_", detail)
                if error is not None:
                    self.assertIn(error, detail)
                if calls is not None:
                    self.assertEqual(calls, actual_calls)

    def test_normal_pinned_idle_timeout_is_valid_empty_observation(self):
        self.assert_observation(fixtures(), accepted=True)

    def test_both_observers_explicitly_request_committed_records(self):
        for name, observe in (("shell", observe_shell), ("python", observe_python)):
            with self.subTest(helper=name):
                commands = []
                ok, _, calls, detail = observe(fixtures(), commands=commands)
                self.assertTrue(ok, detail)
                self.assertEqual([0, 1, 2], calls)
                def is_consumer(command):
                    return any(str(arg).endswith("kafka-console-consumer.sh") for arg in command)

                consumers = [command for command in commands if is_consumer(command)]
                self.assertEqual(3, len(consumers), commands)
                for command in consumers:
                    self.assertEqual(1, command.count("--isolation-level"), command)
                    self.assertEqual("read_committed",
                                     command[command.index("--isolation-level") + 1],
                                     command)

    def test_summary_is_required_and_summary_only_idle_remains_valid(self):
        self.assert_observation(fixtures(stderr=""), accepted=False,
                                error="KAFKA_OBS_COUNT_SUMMARY")
        self.assert_observation(fixtures(stderr="Processed a total of 0 messages\n"), accepted=True)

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
        parts[0] = fixtures(record())[0]
        parts[2] = fixtures("{}\n")[0]
        self.assert_observation(parts, accepted=False, calls=[0, 1, 2])

    def test_missing_summary_after_idle_timeout_cannot_prove_absence(self):
        stderr = IDLE_STDERR.replace("Processed a total of 0 messages\n", "")
        for stdout in ("", record("other.metric")):
            with self.subTest(stdout=bool(stdout)):
                self.assert_observation(fixtures(stdout, stderr), accepted=False,
                                        error="KAFKA_OBS_COUNT_SUMMARY")

    def test_missing_stdout_cannot_prove_absence(self):
        self.assert_observation(fixtures(stderr=IDLE_STDERR.replace("0 messages", "1 messages")),
                                accepted=False, error="KAFKA_OBS_COUNT_MISMATCH")

    def test_partial_stdout_cannot_prove_absence(self):
        self.assert_observation(fixtures(record("other.metric"),
                                         IDLE_STDERR.replace("0 messages", "2 messages")),
                                accepted=False, error="KAFKA_OBS_COUNT_MISMATCH")

    def test_excess_stdout_cannot_prove_absence(self):
        self.assert_observation(fixtures(record("other.metric") * 2,
                                         IDLE_STDERR.replace("0 messages", "1 messages")),
                                accepted=False, error="KAFKA_OBS_COUNT_MISMATCH")

    def test_duplicate_and_conflicting_summaries_are_rejected(self):
        for summary in ("Processed a total of 0 messages\n", "Processed a total of 1 messages\n",
                        "Processed a total of invalid messages\n"):
            for stderr in (IDLE_STDERR + summary, summary + IDLE_STDERR):
                with self.subTest(summary=summary, placement=stderr.startswith(summary)):
                    self.assert_observation(fixtures(stderr=stderr), accepted=False,
                                            error="KAFKA_OBS_COUNT_SUMMARY")

    def test_malformed_summaries_are_rejected(self):
        for summary in ("Processed a total of -1 messages", "Processed a total of +0 messages",
                        "Processed a total of 00 messages", "Processed a total of 0.0 messages",
                        "Processed a total of  messages", "Processed a total of 0 message",
                        "Processed a total of 0 messages trailing", " Processed a total of 0 messages",
                        "Processed a total of 0 messages ", "PROCESSED a total of 0 messages",
                        "Processed  a total of 0 messages"):
            with self.subTest(summary=summary):
                stderr = IDLE_STDERR.replace("Processed a total of 0 messages", summary)
                self.assert_observation(fixtures(stderr=stderr), accepted=False,
                                        error="KAFKA_OBS_COUNT_SUMMARY")

    def test_count_mismatches_cannot_cancel_across_partitions(self):
        parts = fixtures()
        parts[0]["stderr"] = IDLE_STDERR.replace("0 messages", "1 messages")
        parts[1]["stdout"] = record("other.metric")
        self.assert_observation(parts, accepted=False, error="KAFKA_OBS_COUNT_MISMATCH", calls=[0])

    def test_count_includes_unrelated_records_before_target_filter(self):
        self.assert_observation(fixtures(record("other.metric") + record() + record("another.metric")),
                                accepted=True, count=3)
        parts = fixtures()
        parts[0] = fixtures(record("other.metric") + record())[0]
        parts[2] = fixtures(record("another.metric"))[0]
        self.assert_observation(parts, accepted=True, count=1)

    def test_last_partition_count_failure_is_not_masked_by_earlier_match(self):
        for stderr in ("", IDLE_STDERR.replace("0 messages", "1 messages")):
            with self.subTest(stderr=stderr):
                parts = fixtures()
                parts[0] = fixtures(record())[0]
                parts[2]["stderr"] = stderr
                self.assert_observation(parts, accepted=False, calls=[0, 1, 2])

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
        # Boundary lists 2 partitions while live broker inventory has 3.
        ok, _, calls, detail = observe_shell(
            fixtures(partitions=2), inventory_partitions=2, live_before=_inventory_text(3))
        self.assertFalse(ok)
        self.assertEqual([], calls)
        self.assertIn("KAFKA_OBS_", detail)

    def test_python_outer_timeout_is_not_empty_success(self):
        parts = fixtures()
        parts[1]["timeout"] = True
        ok, _, calls, detail = observe_python(parts)
        self.assertFalse(ok)
        self.assertEqual([0, 1], calls)
        self.assertIn("KAFKA_OBS_TIMEOUT", detail)

    # --- CUR-CORE-02E identity / inventory / completion regressions ---

    def test_metric_prefix_is_not_a_hit(self):
        parts = fixtures(record("guard.target.metric.extra"),
                         IDLE_STDERR.replace("0 messages", "1 messages"))
        self.assert_observation(parts, accepted=True, count=0)

    def test_agent_identity_ignores_kafka_key_and_nested_labels(self):
        key_line = '"agentId":"agent-e2e-01"|' + record(agentId="other-agent")
        parts = fixtures(key_line, IDLE_STDERR.replace("0 messages", "1 messages"))
        ok, value, _, detail = observe_shell(parts, needle='"agentId":"agent-e2e-01"')
        self.assertTrue(ok, detail)
        self.assertEqual(0, value)
        nested = fixtures(record(labels={"agentId": "agent-e2e-01"}),
                          IDLE_STDERR.replace("0 messages", "1 messages"))
        ok, value, _, detail = observe_shell(nested, needle='"agentId":"agent-e2e-01"')
        self.assertTrue(ok, detail)
        self.assertEqual(0, value)

    def test_agent_identity_matches_spaced_json_and_metachar_metrics(self):
        # Single-line JSON with spaces after separators (not pretty multi-line).
        spaced = '{"metricId": "x", "agentId": "agent-e2e-01"}\n'
        parts = fixtures()
        parts[0] = fixtures(spaced, IDLE_STDERR.replace("0 messages", "1 messages"))[0]
        ok, value, _, detail = observe_shell(parts, needle='"agentId":"agent-e2e-01"')
        self.assertTrue(ok, detail)
        self.assertEqual(1, value)
        meta = fixtures()
        meta[1] = fixtures(record("e2e.metric[0]"),
                           IDLE_STDERR.replace("0 messages", "1 messages"))[0]
        ok, value, _, detail = observe_shell(meta, needle="e2e.metric[0]")
        self.assertTrue(ok, detail)
        self.assertEqual(1, value)

    def test_python_discovers_non_three_partition_inventory(self):
        for n in (1, 2, 5):
            with self.subTest(partitions=n):
                parts = fixtures(partitions=n)
                live = _inventory_text(n)
                ok, value, calls, detail = observe_python(parts, live_before=live, live_after=live)
                self.assertTrue(ok, detail)
                self.assertEqual(0, value)
                self.assertEqual(list(range(n)), calls)

    def test_unobserved_live_partition_is_rejected(self):
        # Boundary claims 3 partitions; live broker has 4.
        parts = fixtures()
        live = _inventory_text(4)
        ok, _, calls, detail = observe_shell(parts, live_before=live, inventory_partitions=3)
        self.assertFalse(ok)
        self.assertEqual([], calls)
        self.assertIn("KAFKA_OBS_UNOBSERVED_PARTITION", detail)

    def test_moved_committed_ceiling_is_inconclusive_not_absence(self):
        parts = fixtures()
        before = _inventory_text(3, end_offset=10)
        after = _inventory_text(3, end_offset=11)
        for name, observe in (("shell", observe_shell), ("python", observe_python)):
            with self.subTest(helper=name):
                ok, value, _, detail = observe(parts, live_before=before, live_after=after)
                self.assertFalse(ok, detail)
                self.assertIsNone(value)
                self.assertIn("KAFKA_OBS_INCONCLUSIVE", detail)

    def test_identity_helper_rejects_substring_and_nested_fields(self):
        obj = parse_record(record("guard.target.metric.extra"))
        self.assertFalse(identity_matches(obj, TARGET))
        self.assertTrue(identity_matches(parse_record(record()), TARGET))
        nested = parse_record(record(labels={"agentId": "agent-e2e-01"}))
        self.assertFalse(identity_matches(nested, '"agentId":"agent-e2e-01"'))
        spaced = parse_record(json.dumps({"metricId": "x", "agentId": "agent-e2e-01"}))
        self.assertTrue(identity_matches(spaced, '"agentId":"agent-e2e-01"'))
        self.assertEqual(("metricId", "a.b"), parse_identity_needle("a.b"))
        self.assertEqual(("agentId", "agent-e2e-01"),
                         parse_identity_needle('"agentId":"agent-e2e-01"'))
        key_line = '"agentId":"agent-e2e-01"|' + record(agentId="other")
        self.assertEqual(0, count_identity_matches([key_line], '"agentId":"agent-e2e-01"'))


if __name__ == "__main__":
    unittest.main()
