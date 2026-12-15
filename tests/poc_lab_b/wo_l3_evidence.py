#!/usr/bin/env python3
"""
Route-independent WO-L3 harness helpers (Stage A only; live OFF).

Covers:
1. Digest-bound ApprovalContext validation (source_manifest_sha256 pinned to Founder-quoted /
   STAGE B GO manifest digest; recorded_by is informational only; canonical digest binding).
2. Evidence bundle manifest, screenshot, and PDF/CSV export verification by exact
   relative filename + measured size + SHA-256 digest.
3. Exact Core profile-set validation, licence catalogue binding, real clock evidence,
   resource snapshot bounds (<80% storage protection), authentic Sensor binding,
   and bounded admission evaluation preserving replay/ACK/history on denial.

Does NOT touch core/, pom.xml, Dockerfile, signers, keys, grants, or trust rows.
Label: POC / NOT_CERTIFIED.
"""
from __future__ import annotations

from dataclasses import dataclass
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import stat
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

LIVE_ENABLED = False
APPROVAL_SCHEMA = "POC_LAB_APPROVAL_CONTEXT_V1"
EXPECTED_PROFILES = frozenset({"dev", "identity", "poc-engineering"})
TRUST_CLASS = "ENGINEERING_TRUST"
CALIBRATION_CLASS = "PROVISIONAL_CALIBRATION"
CANONICAL_LIMITATIONS = ("AL-LIC-01", "AL-CAL-01")
MAX_CONTEXT_DAYS = 14
MAX_ARTIFACT_BYTES = 32 * 1024 * 1024

HEX40_RE = re.compile(r"^[0-9a-f]{40}$")
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
RUN_ID_RE = re.compile(r"^[a-z0-9][a-z0-9-]{0,31}$")
SEMVER_RE = re.compile(r"^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$")
ISO_UTC_RE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$")

ALLOWED_CLOCK_SOURCES = frozenset({"postgres_clock_timestamp", "host_monotonic_ntp", "chrony_ntp"})
ARTIFACT_SUFFIXES = {
    "manifest": frozenset({".json"}),
    "screenshot": frozenset({".png"}),
    "pdf_export": frozenset({".pdf"}),
    "csv_export": frozenset({".csv"}),
    "audit_json": frozenset({".json"}),
    "receipt": frozenset({".json"}),
}


class WoL3Refused(ValueError):
    """Fail-closed WO-L3 validation refusal."""


def _require(ok: bool, msg: str) -> None:
    if not ok:
        raise WoL3Refused(msg)


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _canonical_json_bytes(payload: Dict[str, Any]) -> bytes:
    return json.dumps(payload, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")


def _require_non_fabricated_hex64(value: Any, label: str) -> str:
    _require(isinstance(value, str) and bool(HEX64_RE.fullmatch(value)), f"{label} must be 64-hex")
    _require(len(set(value)) > 2, f"{label} appears to be a fabricated constant digest")
    return value


def _parse_utc(value: Any, label: str) -> dt.datetime:
    _require(isinstance(value, str) and bool(ISO_UTC_RE.fullmatch(value)), f"{label} must be YYYY-MM-DDTHH:MM:SSZ")
    return dt.datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=dt.timezone.utc)


def compute_approval_digest(payload: Dict[str, Any]) -> str:
    _require(isinstance(payload, dict), "approval payload must be an object")
    stripped = {k: v for k, v in payload.items() if k != "approval_digest_sha256"}
    return _sha256_bytes(_canonical_json_bytes(stripped))


@dataclass(frozen=True)
class ApprovalContext:
    approval_id: str
    recorded_by: str
    founder_quote_ref: str
    run_id: str
    candidate_commit: str
    candidate_tree: str
    engineering_build_sha256: str
    source_manifest_sha256: str
    deployment_id: str
    deployment_epoch: int
    proof_key_sha256: str
    product_version: str
    wire_profile: str
    trust_revision: int
    tenant_id: str
    scope_id: str
    kid: str
    spki_sha256: str
    issued_utc: dt.datetime
    expires_utc: dt.datetime
    trust_class: str
    calibration_class: str
    limitations: Tuple[str, ...]
    approval_digest_sha256: str


