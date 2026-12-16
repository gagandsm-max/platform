#!/usr/bin/env python3
"""Minimal valid POC_PROVISIONAL_CAPACITY_V1 artifact builders (no real capacity values)."""
from __future__ import annotations

import copy
from typing import Any, Dict

from monitor_contract import reference_plan_sha256


def complete_icmp_template() -> Dict[str, Any]:
    """Complete MonitorTemplate (MonitoringProfileService.java:25-27) — ICMP branch."""
    return {
        "monitorDefinitionId": "icmp.reachability",
        "schedulingClass": "LIVENESS",
        "executionClass": "NETWORK_POLL",
        "cadenceMs": 60000,
        "freshnessMs": 120000,
        "phaseVersion": 1,
        "executionTimeoutMs": 1000,
        "protocol": "ICMP",
        "snmp": None,
        "icmp": {"ipVersion": 4, "samples": 1, "timeoutMs": 1000},
    }


def complete_snmp_template() -> Dict[str, Any]:
    """Complete MonitorTemplate — SNMP GET branch (matches C4_JAVA_GOLDEN case shape)."""
    return {
        "monitorDefinitionId": "fixture-snmp",
        "schedulingClass": "OPERATIONAL_DETAIL",
        "executionClass": "NETWORK_POLL",
        "cadenceMs": 30000,
        "freshnessMs": 60000,
        "phaseVersion": 1,
        "executionTimeoutMs": 1000,
        "protocol": "SNMP",
        "snmp": {
            "port": 161,
            "version": "2c",
            "operation": "GET",
            "oids": ["1.3.6.1.2.1.1.3.0"],
            "timeoutMs": 500,
            "limits": {
                "maxOids": 16,
                "maxWalkEntries": 100,
                "maxBulkRepetitions": 8,
                "maxResults": 100,
                "maxResultBytes": 4096,
            },
        },
        "icmp": None,
    }


def minimal_artifact() -> Dict[str, Any]:
    monitors = [complete_icmp_template()]
    core_rid = "core-fs-1"
    sensor_rid = "sensor-fs-1"
    plan_sha, _ = reference_plan_sha256(monitors, core_rid, sensor_rid)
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
                "conservative_direction": "UP",
                "sensitivity": "MEDIUM",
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
                "conservative_direction": "UP",
                "sensitivity": "LOW",
            }
        ],
        "plans": [
            {
                "plan_sha256": plan_sha,
                "monitor_templates": monitors,
                "core_resource_id": core_rid,
                "sensor_storage_resource_id": sensor_rid,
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
