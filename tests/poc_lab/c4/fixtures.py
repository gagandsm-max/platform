#!/usr/bin/env python3
"""Minimal valid POC_PROVISIONAL_CAPACITY_V1 artifact builders (no real capacity values)."""
from __future__ import annotations

import copy
from typing import Any, Dict


def minimal_artifact() -> Dict[str, Any]:
    return {
        "schema": "POC_PROVISIONAL_CAPACITY_V1",
        "trust_class": "ENGINEERING_TRUST",
        "calibration_class": "PROVISIONAL_CALIBRATION",
        "measurement_status": "UNMEASURED",
        "model_id": "poc-model-1",
        "revision": "1",
        "predecessor_sha256": None,
        "issued_at": "2026-12-15T12:00:00.000Z",
        "valid_from": "2026-12-15T11:00:00.000Z",
        "valid_until": "2026-12-22T12:00:00.000Z",
        "product": {
            "commit": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "tree": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            "core_jar_sha256": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
            "build_variant": "engineering",
        },
        "scope": {
            "run_id": "run-1",
            "deployment_uuid": "00000000-0000-4000-8000-000000000001",
            "tenant_uuid": "00000000-0000-4000-8000-000000000002",
            "sensor_id": "sensor-1",
            "entity_ids": ["00000000-0000-4000-8000-000000000010"],
        },
        "resources": {
            "snapshot_sha256": "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",
            "core": {
                "cpu_millicores": "1000",
                "memory_bytes": "1073741824",
                "storage_resource_id": "core-fs-1",
                "storage_total_bytes": "1099511627776",
                "storage_available_bytes": "549755813888",
            },
            "sensor": {
                "cpu_millicores": "500",
                "memory_bytes": "536870912",
                "storage_resource_id": "sensor-fs-1",
                "storage_total_bytes": "107374182400",
                "storage_available_bytes": "53687091200",
            },
        },
        "assumptions": [
            {
                "id": "a1",
                "statement": "CPU estimate is UNMEASURED upper bound.",
                "source_reference": "basis:offline-note",
                "conservative_direction": "increase_demand",
                "sensitivity": "linear_with_poll_count",
            }
        ],
        "measurements": {
            "hardwareProfile": "NOT_MEASURED",
            "rttLoss": "NOT_MEASURED",
            "metricEncodingRetention": "NOT_MEASURED",
            "worstCaseRetries": "NOT_MEASURED",
            "snmpSecurity": "NOT_MEASURED",
            "workingSetRecovery": "NOT_MEASURED",
            "nonRecurringWorkload": "NOT_MEASURED",
        },
        "coefficients": [
            {
                "id": "c1",
                "dimension": "provisional_work_units_per_active_job",
                "value": "1.5",
                "assumption_id": "a1",
                "conservative_direction": "increase_demand",
                "sensitivity": "linear_with_poll_count",
            }
        ],
        "plans": [
            {
                "plan_sha256": "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
                "monitor_templates": [{"protocol": "ICMP", "sampleCount": 5, "optionalBranch": None}],
                "core_resource_id": "core-fs-1",
                "sensor_storage_resource_id": "sensor-fs-1",
                "desired_control_checksum": "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                "desired_recurring_checksum": "1111111111111111111111111111111111111111111111111111111111111111",
                "demand": {
                    "core_bytes": "0",
                    "sensor_bytes": "1024",
                    "sensor_work_units": "2.25",
                },
                "coefficient_ids": ["c1"],
                "assumption_ids": ["a1"],
            }
        ],
    }


def clone_artifact() -> Dict[str, Any]:
    return copy.deepcopy(minimal_artifact())