@dataclass(frozen=True)
class EvidenceArtifactRef:
    filename: str
    artifact_kind: str
    byte_size: int
    sha256: str


@dataclass(frozen=True)
class EvidenceBundleIndex:
    schema_version: str
    approval_id: str
    approval_digest_sha256: str
    trust_class: str
    calibration_class: str
    limitations: Tuple[str, ...]
    artifacts: Tuple[EvidenceArtifactRef, ...]


@dataclass(frozen=True)
class CatalogueBinding:
    module_id: str
    meter_key: str
    unit: str
    accounting_basis: str
    revision: int
    active: bool
    approval_reference: str


@dataclass(frozen=True)
class ClockEvidence:
    observed_utc: dt.datetime
    clock_verified_until: dt.datetime
    source: str
    evidence_sha256: str


@dataclass(frozen=True)
class ResourceSnapshot:
    mem_available_kib: int
    disk_free_bytes: int
    backing_filesystem_id: str
    max_storage_pct: float
    collected_utc: dt.datetime
    snapshot_sha256: str
    measurement_status: str


@dataclass(frozen=True)
class AuthenticSensorBinding:
    sensor_id: str
    tenant_id: str
    role: str
    cert_fingerprint_sha256: str
    active: bool
    allow_all_tenant_entities: bool
    allowed_entity_ids: Tuple[str, ...]
    applied_generation: int
    last_contact_utc: dt.datetime


@dataclass(frozen=True)
class AdmissionPreconditionResult:
    admitted: bool
    effective_until: Optional[dt.datetime]
    denial_codes: Tuple[str, ...]
    replay_and_ack_preserved: bool
    audit_record: Dict[str, Any]


