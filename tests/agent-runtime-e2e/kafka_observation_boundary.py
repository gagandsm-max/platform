#!/usr/bin/env python3
"""Committed-range Kafka observation boundary helpers (CUR-CORE-02E).

Pure parse/validate/match/completion utilities shared by shell and Python
observers. No Docker or broker I/O — callers supply inventory text and record
lines. Does not compute record counts by subtracting offsets.
"""

from __future__ import annotations

import json
import re
import sys
from typing import Dict, Iterable, List, Mapping, MutableMapping, Optional, Tuple


_FIELD_NEEDLE = re.compile(r'^"([A-Za-z_][A-Za-z0-9_]*)":"(.*)"$')


class KafkaObsError(RuntimeError):
    """Fail-closed observation error; message always starts with KAFKA_OBS_."""


def parse_inventory(text: str) -> Dict[int, Tuple[str, int]]:
    """Parse topic:partition:offset lines into {partition: (topic, offset)}.

    Rejects empty, incomplete, non-numeric, duplicate or mixed-topic rows and
    non-contiguous partition ids (Kafka inventories are 0..N-1).
    """
    seen: Dict[int, Tuple[str, int]] = {}
    first_topic: Optional[str] = None
    for raw in text.splitlines():
        line = raw.strip()
        if not line:
            continue
        parts = line.split(":")
        if len(parts) != 3:
            raise KafkaObsError(
                f"KAFKA_OBS_INVALID_INVENTORY incomplete_row line={line[:80]}"
            )
        topic, part_s, off_s = parts
        if not topic or not part_s or not off_s:
            raise KafkaObsError(
                f"KAFKA_OBS_INVALID_INVENTORY incomplete_row topic={topic} "
                f"part={part_s} off={off_s}"
            )
        if not part_s.isdigit():
            raise KafkaObsError(f"KAFKA_OBS_INVALID_PARTITION part={part_s}")
        if not off_s.isdigit():
            raise KafkaObsError(
                f"KAFKA_OBS_INVALID_OFFSET topic={topic} part={part_s} off={off_s}"
            )
        part = int(part_s)
        off = int(off_s)
        if part in seen:
            raise KafkaObsError(f"KAFKA_OBS_DUPLICATE_PARTITION part={part}")
        if first_topic is None:
            first_topic = topic
        elif topic != first_topic:
            raise KafkaObsError(
                f"KAFKA_OBS_TOPIC_MISMATCH expected={first_topic} got={topic}"
            )
        seen[part] = (topic, off)
    if not seen:
        raise KafkaObsError("KAFKA_OBS_EMPTY_INVENTORY")
    expected = set(range(len(seen)))
    if set(seen) != expected:
        missing = sorted(expected - set(seen))
        extra = sorted(set(seen) - expected)
        if missing:
            raise KafkaObsError(
                f"KAFKA_OBS_MISSING_PARTITION part={missing[0]}"
            )
        raise KafkaObsError(
            f"KAFKA_OBS_INVALID_INVENTORY unexpected_partitions={extra}"
        )
    return seen


def reconcile_inventories(
    boundary: Mapping[int, Tuple[str, int]],
    live: Mapping[int, Tuple[str, int]],
) -> None:
    """Require boundary and live partition sets (and topic) to match exactly."""
    if not boundary:
        raise KafkaObsError("KAFKA_OBS_EMPTY_INVENTORY")
    if set(boundary) != set(live):
        missing = sorted(set(boundary) - set(live))
        unobserved = sorted(set(live) - set(boundary))
        if missing:
            raise KafkaObsError(
                f"KAFKA_OBS_MISSING_PARTITION part={missing[0]}"
            )
        raise KafkaObsError(
            f"KAFKA_OBS_UNOBSERVED_PARTITION part={unobserved[0]}"
        )
    b_topic = next(iter(boundary.values()))[0]
    for part, (topic, _) in live.items():
        if topic != b_topic:
            raise KafkaObsError(
                f"KAFKA_OBS_TOPIC_MISMATCH expected={b_topic} got={topic}"
            )


def prove_stable_committed_ceiling(
    ceiling: Mapping[int, int],
    after: Mapping[int, int],
) -> None:
    """Prove every partition's committed end offset is unchanged.

    Idle timeout plus processed==captured is insufficient alone: if the
    committed frontier advanced, observation of the prior range is incomplete.
    Offset subtraction is never used as a record count.
    """
    if set(ceiling) != set(after):
        raise KafkaObsError(
            "KAFKA_OBS_INCONCLUSIVE inventory_changed_during_observation "
            f"before={sorted(ceiling)} after={sorted(after)}"
        )
    for part in sorted(ceiling):
        before_off = ceiling[part]
        after_off = after[part]
        if after_off != before_off:
            raise KafkaObsError(
                f"KAFKA_OBS_INCONCLUSIVE part={part} "
                f"committed_end_moved before={before_off} after={after_off}"
            )


def payload_from_console_line(line: str) -> str:
    """Strip optional key| prefix from console-consumer output."""
    text = line.strip()
    if not text:
        return text
    if "|" in text and not text.startswith("{"):
        return text.split("|", 1)[1]
    return text


