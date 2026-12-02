#!/usr/bin/env python3
"""Live committed-range Kafka observation fixture (CUR-CORE-02E).

Drives apache/kafka:3.8.0 tools inside an already-running disposable broker
container. Uses the same contracts as run.sh / sequence_disposition observers:
discovered inventory, read_committed console consumer, processed==captured,
stable committed ceiling, exact metricId/agentId identity. Never treats offset
delta as a record count.

Also compiles/runs a tiny in-container Java transactional producer that can
commit or abort so aborted payloads create control-record gaps without becoming
read_committed hits.
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import textwrap
from pathlib import Path
from typing import Dict, List, Mapping, Optional, Sequence, Tuple

from kafka_observation_boundary import (
    KafkaObsError,
    count_identity_matches,
    offsets_map,
    parse_inventory,
    parse_record,
    prove_stable_committed_ceiling,
    reconcile_inventories,
)

HERE = Path(__file__).resolve().parent
_SUMMARY_LINE = re.compile(r"^Processed a total of (0|[1-9][0-9]*) messages$")
_SUMMARY_MARKER = re.compile(r"\bprocessed\s+a\s+total\b", re.IGNORECASE)
_HARD_STDERR = (
    "Authentication",
    "Authorization",
    "unauthorized",
    "UnknownTopic",
    "offset out of range",
    "BrokerNotAvailable",
    "SaslAuthentication",
    "TopicAuthorization",
    "GroupAuthorization",
)
_EXC_TOKEN = re.compile(r"(?:[A-Za-z0-9_]+\.)*[A-Za-z0-9]+(?:Exception|Error)")
_IDLE_ERROR = re.compile(
    r"(?:\[[^\]\r\n]+\]\s+)?ERROR Error processing message, terminating consumer process:\s+"
    r"\(org\.apache\.kafka\.tools\.consumer\.ConsoleConsumer\)\s*"
)

_ABORT_JAVA = textwrap.dedent(
    """\
    import java.util.Properties;
    import org.apache.kafka.clients.producer.KafkaProducer;
    import org.apache.kafka.clients.producer.ProducerConfig;
    import org.apache.kafka.clients.producer.ProducerRecord;
    import org.apache.kafka.common.serialization.StringSerializer;

    public class CurCore02eTxnProducer {
      public static void main(String[] args) throws Exception {
        if (args.length != 5) {
          System.err.println("usage: bootstrap topic transactionalId mode payload");
          System.exit(2);
        }
        String bootstrap = args[0];
        String topic = args[1];
        String txnId = args[2];
        String mode = args[3];
        String payload = args[4];
        if (!mode.equals("commit") && !mode.equals("abort")) {
          System.err.println("mode must be commit|abort");
          System.exit(2);
        }
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(ProducerConfig.TRANSACTIONAL_ID_CONFIG, txnId);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
          producer.initTransactions();
          producer.beginTransaction();
          producer.send(new ProducerRecord<>(topic, payload)).get();
          producer.flush();
          if (mode.equals("abort")) {
            producer.abortTransaction();
          } else {
            producer.commitTransaction();
          }
        }
        System.out.println("CURCORE02E_TXN_" + mode.toUpperCase() + "_OK");
      }
    }
    """
)


def _die(msg: str, code: int = 2) -> None:
    print(msg, file=sys.stderr)
    raise SystemExit(code)


def _run(
    args: Sequence[str],
    *,
    input_text: Optional[str] = None,
    timeout: int = 60,
    check: bool = True,
) -> subprocess.CompletedProcess:
    proc = subprocess.run(
        list(args),
        input=input_text,
        text=True,
        capture_output=True,
        timeout=timeout,
    )
    if check and proc.returncode != 0:
        _die(
            f"command_failed rc={proc.returncode} cmd={' '.join(args[:6])} "
            f"stderr={(proc.stderr or '')[-800:]}"
        )
    return proc


def _docker_exec(container: str, *cmd: str, input_text: Optional[str] = None,
                 timeout: int = 60, check: bool = True) -> subprocess.CompletedProcess:
    return _run(
        ["docker", "exec", "-i", container, *cmd],
        input_text=input_text,
        timeout=timeout,
        check=check,
    )


def _stderr_only_idle_timeout(stderr: str) -> bool:
    tokens = _EXC_TOKEN.findall(stderr or "")
    if not tokens:
        return False
    if any(tok.rsplit(".", 1)[-1] != "TimeoutException" for tok in tokens):
        return False
    return all(
        not re.search(r"\b(?:ERROR|FATAL)\b", line, re.IGNORECASE)
        or _IDLE_ERROR.fullmatch(line)
        for line in stderr.splitlines()
    )


def discover_inventory(container: str, bootstrap: str, topic: str) -> Dict[int, Tuple[str, int]]:
    proc = _docker_exec(
        container,
        "/opt/kafka/bin/kafka-get-offsets.sh",
        "--bootstrap-server",
        bootstrap,
        "--topic",
        topic,
        "--time",
        "-1",
    )
    try:
        return parse_inventory(proc.stdout or "")
    except KafkaObsError as exc:
        _die(str(exc))


def ensure_topic(container: str, bootstrap: str, topic: str, partitions: int) -> None:
    _docker_exec(
        container,
        "/opt/kafka/bin/kafka-topics.sh",
        "--bootstrap-server",
        bootstrap,
        "--create",
        "--if-not-exists",
        "--topic",
        topic,
        "--partitions",
        str(partitions),
        "--replication-factor",
        "1",
    )


def describe_partition_count(container: str, bootstrap: str, topic: str) -> int:
    proc = _docker_exec(
        container,
        "/opt/kafka/bin/kafka-topics.sh",
        "--bootstrap-server",
        bootstrap,
        "--describe",
        "--topic",
        topic,
    )
    # PartitionCount:N appears on the topic summary line.
    match = re.search(r"PartitionCount:\s*([0-9]+)", proc.stdout or "")
    if not match:
        _die(f"KAFKA_OBS_INVALID_INVENTORY missing_partition_count topic={topic}")
    return int(match.group(1))


def _install_txn_producer(container: str) -> None:
    """Compile transactional producer with a JDK sidecar.

    apache/kafka:3.8.0 ships a JRE (java) but not javac. Compile against the
    broker's /opt/kafka/libs via eclipse-temurin:21-jdk, then copy .class back.
    """
    _docker_exec(
        container,
        "bash",
        "-c",
        "mkdir -p /tmp/curcore02e && cat > /tmp/curcore02e/CurCore02eTxnProducer.java",
        input_text=_ABORT_JAVA,
    )
    host_build = Path("/tmp/curcore02e-txn-build")
    host_build.mkdir(parents=True, exist_ok=True)
    src = host_build / "CurCore02eTxnProducer.java"
    src.write_text(_ABORT_JAVA, encoding="utf-8")
    libs = host_build / "libs"
    if not libs.exists():
        # One-time copy of broker jars for javac classpath (zero new OSS).
        subprocess.run(
            ["docker", "cp", f"{container}:/opt/kafka/libs", str(libs)],
            check=True,
            capture_output=True,
            text=True,
        )
    compile_proc = subprocess.run(
        [
            "docker",
            "run",
            "--rm",
            "--network",
            "none",
            "-v",
            f"{host_build}:/build",
            "eclipse-temurin:21-jdk",
            "javac",
            "-cp",
            "/build/libs/*",
            "-d",
            "/build",
            "/build/CurCore02eTxnProducer.java",
        ],
        capture_output=True,
        text=True,
        timeout=120,
    )
    if compile_proc.returncode != 0:
        _die(
            "txn_javac_failed "
            f"stdout={(compile_proc.stdout or '')[-400:]} "
            f"stderr={(compile_proc.stderr or '')[-400:]}"
        )
    class_file = host_build / "CurCore02eTxnProducer.class"
    if not class_file.is_file():
        _die("txn_javac_missing_class")
    subprocess.run(
        [
            "docker",
            "cp",
            str(class_file),
            f"{container}:/tmp/curcore02e/CurCore02eTxnProducer.class",
        ],
        check=True,
        capture_output=True,
        text=True,
    )


def txn_produce(
    container: str,
    bootstrap: str,
    topic: str,
    transactional_id: str,
    mode: str,
    payload: str,
) -> None:
    _install_txn_producer(container)
    # Escape payload for shell single quotes.
    safe = payload.replace("'", "'\"'\"'")
    proc = _docker_exec(
        container,
        "bash",
        "-c",
        "cd /tmp/curcore02e && "
        "/opt/java/openjdk/bin/java "
        "-cp '/tmp/curcore02e:/opt/kafka/libs/*' "
        "CurCore02eTxnProducer "
        f"{bootstrap} {topic} {transactional_id} {mode} '{safe}'",
        timeout=90,
    )
    if f"CURCORE02E_TXN_{mode.upper()}_OK" not in (proc.stdout or ""):
        _die(
            f"txn_produce_failed mode={mode} stdout={(proc.stdout or '')[-400:]} "
            f"stderr={(proc.stderr or '')[-400:]}"
        )


def console_produce_json(container: str, bootstrap: str, topic: str, payload: str) -> None:
    _docker_exec(
        container,
        "/opt/kafka/bin/kafka-console-producer.sh",
        "--bootstrap-server",
        bootstrap,
        "--topic",
        topic,
        "--producer-property",
        "acks=all",
        input_text=payload.rstrip("\n") + "\n",
    )


def observe_range(
    container: str,
    bootstrap: str,
    boundary: Mapping[int, Tuple[str, int]],
    *,
    idle_ms: int = 8000,
) -> List[str]:
    """Consume from boundary offsets with read_committed; fail closed on gaps."""
    if not boundary:
        _die("KAFKA_OBS_EMPTY_INVENTORY")
    topic = next(iter(boundary.values()))[0]
    before = discover_inventory(container, bootstrap, topic)
    try:
        reconcile_inventories(boundary, before)
    except KafkaObsError as exc:
        _die(str(exc))

    lines: List[str] = []
    observed = 0
    for part in sorted(boundary):
        start = boundary[part][1]
        proc = _docker_exec(
            container,
            "/opt/kafka/bin/kafka-console-consumer.sh",
            "--bootstrap-server",
            bootstrap,
            "--topic",
            topic,
            "--partition",
            str(part),
            "--offset",
            str(start),
            "--isolation-level",
            "read_committed",
            "--timeout-ms",
            str(idle_ms),
            "--property",
            "print.key=true",
            "--property",
            "key.separator=|",
            check=False,
            timeout=max(30, idle_ms // 1000 + 20),
        )
        if proc.returncode != 0:
            _die(
                f"KAFKA_OBS_CONSUMER_FAILED topic={topic} part={part} "
                f"offset={start} rc={proc.returncode}: {(proc.stderr or '')[-400:]}"
            )
        stderr = proc.stderr or ""
        if stderr and any(tok in stderr for tok in _HARD_STDERR):
            _die(f"KAFKA_OBS_CONSUMER_STDERR topic={topic} part={part}: {stderr[-400:]}")
        if stderr and re.search(r"ERROR|FATAL|Exception", stderr, re.IGNORECASE) \
                and not _stderr_only_idle_timeout(stderr):
            _die(f"KAFKA_OBS_CONSUMER_STDERR topic={topic} part={part}: {stderr[-400:]}")
        summaries = [ln for ln in stderr.splitlines() if _SUMMARY_MARKER.search(ln)]
        if len(summaries) != 1 or not _SUMMARY_LINE.fullmatch(summaries[0]):
            _die(
                f"KAFKA_OBS_COUNT_SUMMARY topic={topic} part={part} "
                f"summaries={len(summaries)}"
            )
        reported = _SUMMARY_LINE.fullmatch(summaries[0]).group(1)
        captured = 0
        for raw in (proc.stdout or "").splitlines():
            if not raw.strip():
                continue
            try:
                parse_record(raw)
            except KafkaObsError as exc:
                _die(f"{exc} topic={topic} part={part}")
            captured += 1
            lines.append(raw)
        if str(captured) != reported:
            _die(
                f"KAFKA_OBS_COUNT_MISMATCH topic={topic} part={part} "
                f"reported={reported} captured={captured}"
            )
        observed += 1

    if observed != len(boundary):
        _die(f"KAFKA_OBS_INCOMPLETE observed={observed} expected={len(boundary)}")

    after = discover_inventory(container, bootstrap, topic)
    try:
        reconcile_inventories(before, after)
        prove_stable_committed_ceiling(offsets_map(before), offsets_map(after))
    except KafkaObsError as exc:
        _die(str(exc))
    return lines


def _record(metric_id: str, agent_id: str, marker: str) -> str:
    return json.dumps(
        {
            "tenantId": "fixture-tenant",
            "entityId": "fixture-entity",
            "sensorId": "fixture-sensor",
            "agentId": agent_id,
            "metricId": metric_id,
            "timestamp": "2026-11-30T12:00:00Z",
            "value": 1.0,
            "quality": 1,
            "flags": 0,
            "sequenceId": marker,
            "sourceProtocol": "AGENT_HOST",
            "labels": {"probe": "curcore02e", "nestedAgentId": "not-the-agent"},
        },
        separators=(",", ":"),
    )


def write_inventory(path: Path, inventory: Mapping[int, Tuple[str, int]]) -> None:
    lines = [f"{topic}:{part}:{off}" for part, (topic, off) in sorted(inventory.items())]
    path.write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")


def run_live(args: argparse.Namespace) -> int:
    import os
    if os.environ.get("PLATFORM_KAFKA_OBSERVER_CLASSES"):
        from committed_range_qualification import run_live as bounded_run_live
        return bounded_run_live(args)
    container = args.container
    bootstrap = args.bootstrap
    topic = args.topic
    evidence = Path(args.evidence)
    evidence.mkdir(parents=True, exist_ok=True)

    # 4 partitions deliberately ≠ hardcoded 3.
    partitions = 4
    ensure_topic(container, bootstrap, topic, partitions)
    described = describe_partition_count(container, bootstrap, topic)
    if described != partitions:
        _die(f"KAFKA_OBS_TOPIC_MISMATCH partition_count got={described} want={partitions}")
    if described == 3:
        _die("KAFKA_OBS_INVALID_INVENTORY hardcoded_three_not_allowed")

    start = discover_inventory(container, bootstrap, topic)
    if len(start) != partitions:
        _die(f"KAFKA_OBS_MISSING_PARTITION discovered={len(start)} expected={partitions}")
    write_inventory(evidence / "inventory-start.txt", start)
    (evidence / "partition-count.txt").write_text(f"{described}\n", encoding="utf-8")

    committed_metric = "curcore02e.committed"
    aborted_metric = "curcore02e.aborted"
    agent_id = "agent-curcore02e"
    decoy_metric = "curcore02e.prefix.extra"

    # Committed visible record (non-transactional) on the live topic.
    committed = _record(committed_metric, agent_id, "committed-1")
    console_produce_json(container, bootstrap, topic, committed)

    # Aborted transactional payload must not appear under read_committed.
    aborted = _record(aborted_metric, agent_id, "aborted-1")
    txn_produce(
        container,
        bootstrap,
        topic,
        "curcore02e-abort-txn",
        "abort",
        aborted,
    )

    # Second committed transactional record after the abort gap.
    committed_txn = _record(committed_metric, agent_id, "committed-txn-1")
    txn_produce(
        container,
        bootstrap,
        topic,
        "curcore02e-commit-txn",
        "commit",
        committed_txn,
    )

    # Unrelated metric for exact-identity negative.
    decoy = _record(decoy_metric, "agent-other", "decoy-1")
    console_produce_json(container, bootstrap, topic, decoy)

    end = discover_inventory(container, bootstrap, topic)
    write_inventory(evidence / "inventory-end.txt", end)
    try:
        reconcile_inventories(start, end)
    except KafkaObsError as exc:
        _die(str(exc))

    # Offset advance includes abort control records; must not equal hit count.
    offset_delta = sum(end[p][1] - start[p][1] for p in start)
    (evidence / "offset-delta.txt").write_text(f"{offset_delta}\n", encoding="utf-8")
    if offset_delta < 2:
        _die(f"abort_gap_missing offset_delta={offset_delta}")

    dump = observe_range(container, bootstrap, start, idle_ms=args.idle_ms)
    (evidence / "read-committed-dump.txt").write_text(
        "\n".join(dump) + ("\n" if dump else ""), encoding="utf-8"
    )

    # 1) Committed records visible; 2) aborted metric never a hit.
    committed_hits = count_identity_matches(dump, committed_metric)
    aborted_hits = count_identity_matches(dump, aborted_metric)
    agent_hits = count_identity_matches(dump, f'"agentId":"{agent_id}"')
    prefix_hits = count_identity_matches(dump, "curcore02e.committed.extra")
    decoy_as_prefix = count_identity_matches(dump, "curcore02e.prefix")

    results = {
        "partition_count": described,
        "offset_delta": offset_delta,
        "dump_lines": len(dump),
        "committed_hits": committed_hits,
        "aborted_hits": aborted_hits,
        "agent_hits": agent_hits,
        "prefix_false_hits": prefix_hits,
        "decoy_prefix_false_hits": decoy_as_prefix,
    }
    (evidence / "results.json").write_text(
        json.dumps(results, indent=2, sort_keys=True) + "\n", encoding="utf-8"
    )

    if committed_hits < 1:
        _die(f"committed_records_not_visible results={results}")
    if aborted_hits != 0:
        _die(f"aborted_records_visible_under_read_committed results={results}")
    if agent_hits < 1:
        _die(f"agentId_identity_miss results={results}")
    if prefix_hits != 0 or decoy_as_prefix != 0:
        _die(f"identity_substring_false_positive results={results}")
    if offset_delta == committed_hits:
        _die(
            "offset_delta_equals_hit_count; observer must not treat control gaps "
            f"as records results={results}"
        )

    # Empty partitions: at least one partition must have produced zero stdout
    # lines while still completing observation (valid idle). With 4 partitions
    # and few keyed-less records, several partitions stay empty.
    empty_parts = 0
    for part, (_topic, start_off) in start.items():
        end_off = end[part][1]
        if end_off == start_off:
            empty_parts += 1
    if empty_parts < 1:
        # Still acceptable if all partitions received data, but prefer proving
        # empty-partition observation. Force a fresh empty-only topic check.
        empty_topic = topic + "-empty"
        ensure_topic(container, bootstrap, empty_topic, 2)
        empty_inv = discover_inventory(container, bootstrap, empty_topic)
        empty_dump = observe_range(container, bootstrap, empty_inv, idle_ms=args.idle_ms)
        if empty_dump:
            _die("empty_topic_produced_unexpected_records")
        (evidence / "empty-partitions.txt").write_text(
            f"forced_empty_topic={empty_topic} partitions={len(empty_inv)}\n",
            encoding="utf-8",
        )
    else:
        (evidence / "empty-partitions.txt").write_text(
            f"empty_partitions={empty_parts} of {len(start)}\n", encoding="utf-8"
        )

    # Unstable ceiling → KAFKA_OBS_INCONCLUSIVE (never successful absence).
    before_ceiling = discover_inventory(container, bootstrap, topic)
    write_inventory(evidence / "ceiling-before.txt", before_ceiling)
    console_produce_json(
        container,
        bootstrap,
        topic,
        _record("curcore02e.ceiling.move", agent_id, "ceiling-1"),
    )
    after_ceiling = discover_inventory(container, bootstrap, topic)
    write_inventory(evidence / "ceiling-after.txt", after_ceiling)
    try:
        prove_stable_committed_ceiling(
            offsets_map(before_ceiling), offsets_map(after_ceiling)
        )
    except KafkaObsError as exc:
        msg = str(exc)
        if not msg.startswith("KAFKA_OBS_INCONCLUSIVE"):
            _die(f"unstable_ceiling_wrong_code msg={msg}")
        (evidence / "unstable-ceiling.txt").write_text(msg + "\n", encoding="utf-8")
    else:
        _die("unstable_ceiling_did_not_fail_closed")

    # Incomplete boundary (drop a live partition) must fail closed, not empty PASS.
    incomplete = {p: v for p, v in list(before_ceiling.items())[:-1]}
    write_inventory(evidence / "incomplete-boundary.txt", incomplete)
    try:
        reconcile_inventories(incomplete, before_ceiling)
        _die("incomplete_inventory_did_not_fail_closed")
    except KafkaObsError as exc:
        (evidence / "incomplete-inventory.txt").write_text(str(exc) + "\n", encoding="utf-8")

    print("PASS curcore02e live committed-range observation")
    print(json.dumps(results, sort_keys=True))
    return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)

    live = sub.add_parser("run-live", help="Full CUR-CORE-02E live broker coverage")
    live.add_argument("--container", required=True, help="Docker container name ($PROJECT-kafka)")
    live.add_argument("--bootstrap", default="kafka:9092")
    live.add_argument("--topic", default="curcore02e-obs")
    live.add_argument("--evidence", required=True)
    live.add_argument("--idle-ms", type=int, default=8000)

    abort = sub.add_parser("txn-produce", help="Commit or abort one transactional record")
    abort.add_argument("--container", required=True)
    abort.add_argument("--bootstrap", default="kafka:9092")
    abort.add_argument("--topic", required=True)
    abort.add_argument("--transactional-id", required=True)
    abort.add_argument("--mode", choices=("commit", "abort"), required=True)
    abort.add_argument("--payload", required=True)

    observe = sub.add_parser("observe", help="Observe from an inventory file")
    observe.add_argument("--container", required=True)
    observe.add_argument("--bootstrap", default="kafka:9092")
    observe.add_argument("--inventory", required=True)
    observe.add_argument("--needle", default="")
    observe.add_argument("--idle-ms", type=int, default=8000)

    args = parser.parse_args(argv)
    if args.cmd == "run-live":
        return run_live(args)
    if args.cmd == "txn-produce":
        txn_produce(
            args.container,
            args.bootstrap,
            args.topic,
            args.transactional_id,
            args.mode,
            args.payload,
        )
        print("OK")
        return 0
    if args.cmd == "observe":
        inv = parse_inventory(Path(args.inventory).read_text(encoding="utf-8"))
        dump = observe_range(
            args.container, args.bootstrap, inv, idle_ms=args.idle_ms
        )
        if args.needle:
            print(count_identity_matches(dump, args.needle))
        else:
            print("\n".join(dump))
        return 0
    return 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KafkaObsError as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(2)
    except subprocess.TimeoutExpired as exc:
        print(f"KAFKA_OBS_INCONCLUSIVE timeout cmd={exc.cmd}", file=sys.stderr)
        sys.exit(2)