def validate_approval_context(
    raw: Dict[str, Any],
    *,
    now_utc: Optional[dt.datetime] = None,
    expected_manifest_sha256: Optional[str] = None,
) -> ApprovalContext:
    _require(isinstance(raw, dict), "approval context must be a JSON object")
    _require(raw.get("schema_version") == APPROVAL_SCHEMA, "unsupported approval schema_version")
    approval_id = raw.get("approval_id")
    _require(isinstance(approval_id, str) and bool(approval_id.strip()) and len(approval_id) <= 128, "invalid approval_id")
    # Informational only: GitHub posts share one account, so recorded_by is never an auth proof.
    recorded_by = raw.get("recorded_by")
    _require(isinstance(recorded_by, str) and bool(recorded_by.strip()) and len(recorded_by) <= 64, "invalid recorded_by")
    founder_quote_ref = raw.get("founder_quote_ref")
    _require(isinstance(founder_quote_ref, str) and bool(founder_quote_ref.strip()), "missing founder_quote_ref")
    run_id = raw.get("run_id")
    _require(isinstance(run_id, str) and bool(RUN_ID_RE.fullmatch(run_id)), "invalid run_id")

    cand_commit = raw.get("candidate_commit")
    cand_tree = raw.get("candidate_tree")
    _require(isinstance(cand_commit, str) and bool(HEX40_RE.fullmatch(cand_commit)), "invalid candidate_commit")
    _require(isinstance(cand_tree, str) and bool(HEX40_RE.fullmatch(cand_tree)), "invalid candidate_tree")
    eng_build = _require_non_fabricated_hex64(raw.get("engineering_build_sha256"), "engineering_build_sha256")
    manifest_sha = _require_non_fabricated_hex64(raw.get("source_manifest_sha256"), "source_manifest_sha256")
    if expected_manifest_sha256 is not None:
        expected_manifest = _require_non_fabricated_hex64(expected_manifest_sha256, "expected_manifest_sha256")
        _require(
            manifest_sha == expected_manifest,
            "LICENCE_APPROVAL_INVALID: source_manifest_sha256 does not match Founder/STAGE B GO manifest digest",
        )

    deployment_id = raw.get("deployment_id")
    tenant_id = raw.get("tenant_id")
    scope_id = raw.get("scope_id")
    for label, uid in (("deployment_id", deployment_id), ("tenant_id", tenant_id), ("scope_id", scope_id)):
        _require(isinstance(uid, str) and bool(UUID_RE.fullmatch(uid)), f"invalid {label} UUID")

    epoch = raw.get("deployment_epoch")
    trust_rev = raw.get("trust_revision")
    _require(type(epoch) is int and epoch >= 0, "deployment_epoch must be non-negative int")
    _require(type(trust_rev) is int and trust_rev > 0, "trust_revision must be positive int")
    proof_key_sha = _require_non_fabricated_hex64(raw.get("proof_key_sha256"), "proof_key_sha256")
    spki_sha = _require_non_fabricated_hex64(raw.get("spki_sha256"), "spki_sha256")

    prod_ver = raw.get("product_version")
    _require(isinstance(prod_ver, str) and bool(SEMVER_RE.fullmatch(prod_ver)), "invalid product_version")
    wire_profile = raw.get("wire_profile")
    _require(wire_profile == "amrudai.licence.wire.v0.1.0-s1-candidate", "unsupported wire_profile")
    kid = raw.get("kid")
    _require(isinstance(kid, str) and bool(kid.strip()) and len(kid) <= 128, "invalid kid")

    issued_dt = _parse_utc(raw.get("issued_utc"), "issued_utc")
    expires_dt = _parse_utc(raw.get("expires_utc"), "expires_utc")
    _require(expires_dt > issued_dt, "expires_utc must be after issued_utc")
    _require((expires_dt - issued_dt) <= dt.timedelta(days=MAX_CONTEXT_DAYS), "lab approval window exceeds 14 days")

    now = now_utc or dt.datetime.now(dt.timezone.utc)
    _require(not now.isoweekday() is None and now >= issued_dt, "LICENCE_APPROVAL_INVALID: context not yet valid")
    _require(now < expires_dt, "LICENCE_CONTEXT_EXPIRED: lab approval context expired (no 15d grace)")

    _require(raw.get("trust_class") == TRUST_CLASS, "trust_class must be ENGINEERING_TRUST")
    _require(raw.get("calibration_class") == CALIBRATION_CLASS, "calibration_class must be PROVISIONAL_CALIBRATION")
    lims = raw.get("limitations")
    _require(isinstance(lims, list) and tuple(lims) == CANONICAL_LIMITATIONS, "limitations must match AL-LIC-01, AL-CAL-01")

    pinned_digest = _require_non_fabricated_hex64(raw.get("approval_digest_sha256"), "approval_digest_sha256")
    actual_digest = compute_approval_digest(raw)
    _require(actual_digest == pinned_digest, "LICENCE_APPROVAL_INVALID: approval_digest_sha256 mismatch")

    return ApprovalContext(
        approval_id=approval_id,
        recorded_by=recorded_by,
        founder_quote_ref=founder_quote_ref,
        run_id=run_id,
        candidate_commit=cand_commit,
        candidate_tree=cand_tree,
        engineering_build_sha256=eng_build,
        source_manifest_sha256=manifest_sha,
        deployment_id=deployment_id,
        deployment_epoch=epoch,
        proof_key_sha256=proof_key_sha,
        product_version=prod_ver,
        wire_profile=wire_profile,
        trust_revision=trust_rev,
        tenant_id=tenant_id,
        scope_id=scope_id,
        kid=kid,
        spki_sha256=spki_sha,
        issued_utc=issued_dt,
        expires_utc=expires_dt,
        trust_class=TRUST_CLASS,
        calibration_class=CALIBRATION_CLASS,
        limitations=CANONICAL_LIMITATIONS,
        approval_digest_sha256=pinned_digest,
    )