def parse_record(line: str) -> dict:
    payload = payload_from_console_line(line)
    if not payload.startswith("{"):
        raise KafkaObsError(
            f"KAFKA_OBS_MALFORMED_RECORD non_json={payload[:80]}"
        )
    try:
        def pairs(items):
            result = {}
            for key, value in items:
                if key in result: raise ValueError("duplicate JSON key")
                result[key] = value
            return result
        obj = json.loads(payload, object_pairs_hook=pairs,
                         parse_constant=lambda value: (_ for _ in ()).throw(ValueError("non-finite JSON")))
    except (json.JSONDecodeError, ValueError) as exc:
        raise KafkaObsError(
            f"KAFKA_OBS_MALFORMED_JSON payload={payload[:80]}"
        ) from exc
    if not isinstance(obj, dict):
        raise KafkaObsError(
            f"KAFKA_OBS_MALFORMED_RECORD non_object={payload[:80]}"
        )
    metric_id = obj.get("metricId")
    if not isinstance(metric_id, str) or not metric_id.strip():
        raise KafkaObsError(
            f"KAFKA_OBS_INVALID_METRIC_ID payload={payload[:80]}"
        )
    return obj


def parse_identity_needle(needle: str) -> Tuple[str, str]:
    """Map count_kafka_since needle to (field, value).

    Agent-ID callers pass a JSON fragment '"agentId":"…"' (compact form).
    Metric-ID callers pass the raw metric id string. Nested/label/key text is
    never treated as an identity needle.
    """
    match = _FIELD_NEEDLE.fullmatch(needle)
    if match:
        return match.group(1), match.group(2)
    return "metricId", needle


def identity_matches(obj: Mapping, needle: str) -> bool:
    """Exact top-level structured-field equality (not substring/regex)."""
    field, value = parse_identity_needle(needle)
    got = obj.get(field)
    return got == value


def count_identity_matches(lines: Iterable[str], needle: str) -> int:
    count = 0
    for line in lines:
        if not line.strip():
            continue
        obj = parse_record(line)
        if identity_matches(obj, needle):
            count += 1
    return count


def offsets_map(inventory: Mapping[int, Tuple[str, int]]) -> Dict[int, int]:
    return {part: off for part, (_, off) in inventory.items()}


def _cli(argv: List[str]) -> int:
    if len(argv) < 2:
        print("usage: kafka_observation_boundary.py <command> ...", file=sys.stderr)
        return 2
    cmd = argv[1]
    if cmd == "count-identity":
        needle = argv[2]
        text = sys.stdin.read()
        print(count_identity_matches(text.splitlines(), needle))
        return 0
    if cmd == "validate-inventory":
        text = sys.stdin.read() if len(argv) < 3 else open(argv[2], encoding="utf-8").read()
        inv = parse_inventory(text)
        print(len(inv))
        return 0
    if cmd == "prove-stable-ceiling":
        before = parse_inventory(open(argv[2], encoding="utf-8").read())
        after = parse_inventory(open(argv[3], encoding="utf-8").read())
        reconcile_inventories(before, after)
        prove_stable_committed_ceiling(offsets_map(before), offsets_map(after))
        print("OK")
        return 0
    if cmd == "reconcile-inventories":
        boundary = parse_inventory(open(argv[2], encoding="utf-8").read())
        live = parse_inventory(open(argv[3], encoding="utf-8").read())
        reconcile_inventories(boundary, live)
        print(len(boundary))
        return 0
    print(f"unknown command: {cmd}", file=sys.stderr)
    return 2


if __name__ == "__main__":
    try:
        sys.exit(_cli(sys.argv))
    except KafkaObsError as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(2)

def prove_completed_range(receipt, records):
    """Verify finite per-partition intervals. This is not an atomic topic snapshot.

    Real consumer positions, not offset differences or idle timeouts, prove progress.
    The producer may continue beyond the captured LSO. Settled callers additionally
    require no unresolved boundary at capture and their own causal prerequisites.
    """
    def reject(reason): raise KafkaObsError('KAFKA_OBS_INCONCLUSIVE '+reason)
    def integer(value):return type(value) is int and value>=0
    if (receipt.get('isolation')!='read_committed' or receipt.get('auto_commit') is not False
            or receipt.get('atomic_snapshot') is not False or receipt.get('claim') not in ('presence','settled')):reject('wrong_consumer_contract')
    if not receipt.get('topic') or not receipt.get('topic_id') or receipt.get('topic_id')!=receipt.get('after_topic_id'):reject('topic_identity_changed')
    parts=receipt.get('partitions');seen={}
    if not isinstance(parts,list) or not parts or len(parts)>128:reject('invalid_inventory')
    for p in parts:
        for k in ('partition','lower','begin','upper','high_watermark','position','after_begin','after_upper','after_high_watermark','count'):
            if not integer(p.get(k)):reject('invalid_'+k)
        i=p['partition']
        if i in seen:reject('duplicate_partition')
        seen[i]=p
        if not (p['begin']<=p['lower']<=p['upper']<=p['position']):reject('incomplete_or_reset')
        if p['after_begin']>p['lower'] or p['after_upper']<p['upper'] or p['after_high_watermark']<p['high_watermark']:reject('retention_or_regression')
        if p['high_watermark']<p['upper'] or p['after_high_watermark']<p['after_upper']:reject('invalid_frontier')
        if receipt['claim']=='settled' and p['upper']!=p['high_watermark']:reject('unresolved_transaction')
    if sorted(seen)!=list(range(len(seen))) or receipt.get('after_partitions')!=sorted(seen):reject('inventory_changed')
    counts={i:0 for i in seen};last={}
    for record in records:
        i=record.get('partition');off=record.get('offset')
        if i not in seen or not integer(off):reject('invalid_record_partition_or_offset')
        p=seen[i]
        if not p['lower']<=off<p['upper'] or (i in last and off<=last[i]):reject('record_outside_interval_or_duplicate')
        parse_record(record['payload']);last[i]=off;counts[i]+=1
    if not integer(receipt.get('record_count')) or receipt['record_count']!=len(records):reject('record_count_mismatch')
    if any(counts[i]!=seen[i]['count'] for i in seen):reject('partition_count_mismatch')