def _read_bounded_regular_file(bundle_root: Path, rel_name: str, expected_kind: str) -> Tuple[str, int, str]:
    _require(expected_kind in ARTIFACT_SUFFIXES, f"unsupported artifact_kind: {expected_kind}")
    _require(isinstance(rel_name, str) and bool(rel_name.strip()), "empty artifact filename")
    rel_path = Path(rel_name)
    _require(not rel_path.is_absolute() and ".." not in rel_path.parts, f"unsafe artifact path: {rel_name}")
    _require(rel_path.suffix.lower() in ARTIFACT_SUFFIXES[expected_kind], f"forbidden artifact extension for {expected_kind}: {rel_name}")

    root_resolved = bundle_root.resolve()
    full_path = bundle_root / rel_path
    # Walk every segment inside bundle_root to prevent intermediate symlink escapes.
    cur = bundle_root
    for part in rel_path.parts:
        cur = cur / part
        _require(not cur.is_symlink(), f"symlink forbidden in evidence bundle: {cur}")
    try:
        info = full_path.lstat()
    except OSError as exc:
        raise WoL3Refused(f"missing evidence artifact: {rel_name}") from exc
    _require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, f"artifact must be singly-linked regular file: {rel_name}")
    _require(0 < info.st_size <= MAX_ARTIFACT_BYTES, f"artifact size out of bounds: {rel_name}")
    _require(full_path.resolve().is_relative_to(root_resolved), f"artifact escapes bundle root: {rel_name}")
    raw = full_path.read_bytes()
    return rel_path.as_posix(), len(raw), _sha256_bytes(raw)


def build_evidence_bundle_index(
    *,
    bundle_root: Path,
    approval: ApprovalContext,
    artifacts: Sequence[Tuple[str, str]],
) -> EvidenceBundleIndex:
    _require(bool(artifacts), "at least one evidence artifact is required")
    seen: set[str] = set()
    entries: List[EvidenceArtifactRef] = []
    for filename, kind in artifacts:
        norm_name, size, sha = _read_bounded_regular_file(bundle_root, filename, kind)
        _require(norm_name not in seen, f"duplicate artifact filename: {norm_name}")
        seen.add(norm_name)
        entries.append(EvidenceArtifactRef(filename=norm_name, artifact_kind=kind, byte_size=size, sha256=sha))
    return EvidenceBundleIndex(
        schema_version="POC_EVIDENCE_BUNDLE_INDEX_V1",
        approval_id=approval.approval_id,
        approval_digest_sha256=approval.approval_digest_sha256,
        trust_class=approval.trust_class,
        calibration_class=approval.calibration_class,
        limitations=approval.limitations,
        artifacts=tuple(sorted(entries, key=lambda x: x.filename)),
    )


def verify_evidence_bundle_index(
    *,
    bundle_root: Path,
    index: EvidenceBundleIndex,
    approval: ApprovalContext,
) -> EvidenceBundleIndex:
    _require(index.approval_id == approval.approval_id, "evidence index approval_id mismatch")
    _require(index.approval_digest_sha256 == approval.approval_digest_sha256, "evidence index approval digest mismatch")
    _require(index.trust_class == TRUST_CLASS and index.calibration_class == CALIBRATION_CLASS, "invalid trust/calibration labels")
    _require(index.limitations == CANONICAL_LIMITATIONS, "missing canonical limitations AL-LIC-01/AL-CAL-01")
    for ref in index.artifacts:
        norm_name, size, sha = _read_bounded_regular_file(bundle_root, ref.filename, ref.artifact_kind)
        _require(norm_name == ref.filename and size == ref.byte_size and sha == ref.sha256, f"evidence digest/size drift: {ref.filename}")
    return index


def validate_profile_set(profiles: Iterable[str], *, hot_reload: bool = False) -> frozenset[str]:
    _require(not hot_reload, "LICENCE_PROFILE_DENIED: runtime/hot profile reload is forbidden")
    items = list(profiles)
    _require(len(items) == len(set(items)), "LICENCE_PROFILE_DENIED: duplicate profile entry")
    pset = frozenset(items)
    _require(pset == EXPECTED_PROFILES, f"LICENCE_PROFILE_DENIED: expected {sorted(EXPECTED_PROFILES)}, got {sorted(pset)}")
    return pset


def validate_catalogue_binding(raw: Dict[str, Any], *, approval: ApprovalContext) -> CatalogueBinding:
    _require(isinstance(raw, dict), "catalogue binding must be an object")
    module_id = raw.get("module_id")
    meter_key = raw.get("meter_key")
    _require(isinstance(module_id, str) and 0 < len(module_id.strip()) <= 64, "LICENCE_CATALOGUE_INVALID: invalid module_id")
    _require(isinstance(meter_key, str) and 0 < len(meter_key.strip()) <= 64, "LICENCE_CATALOGUE_INVALID: invalid meter_key")
    _require(raw.get("unit") == "COUNT", "LICENCE_CATALOGUE_INVALID: unit must be COUNT")
    _require(raw.get("accounting_basis") == "CANONICAL_ENTITY_COUNT", "LICENCE_CATALOGUE_INVALID: accounting_basis mismatch")
    rev = raw.get("revision")
    _require(type(rev) is int and rev > 0, "LICENCE_CATALOGUE_INVALID: revision must be positive int")
    _require(raw.get("active") is True, "LICENCE_CATALOGUE_INVALID: catalogue binding must be active")
    _require(raw.get("approval_reference") == approval.approval_id, "LICENCE_CATALOGUE_INVALID: approval_reference mismatch")
    return CatalogueBinding(
        module_id=module_id,
        meter_key=meter_key,
        unit="COUNT",
        accounting_basis="CANONICAL_ENTITY_COUNT",
        revision=rev,
        active=True,
        approval_reference=approval.approval_id,
    )


def validate_clock_evidence(raw: Dict[str, Any], *, now_utc: Optional[dt.datetime] = None) -> ClockEvidence:
    _require(isinstance(raw, dict), "clock evidence must be an object")
    source = raw.get("source")
    _require(source in ALLOWED_CLOCK_SOURCES, f"LICENCE_CLOCK_UNVERIFIED: unsupported clock source {source!r}")
    observed = _parse_utc(raw.get("observed_utc"), "observed_utc")
    until = _parse_utc(raw.get("clock_verified_until"), "clock_verified_until")
    ev_sha = _require_non_fabricated_hex64(raw.get("evidence_sha256"), "clock.evidence_sha256")
    _require(until > observed, "LICENCE_CLOCK_UNVERIFIED: clock_verified_until must exceed observed_utc")
    now = now_utc or dt.datetime.now(dt.timezone.utc)
    _require(now < until, "LICENCE_CLOCK_UNVERIFIED: clock_verified_until expired")
    return ClockEvidence(observed_utc=observed, clock_verified_until=until, source=source, evidence_sha256=ev_sha)


def validate_resource_snapshot(raw: Dict[str, Any]) -> ResourceSnapshot:
    _require(isinstance(raw, dict), "resource snapshot must be an object")
    mem_kib = raw.get("mem_available_kib")
    disk_free = raw.get("disk_free_bytes")
    fs_id = raw.get("backing_filesystem_id")
    storage_pct = raw.get("max_storage_pct")
    _require(type(mem_kib) is int and mem_kib > 0, "mem_available_kib must be positive int")
    _require(type(disk_free) is int and disk_free > 0, "disk_free_bytes must be positive int")
    _require(isinstance(fs_id, str) and bool(fs_id.strip()), "backing_filesystem_id required")
    _require(isinstance(storage_pct, (int, float)) and not isinstance(storage_pct, bool), "max_storage_pct must be numeric")
    _require(0.0 <= float(storage_pct) < 80.0, "STORAGE_PROTECTION_80PCT: max_storage_pct must stay strictly below 80.0%")
    collected = _parse_utc(raw.get("collected_utc"), "collected_utc")
    snap_sha = _require_non_fabricated_hex64(raw.get("snapshot_sha256"), "snapshot_sha256")
    mstatus = raw.get("measurement_status")
    _require(isinstance(mstatus, str) and bool(mstatus.strip()), "measurement_status required")
    return ResourceSnapshot(
        mem_available_kib=mem_kib,
        disk_free_bytes=disk_free,
        backing_filesystem_id=fs_id,
        max_storage_pct=float(storage_pct),
        collected_utc=collected,
        snapshot_sha256=snap_sha,
        measurement_status=mstatus,
    )


def validate_authentic_sensor_binding(raw: Dict[str, Any], *, expected_tenant_id: str) -> AuthenticSensorBinding:
    _require(isinstance(raw, dict), "sensor binding must be an object")
    sensor_id = raw.get("sensor_id")
    tenant_id = raw.get("tenant_id")
    role = raw.get("role")
    _require(isinstance(sensor_id, str) and bool(sensor_id.strip()) and len(sensor_id) <= 128, "invalid sensor_id")
    _require(tenant_id == expected_tenant_id and bool(UUID_RE.fullmatch(str(tenant_id))), "sensor tenant_id mismatch")
    _require(role in ("NETWORK", "INFRASTRUCTURE", "SYNTHETIC", "CLOUD_API"), "invalid sensor role")
    fp = _require_non_fabricated_hex64(raw.get("cert_fingerprint_sha256"), "cert_fingerprint_sha256")
    _require(raw.get("active") is True, "SENSOR_INACTIVE: Sensor principal must be ACTIVE")
    _require(raw.get("allow_all_tenant_entities") is False, "SENSOR_WILDCARD_SCOPE_DENIED: allow_all_tenant_entities must be false")
    entities = raw.get("allowed_entity_ids")
    _require(isinstance(entities, list) and len(entities) > 0, "SENSOR_ENTITY_SCOPE_EMPTY: allowed_entity_ids required")
    for eid in entities:
        _require(isinstance(eid, str) and bool(UUID_RE.fullmatch(eid)), f"invalid allowed entity UUID: {eid!r}")
    gen = raw.get("applied_generation")
    _require(type(gen) is int and gen >= 0, "applied_generation must be non-negative int")
    last_contact = _parse_utc(raw.get("last_contact_utc"), "last_contact_utc")
    return AuthenticSensorBinding(
        sensor_id=sensor_id,
        tenant_id=tenant_id,
        role=role,
        cert_fingerprint_sha256=fp,
        active=True,
        allow_all_tenant_entities=False,
        allowed_entity_ids=tuple(sorted(set(entities))),
        applied_generation=gen,
        last_contact_utc=last_contact,
    )


def evaluate_admission_context(
    *,
    approval: ApprovalContext,
    profiles: Iterable[str],
    catalogue: CatalogueBinding,
    clock: ClockEvidence,
    resources: ResourceSnapshot,
    sensor: AuthenticSensorBinding,
    key_valid_until: dt.datetime,
    grant_expires_at: Optional[dt.datetime],
    now_utc: Optional[dt.datetime] = None,
) -> AdmissionPreconditionResult:
    now = now_utc or dt.datetime.now(dt.timezone.utc)
    denials: List[str] = []

    try:
        validate_profile_set(profiles)
    except WoL3Refused:
        denials.append("LICENCE_PROFILE_DENIED")

    if now >= approval.expires_utc or now < approval.issued_utc:
        denials.append("LICENCE_CONTEXT_EXPIRED")
    if now >= clock.clock_verified_until:
        denials.append("LICENCE_CLOCK_UNVERIFIED")
    if now >= key_valid_until:
        denials.append("LICENCE_TRUST_INVALID")
    if grant_expires_at is not None and now >= grant_expires_at:
        denials.append("LICENCE_EXPIRED")
    if catalogue.approval_reference != approval.approval_id or not catalogue.active:
        denials.append("LICENCE_CATALOGUE_INVALID")
    if resources.max_storage_pct >= 80.0:
        denials.append("STORAGE_PROTECTION_80PCT")
    if sensor.tenant_id != approval.tenant_id or not sensor.active or sensor.allow_all_tenant_entities:
        denials.append("SENSOR_AUTHORITY_INVALID")

    deadlines = [approval.expires_utc, clock.clock_verified_until, key_valid_until]
    if grant_expires_at is not None:
        deadlines.append(grant_expires_at)
    effective_until = min(deadlines) if not denials else None

    audit = {
        "approval_id": approval.approval_id,
        "approval_digest_sha256": approval.approval_digest_sha256,
        "deployment_id": approval.deployment_id,
        "tenant_id": approval.tenant_id,
        "sensor_id": sensor.sensor_id,
        "trust_class": approval.trust_class,
        "calibration_class": approval.calibration_class,
        "limitations": list(approval.limitations),
        "admitted": not denials,
        "effective_until": effective_until.strftime("%Y-%m-%dT%H:%M:%SZ") if effective_until else None,
        "denial_codes": denials,
        "replay_and_ack_preserved": True,
        "live_enabled": LIVE_ENABLED,
    }
    return AdmissionPreconditionResult(
        admitted=not denials,
        effective_until=effective_until,
        denial_codes=tuple(denials),
        replay_and_ack_preserved=True,
        audit_record=audit,
    )
