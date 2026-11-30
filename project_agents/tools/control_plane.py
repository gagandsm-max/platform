"""Control Plane v2 contracts: state machine, task manifests, and handoffs.

Validation is explicit and deterministic. It uses only the Python standard
library. JSON schemas in project_agents/schemas/ remain the human/machine
contract documents; this module enforces them without generating those files.
"""

from __future__ import annotations

import hashlib
import json
import re
import subprocess
from datetime import datetime
from pathlib import Path
from typing import Any, Mapping

REPO_ROOT = Path(__file__).resolve().parents[2]
AGENTS_ROOT = REPO_ROOT / "project_agents"
STATE_MACHINE_PATH = AGENTS_ROOT / "control_plane_state_machine.json"
TASK_SCHEMA_PATH = AGENTS_ROOT / "schemas" / "task_manifest.schema.json"
HANDOFF_SCHEMA_PATH = AGENTS_ROOT / "schemas" / "handoff.schema.json"
MANIFEST_PATH = AGENTS_ROOT / "manifest.json"
SKILLS_MANIFEST_PATH = AGENTS_ROOT / "skills" / "manifest.json"
TOOL_AUTHORITY_PATH = AGENTS_ROOT / "tool_authority.json"

SCHEMA_VERSION = "v2"
GIT_SHA_RE = re.compile(r"^[0-9a-f]{40}$")
ISO_TIME_RE = re.compile(
    r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$"
)
TASK_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{1,127}$")
AGENT_NAME_RE = re.compile(r"^[a-z][a-z0-9-]*$")
SKILL_NAME_RE = re.compile(r"^[a-z][a-z0-9_]*$")

WRITER_SELF_CERTIFY_FORBIDDEN = frozenset(
    {"REALITY_GATE", "MERGE_READY", "POST_MERGE_VERIFY", "COMPLETE"}
)
PROTECTED_REVIEW_STATES = frozenset({
    "SOURCE_REVIEW", "ADVERSARIAL_RUNTIME", "SECURITY_DOMAIN_REVIEW", "CI_VALIDATION", "REALITY_GATE",
    "MERGE_READY", "POST_MERGE_VERIFY", "COMPLETE",
})
EVIDENCE_REQUIRED_CLAIM_TYPES = frozenset(
    {"SOURCE_FACT", "EXECUTION_EVIDENCE", "CI_EVIDENCE"}
)
UNVERIFIED = "UNVERIFIED"
CLAIM_TYPES = frozenset(
    {"SOURCE_FACT", "EXECUTION_EVIDENCE", "CI_EVIDENCE", "INFERENCE", "UNVERIFIED"}
)
PROVISIONAL_SCOPE_PHASES = frozenset({"INTAKE", "REBASELINE", "REQUIREMENTS", "DIAGNOSIS"})
EXCEPTION_STATES = frozenset({"BLOCKED", "REJECTED"})
HEAD_REQUIRED_STATES = frozenset(
    {
        "ROUTING",
        "IMPLEMENTATION",
        "LOCAL_VALIDATION",
        "SOURCE_REVIEW",
        "ADVERSARIAL_RUNTIME",
        "SECURITY_DOMAIN_REVIEW",
        "CI_VALIDATION",
        "REALITY_GATE",
        "MERGE_READY",
        "POST_MERGE_VERIFY",
        "COMPLETE",
    }
)
FROZEN_SCOPE_STATES = frozenset(
    {
        "IMPLEMENTATION",
        "LOCAL_VALIDATION",
        "SOURCE_REVIEW",
        "ADVERSARIAL_RUNTIME",
        "SECURITY_DOMAIN_REVIEW",
        "CI_VALIDATION",
        "REALITY_GATE",
        "MERGE_READY",
        "POST_MERGE_VERIFY",
        "COMPLETE",
    }
)
VALIDATION_GATE_STATES = frozenset(
    {
        "LOCAL_VALIDATION",
        "SOURCE_REVIEW",
        "ADVERSARIAL_RUNTIME",
        "SECURITY_DOMAIN_REVIEW",
        "CI_VALIDATION",
        "REALITY_GATE",
        "MERGE_READY",
        "POST_MERGE_VERIFY",
        "COMPLETE",
    }
)


class ControlPlaneError(ValueError):
    """Deterministic Control Plane v2 contract failure."""


def load_json(path: Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"))


def load_state_machine(path: Path = STATE_MACHINE_PATH) -> dict[str, Any]:
    data = load_json(path)
    if not isinstance(data, dict):
        raise ControlPlaneError("state machine must be a JSON object")
    return data


def load_tool_authority(path: Path = TOOL_AUTHORITY_PATH) -> dict[str, Any]:
    data = load_json(path)
    if not isinstance(data, dict):
        raise ControlPlaneError("tool_authority.json must be an object")
    if data.get("schemaVersion") != 1:
        raise ControlPlaneError("tool_authority.json schemaVersion must be 1")
    tools = data.get("tools")
    legal = data.get("legalCombinations")
    if not isinstance(tools, dict) or not tools:
        raise ControlPlaneError("tool_authority.json tools must be a non-empty object")
    if not isinstance(legal, dict):
        raise ControlPlaneError("tool_authority.json legalCombinations must be an object")
    for key in (
        "defaultWriterTools",
        "writerTools",
        "neverWriterTools",
        "verifierTools",
        "gatekeepers",
        "prohibitedWriterTools",
        "writerElevationAuthorizers",
    ):
        if key not in legal or not isinstance(legal[key], list) or not legal[key]:
            raise ControlPlaneError(
                f"tool_authority.json legalCombinations.{key} must be a non-empty array"
            )
    if not isinstance(legal.get("exceptionalWriterTools"), list):
        raise ControlPlaneError(
            "tool_authority.json legalCombinations.exceptionalWriterTools must be an array"
        )
    default_writers = set(legal["defaultWriterTools"])
    exceptional_writers = set(legal["exceptionalWriterTools"])
    never_writers = set(legal["neverWriterTools"])
    writer_tools = set(legal["writerTools"])
    if not default_writers <= writer_tools or not exceptional_writers <= writer_tools:
        raise ControlPlaneError(
            "tool_authority.json defaultWriterTools and exceptionalWriterTools must be subsets of writerTools"
        )
    if never_writers & writer_tools:
        raise ControlPlaneError(
            "tool_authority.json neverWriterTools must not intersect writerTools"
        )
    if "cursor-cli" not in default_writers:
        raise ControlPlaneError("tool_authority.json defaultWriterTools must include cursor-cli")
    if "cursor-cloud" in writer_tools or "github-copilot" in writer_tools:
        raise ControlPlaneError(
            "tool_authority.json must not authorize cursor-cloud or github-copilot as writers"
        )
    for tool_id in never_writers | set(legal.get("prohibitedWriterTools") or []):
        tool = tools.get(tool_id)
        if tool is None:
            raise ControlPlaneError(f"tool_authority.json references unknown restricted tool {tool_id!r}")
        if tool.get("mayWriteProductCode") is not False or "writer" in tool.get("roles", []):
            raise ControlPlaneError(
                f"tool_authority.json restricted tool {tool_id!r} must not have writer capability"
            )
    for tool_id in writer_tools:
        tool = tools.get(tool_id)
        if tool is None or tool.get("mayWriteProductCode") is not True or tool.get("status") == "prohibited":
            raise ControlPlaneError(
                f"tool_authority.json authorized writer {tool_id!r} lacks effective write authority"
            )
    return data


def validate_writer_elevation(
    elevation: Any,
    *,
    label: str = "writerElevation",
    authority: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    """Validate the exceptional-writer elevation object."""
    auth = dict(authority) if authority is not None else load_tool_authority()
    legal = auth["legalCombinations"]
    obj = _require_object(elevation, label)
    _unknown_keys(
        obj,
        {
            "authorizedBy", "reason", "isolatedWorkspace", "assignedIssue",
            "assignedHead", "assignedBranch", "assignedWorktree", "allowedFileScope",
            "noPush", "noMerge", "noAutonomousDispatch",
        },
        label,
    )
    # This field records the declared process authority only. It is not an
    # authenticated identity assertion; observed assignment and role checks
    # below remain mandatory and do not provide cryptographic authentication.
    authorized_by = _require_enum(
        obj.get("authorizedBy"),
        f"{label}.authorizedBy",
        set(legal["writerElevationAuthorizers"]),
    )
    reason = _require_string(obj.get("reason"), f"{label}.reason")
    if obj.get("isolatedWorkspace") is not True:
        raise ControlPlaneError(f"{label}.isolatedWorkspace must be true")
    if "antigravity" in set(legal["exceptionalWriterTools"]):
        issue = obj.get("assignedIssue")
        if not isinstance(issue, int) or isinstance(issue, bool) or issue < 1:
            raise ControlPlaneError(f"{label}.assignedIssue must be a positive issue number")
        _require_sha(obj.get("assignedHead"), f"{label}.assignedHead")
        for key in ("assignedBranch", "assignedWorktree"):
            _require_string(obj.get(key), f"{label}.{key}")
        allowed_scope = _require_string_array(
            obj.get("allowedFileScope"), f"{label}.allowedFileScope"
        )
        if not allowed_scope or any(not item.strip() for item in allowed_scope):
            raise ControlPlaneError(
                f"{label}.allowedFileScope must contain non-empty strings"
            )
        for item in allowed_scope:
            _validate_scope_path(item, f"{label}.allowedFileScope")
        for key in ("noPush", "noMerge", "noAutonomousDispatch"):
            if obj.get(key) is not True:
                raise ControlPlaneError(f"{label}.{key} must be true")
    return {
        "authorizedBy": authorized_by,
        "reason": reason,
        "isolatedWorkspace": True,
        **({key: obj[key] for key in (
            "assignedIssue", "assignedHead", "assignedBranch", "assignedWorktree",
            "allowedFileScope", "noPush", "noMerge", "noAutonomousDispatch",
        )} if "antigravity" in set(legal["exceptionalWriterTools"]) else {}),
    }


def assert_legal_tool_roles(
    *,
    writer_tool: str,
    verifier_tool: str,
    gatekeeper: str,
    status: str,
    writer_elevation: Any | None = None,
    authority: Mapping[str, Any] | None = None,
) -> None:
    """Enforce canonical tool-authority combinations for task manifests."""
    auth = dict(authority) if authority is not None else load_tool_authority()
    tools = auth["tools"]
    legal = auth["legalCombinations"]
    default_writers = set(legal["defaultWriterTools"])
    exceptional_writers = set(legal["exceptionalWriterTools"])
    never_writers = set(legal["neverWriterTools"])
    if writer_tool not in tools:
        raise ControlPlaneError(f"writerTool {writer_tool!r} is not a declared tool id")
    if verifier_tool not in tools:
        raise ControlPlaneError(f"verifierTool {verifier_tool!r} is not a declared tool id")
    if gatekeeper not in tools:
        raise ControlPlaneError(f"gatekeeper {gatekeeper!r} is not a declared tool id")

    writer_status = tools[writer_tool].get("status")
    if writer_status == "suspended":
        raise ControlPlaneError(
            f"writerTool {writer_tool!r} is suspended by tool_authority.json "
            "and cannot be selected until Founder reactivation"
        )
    if (
        writer_tool in never_writers
        or writer_tool in set(legal.get("prohibitedWriterTools") or [])
        or writer_status == "prohibited"
    ):
        raise ControlPlaneError(
            f"writerTool {writer_tool!r} is prohibited by tool_authority.json"
            + (" and cannot be authorized via writerElevation" if writer_elevation is not None else "")
        )
    if writer_tool not in set(legal["writerTools"]):
        raise ControlPlaneError(
            f"writerTool {writer_tool!r} is not an authorized writer under tool_authority.json"
        )

    if writer_tool in default_writers:
        if writer_elevation is not None:
            raise ControlPlaneError(
                f"writerTool {writer_tool!r} is the default writer and must not include writerElevation"
            )
    elif writer_tool in exceptional_writers:
        if writer_elevation is None:
            raise ControlPlaneError(
                f"writerTool {writer_tool!r} requires explicit writerElevation "
                "(authorizedBy, reason, isolatedWorkspace=true)"
            )
        elevation = validate_writer_elevation(writer_elevation, authority=auth)
        if writer_tool == "antigravity":
            if verifier_tool == "antigravity":
                raise ControlPlaneError("Antigravity cannot verify or audit its own writes")
    elif writer_elevation is not None:
        raise ControlPlaneError(
            f"writerTool {writer_tool!r} is an authorized non-default writer and must not include writerElevation"
        )

    if tools[writer_tool].get("mayWriteProductCode") is not True:
        raise ControlPlaneError(f"writerTool {writer_tool!r} lacks mayWriteProductCode authority")

    verifier_record = tools[verifier_tool]
    verifier_status = verifier_record.get("status")
    if verifier_status != "authorized":
        raise ControlPlaneError(
            f"verifierTool {verifier_tool!r} is not effectively authorized by tool_authority.json"
        )
    if verifier_tool in set(legal.get("prohibitedVerifierTools") or []):
        raise ControlPlaneError(
            f"verifierTool {verifier_tool!r} is prohibited by tool_authority.json"
        )
    if "verifier" not in verifier_record.get("roles", []) or verifier_record.get("mayVerify") is not True:
        raise ControlPlaneError(f"verifierTool {verifier_tool!r} lacks independent review authority")
    if verifier_tool not in set(legal["verifierTools"]):
        raise ControlPlaneError(
            f"verifierTool {verifier_tool!r} is not an authorized verifier under tool_authority.json"
        )
    gatekeeper_record = tools[gatekeeper]
    if gatekeeper_record.get("status") != "authorized":
        raise ControlPlaneError(
            f"gatekeeper {gatekeeper!r} is not effectively authorized by tool_authority.json"
        )
    if gatekeeper in set(legal.get("prohibitedGatekeepers") or []):
        raise ControlPlaneError(
            f"gatekeeper {gatekeeper!r} is prohibited by tool_authority.json"
        )
    if gatekeeper not in set(legal["gatekeepers"]):
        raise ControlPlaneError(
            f"gatekeeper {gatekeeper!r} is not an authorized gatekeeper under tool_authority.json"
        )
    if "gatekeeper" not in gatekeeper_record.get("roles", []) or gatekeeper_record.get("mayCertify") is not True:
        raise ControlPlaneError(f"gatekeeper {gatekeeper!r} lacks effective gatekeeping authority")
    if writer_tool == "chatgpt-github" and gatekeeper != "founder":
        raise ControlPlaneError("ChatGPT + GitHub-authored changes require Founder as gatekeeper")
    if writer_tool == verifier_tool:
        raise ControlPlaneError(
            "writerTool and verifierTool must be distinct; writers cannot self-verify"
        )
    if writer_tool == gatekeeper:
        raise ControlPlaneError(
            "writerTool and gatekeeper must be distinct; writers cannot self-certify"
        )
    if status in WRITER_SELF_CERTIFY_FORBIDDEN and writer_tool == gatekeeper:
        raise ControlPlaneError(
            f"writerTool cannot be gatekeeper for self-certification status {status}"
        )


def authoritative_states(machine: Mapping[str, Any] | None = None) -> list[str]:
    machine = machine or load_state_machine()
    states = machine.get("states")
    if not isinstance(states, list) or not states or not all(isinstance(item, str) for item in states):
        raise ControlPlaneError("state machine states must be a non-empty string array")
    return list(states)


def ordered_flow(machine: Mapping[str, Any] | None = None) -> list[str]:
    machine = machine or load_state_machine()
    flow = machine.get("orderedFlow")
    if not isinstance(flow, list) or not all(isinstance(item, str) for item in flow):
        raise ControlPlaneError("state machine orderedFlow must be a string array")
    return list(flow)


def legal_transitions(machine: Mapping[str, Any] | None = None) -> dict[str, list[str]]:
    machine = machine or load_state_machine()
    raw = machine.get("transitions")
    if not isinstance(raw, dict):
        raise ControlPlaneError("state machine transitions must be an object")
    out: dict[str, list[str]] = {}
    for source, targets in raw.items():
        if not isinstance(source, str) or not isinstance(targets, list) or not all(
            isinstance(item, str) for item in targets
        ):
            raise ControlPlaneError("state machine transitions must map strings to string arrays")
        out[source] = list(targets)
    return out


def _manifest_entries(data: Any, label: str) -> list[dict[str, Any]]:
    if isinstance(data, list):
        entries = data
    elif isinstance(data, dict):
        for key in ("agents", "skills"):
            if isinstance(data.get(key), list):
                entries = data[key]
                break
        else:
            raise ControlPlaneError(f"{label} must be an array or an object with an agents/skills array")
    else:
        raise ControlPlaneError(f"{label} must be a JSON array")
    out: list[dict[str, Any]] = []
    for item in entries:
        if not isinstance(item, dict) or not isinstance(item.get("name"), str):
            raise ControlPlaneError(f"{label} entries must include a string name")
        out.append(item)
    return out


def load_agent_names(path: Path = MANIFEST_PATH) -> set[str]:
    return {item["name"] for item in _manifest_entries(load_json(path), "agent manifest")}


def load_skill_names(path: Path = SKILLS_MANIFEST_PATH) -> set[str]:
    return {item["name"] for item in _manifest_entries(load_json(path), "skill manifest")}


def schema_enum(schema: Mapping[str, Any], *path: str) -> list[str]:
    cursor: Any = schema
    for key in path:
        if not isinstance(cursor, dict) or key not in cursor:
            raise ControlPlaneError(f"schema path {'.'.join(path)} is missing")
        cursor = cursor[key]
    if not isinstance(cursor, list) or not cursor or not all(isinstance(item, str) for item in cursor):
        raise ControlPlaneError(f"schema path {'.'.join(path)} must be a non-empty string enum")
    return list(cursor)


def assert_schema_state_enums_match_machine(
    machine: Mapping[str, Any] | None = None,
    task_schema: Mapping[str, Any] | None = None,
    handoff_schema: Mapping[str, Any] | None = None,
) -> None:
    states = authoritative_states(machine)
    task_schema = task_schema or load_json(TASK_SCHEMA_PATH)
    handoff_schema = handoff_schema or load_json(HANDOFF_SCHEMA_PATH)
    task_status = schema_enum(task_schema, "properties", "status", "enum")
    handoff_phase = schema_enum(handoff_schema, "properties", "phase", "enum")
    handoff_next = schema_enum(handoff_schema, "properties", "nextState", "enum")
    for label, values in (
        ("task_manifest.status", task_status),
        ("handoff.phase", handoff_phase),
        ("handoff.nextState", handoff_next),
    ):
        if values != states:
            raise ControlPlaneError(
                f"{label} enum {values!r} does not match authoritative state machine {states!r}"
            )


def assert_schema_tool_enums_match_authority(
    authority: Mapping[str, Any] | None = None,
    task_schema: Mapping[str, Any] | None = None,
) -> None:
    """Prove task_manifest writer/verifier/gatekeeper enums match tool_authority.json."""
    auth = dict(authority) if authority is not None else load_tool_authority()
    task_schema = task_schema or load_json(TASK_SCHEMA_PATH)
    legal = auth["legalCombinations"]
    expected = {
        "writerTool": list(legal["writerTools"]),
        "verifierTool": list(legal["verifierTools"]),
        "gatekeeper": list(legal["gatekeepers"]),
    }
    for field, want in expected.items():
        got = schema_enum(task_schema, "properties", field, "enum")
        if got != want:
            raise ControlPlaneError(
                f"task_manifest.{field} enum {got!r} does not match "
                f"tool_authority.json legalCombinations ({want!r})"
            )
    never_writers = set(legal["neverWriterTools"])
    if set(expected["writerTool"]) & never_writers:
        raise ControlPlaneError(
            "tool_authority writerTools must not include never-writer tools"
        )
    if "cursor-cloud" in expected["writerTool"] or "github-copilot" in expected["writerTool"]:
        raise ControlPlaneError(
            "tool_authority writerTools must not include prohibited cursor-cloud or github-copilot"
        )
    elevation = task_schema.get("properties", {}).get("writerElevation")
    if not isinstance(elevation, dict):
        raise ControlPlaneError("task_manifest.writerElevation schema object is required")
    auth_by = schema_enum(elevation, "properties", "authorizedBy", "enum")
    if auth_by != list(legal["writerElevationAuthorizers"]):
        raise ControlPlaneError(
            "task_manifest.writerElevation.authorizedBy enum must match "
            "tool_authority writerElevationAuthorizers"
        )
    assert_schema_writer_elevation_conditionals(task_schema)


def assert_schema_writer_elevation_conditionals(
    task_schema: Mapping[str, Any] | None = None,
) -> None:
    """Prove JSON Schema encodes the same elevation rules as runtime validation."""
    task_schema = task_schema or load_json(TASK_SCHEMA_PATH)
    allof = task_schema.get("allOf")
    if not isinstance(allof, list) or not allof:
        raise ControlPlaneError(
            "task_manifest.schema.json must declare allOf writerElevation conditionals"
        )

    def _writer_const(branch: Mapping[str, Any]) -> str | None:
        props = branch.get("properties")
        if not isinstance(props, dict):
            return None
        writer = props.get("writerTool")
        if isinstance(writer, dict) and isinstance(writer.get("const"), str):
            return writer["const"]
        return None

    by_writer: dict[str, Mapping[str, Any]] = {}
    for item in allof:
        if not isinstance(item, dict):
            continue
        cond = item.get("if")
        then = item.get("then")
        if not isinstance(cond, dict) or not isinstance(then, dict):
            continue
        writer = _writer_const(cond)
        if writer is None:
            continue
        by_writer[writer] = then

    for writer in ("cursor-cli", "codex", "antigravity", "chatgpt-github"):
        if writer not in by_writer:
            raise ControlPlaneError(
                f"task_manifest.schema.json missing writerElevation conditional for {writer}"
            )
    for writer in ("cursor-cli", "codex", "chatgpt-github"):
        then = by_writer[writer]
        forbidden = then.get("not")
        if not (
            isinstance(forbidden, dict)
            and forbidden.get("required") == ["writerElevation"]
        ):
            raise ControlPlaneError(
                f"{writer} conditional must forbid writerElevation via not.required"
            )
    ag_required = by_writer["antigravity"].get("required")
    if not {"writerElevation", "issueNumber"} <= set(ag_required or []):
        raise ControlPlaneError(
            "antigravity conditional must require writerElevation and issueNumber"
        )

    never = {"cursor-cloud", "github-copilot", "founder"}
    writer_enum = set(schema_enum(task_schema, "properties", "writerTool", "enum"))
    if writer_enum & never:
        raise ControlPlaneError(
            "task_manifest.writerTool enum must not include never-writer tools"
        )


def is_legal_transition(source: str, target: str, machine: Mapping[str, Any] | None = None) -> bool:
    transitions = legal_transitions(machine)
    return target in transitions.get(source, [])


def assert_legal_transition(
    source: str,
    target: str,
    *,
    actor_role: str | None = None,
    machine: Mapping[str, Any] | None = None,
) -> None:
    """Validate transition shape only; actor_role is an unauthenticated claim.

    This helper does not persist state, dispatch work, merge changes, or accept
    evidence. A caller must not treat a successful result as authenticated
    protected execution or certification.
    """
    machine = machine or load_state_machine()
    states = set(authoritative_states(machine))
    if source not in states:
        raise ControlPlaneError(f"unknown source state {source}")
    if target not in states:
        raise ControlPlaneError(f"unknown target state {target}")
    if not is_legal_transition(source, target, machine):
        raise ControlPlaneError(f"illegal control-plane transition {source} -> {target}")
    allowed_roles = {"writer", "verifier", "gatekeeper", "control_plane"}
    if actor_role is not None and actor_role not in allowed_roles:
        raise ControlPlaneError(f"actor role {actor_role!r} is not an allowed role")
    if target in PROTECTED_REVIEW_STATES and actor_role is None:
        raise ControlPlaneError(f"actor role is required for protected transition into {target}")
    if actor_role == "writer" and target in WRITER_SELF_CERTIFY_FORBIDDEN:
        raise ControlPlaneError(
            f"writer cannot self-certify transition into {target}"
        )
    if target in {"SOURCE_REVIEW", "ADVERSARIAL_RUNTIME", "SECURITY_DOMAIN_REVIEW", "CI_VALIDATION"} and actor_role not in {"verifier", "control_plane"}:
        raise ControlPlaneError(f"{target} requires verifier or control_plane authority")
    if target in {"REALITY_GATE", "MERGE_READY", "POST_MERGE_VERIFY", "COMPLETE"} and actor_role not in {"gatekeeper", "control_plane"}:
        raise ControlPlaneError(f"{target} requires gatekeeper or control_plane authority")


def _require_object(value: Any, label: str) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise ControlPlaneError(f"{label} must be an object")
    return value


def _require_string(value: Any, label: str, *, allow_empty: bool = False) -> str:
    if not isinstance(value, str):
        raise ControlPlaneError(f"{label} must be a string")
    if not allow_empty and not value.strip():
        raise ControlPlaneError(f"{label} must be a non-empty string")
    return value


def _require_string_array(value: Any, label: str) -> list[str]:
    if not isinstance(value, list) or not all(isinstance(item, str) for item in value):
        raise ControlPlaneError(f"{label} must be an array of strings")
    return list(value)


def _validate_scope_path(raw: str, label: str) -> None:
    """Require an unambiguous repository-relative scope path."""
    if not isinstance(raw, str) or not raw or raw != raw.strip() or "\\" in raw or "\x00" in raw:
        raise ControlPlaneError(f"{label} contains an unsafe relative path: {raw!r}")
    if (any(ord(char) < 32 or ord(char) == 127 for char in raw)
            or raw.startswith("/") or "//" in raw):
        raise ControlPlaneError(f"{label} contains an unsafe relative path: {raw!r}")
    parts = raw.rstrip("/").split("/")
    if not parts or any(part in {"", ".", ".."} or part != part.strip() for part in parts):
        raise ControlPlaneError(f"{label} contains an unsafe relative path: {raw!r}")


def _require_iso_time(value: Any, label: str) -> str:
    text = _require_string(value, label)
    if not ISO_TIME_RE.match(text):
        raise ControlPlaneError(f"{label} must be an ISO-8601 timestamp")
    datetime.fromisoformat(text.replace("Z", "+00:00"))
    return text


def _require_sha(value: Any, label: str) -> str:
    text = _require_string(value, label)
    if not GIT_SHA_RE.match(text):
        raise ControlPlaneError(f"{label} must be a 40-character lowercase git SHA")
    return text


def _require_enum(value: Any, label: str, allowed: list[str] | set[str]) -> str:
    text = _require_string(value, label)
    if text not in set(allowed):
        raise ControlPlaneError(f"{label} must be one of {sorted(set(allowed))}")
    return text


def _unknown_keys(obj: Mapping[str, Any], allowed: set[str], label: str) -> None:
    extra = sorted(set(obj) - allowed)
    if extra:
        raise ControlPlaneError(f"{label} has unsupported fields: {extra}")


def validate_selected_agents(names: list[str], allowed: set[str] | None = None) -> list[str]:
    allowed = allowed if allowed is not None else load_agent_names()
    seen: set[str] = set()
    for name in names:
        if not AGENT_NAME_RE.match(name):
            raise ControlPlaneError(f"selectedAgents entry {name!r} is not a valid agent name")
        if name not in allowed:
            raise ControlPlaneError(f"selectedAgents entry {name!r} is not declared in the agent manifest")
        if name in seen:
            raise ControlPlaneError(f"selectedAgents contains duplicate {name!r}")
        seen.add(name)
    return names


def validate_selected_skills(names: list[str], allowed: set[str] | None = None) -> list[str]:
    allowed = allowed if allowed is not None else load_skill_names()
    seen: set[str] = set()
    for name in names:
        if not SKILL_NAME_RE.match(name):
            raise ControlPlaneError(f"selectedSkills entry {name!r} is not a valid skill name")
        if name not in allowed:
            raise ControlPlaneError(f"selectedSkills entry {name!r} is not declared in the skill manifest")
        if name in seen:
            raise ControlPlaneError(f"selectedSkills contains duplicate {name!r}")
        seen.add(name)
    return names


def validate_task_manifest(
    manifest: Mapping[str, Any],
    *,
    observed_main: str | None = None,
    observed_head: str | None = None,
    observed_branch: str | None = None,
    observed_worktree: str | None = None,
    post_merge: bool = False,
    agent_names: set[str] | None = None,
    skill_names: set[str] | None = None,
    machine: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    obj = _require_object(manifest, "task manifest")
    states = authoritative_states(machine)
    required_always = {
        "schemaVersion",
        "taskId",
        "taskType",
        "objective",
        "repository",
        "authoritativeMain",
        "branch",
        "worktree",
        "governingRequirements",
        "selectedAgents",
        "selectedSkills",
        "scope",
        "nonGoals",
        "securityBoundaries",
        "migrationReservations",
        "dependencies",
        "requiredTests",
        "requiredEvidence",
        "stopConditions",
        "writerTool",
        "verifierTool",
        "gatekeeper",
        "status",
        "createdAt",
        "updatedAt",
    }
    missing = sorted(required_always - set(obj))
    if missing:
        raise ControlPlaneError(f"task manifest missing required fields: {missing}")
    if "writer" in obj or "verifier" in obj or "state" in obj:
        raise ControlPlaneError("task manifest must use writerTool/verifierTool/status; aliases are forbidden")
    _unknown_keys(
        obj,
        required_always | {"exactHead", "writerElevation", "issueNumber", "approvedCandidate"},
        "task manifest",
    )
    if _require_string(obj["schemaVersion"], "schemaVersion") != SCHEMA_VERSION:
        raise ControlPlaneError(f"schemaVersion must be {SCHEMA_VERSION}")
    task_id = _require_string(obj["taskId"], "taskId")
    if not TASK_ID_RE.match(task_id):
        raise ControlPlaneError("taskId has an invalid format")
    status = _require_enum(obj["status"], "status", states)
    _require_string(obj["taskType"], "taskType")
    _require_string(obj["objective"], "objective")
    _require_string(obj["repository"], "repository")
    authoritative_main = _require_sha(obj["authoritativeMain"], "authoritativeMain")
    _require_string(obj["branch"], "branch")
    _require_string(obj["worktree"], "worktree")
    _require_string_array(obj["governingRequirements"], "governingRequirements")
    selected_agents = validate_selected_agents(
        _require_string_array(obj["selectedAgents"], "selectedAgents"),
        agent_names,
    )
    selected_skills = validate_selected_skills(
        _require_string_array(obj["selectedSkills"], "selectedSkills"),
        skill_names,
    )
    scope = _require_string_array(obj["scope"], "scope")
    for item in scope:
        _validate_scope_path(item, "task manifest.scope")
    _require_string_array(obj["nonGoals"], "nonGoals")
    _require_string_array(obj["securityBoundaries"], "securityBoundaries")
    _require_string_array(obj["migrationReservations"], "migrationReservations")
    _require_string_array(obj["dependencies"], "dependencies")
    _require_string_array(obj["requiredTests"], "requiredTests")
    required_evidence = _require_string_array(obj["requiredEvidence"], "requiredEvidence")
    _require_string_array(obj["stopConditions"], "stopConditions")
    _require_string(obj["writerTool"], "writerTool")
    _require_string(obj["verifierTool"], "verifierTool")
    _require_string(obj["gatekeeper"], "gatekeeper")
    writer_elevation = obj["writerElevation"] if "writerElevation" in obj else None
    assert_legal_tool_roles(
        writer_tool=str(obj["writerTool"]),
        verifier_tool=str(obj["verifierTool"]),
        gatekeeper=str(obj["gatekeeper"]),
        status=status,
        writer_elevation=writer_elevation,
    )
    created_at = _require_iso_time(obj["createdAt"], "createdAt")
    updated_at = _require_iso_time(obj["updatedAt"], "updatedAt")
    if datetime.fromisoformat(updated_at.replace("Z", "+00:00")) < datetime.fromisoformat(
        created_at.replace("Z", "+00:00")
    ):
        raise ControlPlaneError("updatedAt must not precede createdAt")

    exact_head: str | None = None
    if "exactHead" in obj:
        exact_head = _require_sha(obj["exactHead"], "exactHead")
    if "approvedCandidate" in obj:
        _require_sha(obj["approvedCandidate"], "approvedCandidate")
    if str(obj["writerTool"]) == "antigravity":
        elevation = validate_writer_elevation(writer_elevation)
        issue_number = obj.get("issueNumber")
        if not isinstance(issue_number, int) or isinstance(issue_number, bool) or issue_number != elevation["assignedIssue"]:
            raise ControlPlaneError("Antigravity writerElevation assignedIssue must match task issueNumber")
        if not exact_head:
            raise ControlPlaneError("Antigravity exceptional writer requires an exactHead")
        worktree = Path(obj["worktree"])
        if (not worktree.is_absolute() or str(worktree) != str(worktree.resolve(strict=False))
                or any(ord(char) < 32 or ord(char) == 127 for char in str(worktree))):
            raise ControlPlaneError("Antigravity worktree must be an absolute canonical path")
        if worktree.is_symlink():
            raise ControlPlaneError("Antigravity worktree must not be a symlink")
        observed_assignments = (
            ("authoritativeMain", observed_main, authoritative_main),
            ("exactHead", observed_head, exact_head),
            ("branch", observed_branch, obj["branch"]),
            ("worktree", observed_worktree, obj["worktree"]),
        )
        for label, observed, assigned in observed_assignments:
            if post_merge and label in {"authoritativeMain", "branch"}:
                # These describe the historical exceptional assignment; the
                # local Track A checkout cannot authenticate the merge event.
                continue
            if observed is None:
                raise ControlPlaneError(
                    f"Antigravity exceptional writer requires observed {label} before authorization"
                )
            if observed != assigned:
                raise ControlPlaneError(
                    f"Antigravity observed {label} does not match assigned task manifest"
                )
        assignments = (
            ("assignedHead", exact_head),
            ("assignedBranch", obj["branch"]),
            ("assignedWorktree", obj["worktree"]),
            ("allowedFileScope", scope),
        )
        for key, actual in assignments:
            if elevation[key] != actual:
                raise ControlPlaneError(
                    f"Antigravity writerElevation {key} must exactly match task manifest"
                )
    if status in HEAD_REQUIRED_STATES and not exact_head:
        raise ControlPlaneError(
            f"exactHead is required before leaving diagnosis; status={status}"
        )
    if status in FROZEN_SCOPE_STATES and not scope:
        raise ControlPlaneError(
            "scope must be a non-empty allowed write surface before IMPLEMENTATION"
        )
    if observed_main is not None and observed_main != authoritative_main:
        raise ControlPlaneError(
            f"authoritativeMain drift: manifest={authoritative_main} observed={observed_main}"
        )
    if exact_head is not None and observed_head is not None and observed_head != exact_head:
        raise ControlPlaneError(
            f"exactHead drift: manifest={exact_head} observed={observed_head}"
        )
    if not selected_agents and status in HEAD_REQUIRED_STATES:
        raise ControlPlaneError("selectedAgents must be resolved before ROUTING")
    if not selected_skills and status in HEAD_REQUIRED_STATES:
        raise ControlPlaneError("selectedSkills must be resolved before ROUTING")
    if status == "ROUTING" and not scope:
        raise ControlPlaneError("scope must be non-empty before ROUTING")
    if status in VALIDATION_GATE_STATES and not required_evidence:
        raise ControlPlaneError("requiredEvidence must be declared before validation gates")
    return dict(obj)


def assert_write_paths_in_scope(
    files_changed: list[str],
    scope: list[str],
    status: str,
    *,
    repo_root: Path | str | None = None,
) -> None:
    """Reject unsafe or out-of-scope paths after the write surface is frozen."""
    if status not in FROZEN_SCOPE_STATES:
        return
    if not scope:
        raise ControlPlaneError("frozen scope is empty; return through DIAGNOSIS/ROUTING")
    root = Path(repo_root or REPO_ROOT).resolve(strict=True)

    def canonical_relative(raw: str, label: str, *, allow_trailing_slash: bool = False) -> tuple[str, Path]:
        _validate_scope_path(raw, label)
        if not isinstance(raw, str) or not raw or "\\" in raw or "\x00" in raw:
            raise ControlPlaneError(f"{label} contains a malformed path: {raw!r}")
        if allow_trailing_slash and raw.endswith("/"):
            raw = raw[:-1]
        candidate = Path(raw)
        if candidate.is_absolute() or any(part in {"", ".", ".."} for part in raw.split("/")):
            raise ControlPlaneError(f"{label} contains an absolute or traversal path: {raw!r}")
        resolved = (root / candidate).resolve(strict=False)
        try:
            resolved.relative_to(root)
        except ValueError as exc:
            raise ControlPlaneError(f"{label} escapes the assigned worktree: {raw!r}") from exc
        return candidate.as_posix(), resolved

    canonical_scope = [
        (*canonical_relative(item, "scope", allow_trailing_slash=True), item.endswith("/"))
        for item in scope
    ]
    for raw, resolved, _is_dir in canonical_scope:
        lexical = root / raw
        parts = lexical.relative_to(root).parts
        cursor = root
        for part in parts:
            cursor = cursor / part
            if cursor.is_symlink():
                raise ControlPlaneError(f"scope path contains a symlink alias: {raw!r}")
    illegal = []
    for raw in files_changed:
        path, resolved = canonical_relative(raw, "changed paths")
        cursor = root
        for part in Path(raw).parts:
            cursor = cursor / part
            if cursor.is_symlink():
                raise ControlPlaneError(f"changed path contains a symlink alias: {raw!r}")
        in_scope = False
        for scope_path, resolved_scope, is_directory_scope in canonical_scope:
            lexical_match = (
                path.startswith(scope_path.rstrip("/") + "/")
                if is_directory_scope else path == scope_path
            )
            resolved_match = (
                resolved != resolved_scope and resolved.is_relative_to(resolved_scope)
                if is_directory_scope else resolved == resolved_scope
            )
            if lexical_match and resolved_match:
                in_scope = True
                break
        if not in_scope:
            illegal.append(raw)
    if illegal:
        raise ControlPlaneError(
            "write path outside frozen scope; return through DIAGNOSIS/ROUTING to amend scope: "
            + ", ".join(illegal)
        )


def _git_history_changed_paths(root: Path, baseline: str, output_head: str) -> list[str]:
    """Return net and intermediate touched paths using Git's NUL format."""
    paths: set[str] = set()
    try:
        net = subprocess.run(["git", "diff", "--name-only", "-z", baseline, output_head],
                             cwd=root, check=True, capture_output=True).stdout
        paths.update(item.decode("utf-8", errors="strict") for item in net.split(b"\0") if item)
        commits = subprocess.run(
            ["git", "rev-list", "--reverse", f"{baseline}..{output_head}"],
            cwd=root, check=True, capture_output=True, text=True,
        ).stdout.splitlines()
        for commit in commits:
            parents = subprocess.run(["git", "show", "-s", "--format=%P", commit],
                                     cwd=root, check=True, capture_output=True, text=True).stdout.split()
            comparisons = [(parent, commit) for parent in parents] or [("--root", commit)]
            for parent, child in comparisons:
                args = ["git", "diff-tree", "--no-commit-id", "--name-status", "-r", "-M", "-z"]
                if parent == "--root":
                    args.extend(["--root", child])
                else:
                    args.extend([parent, child])
                raw = subprocess.run(
                    args, cwd=root, check=True, capture_output=True,
                ).stdout
                fields = raw.split(b"\0")
                index = 0
                while index < len(fields) and fields[index]:
                    status = fields[index].decode("ascii", errors="strict")
                    index += 1
                    count = 2 if status.startswith(("R", "C")) else 1
                    if index + count > len(fields):
                        raise ControlPlaneError("Git returned malformed NUL-delimited name-status data")
                    paths.update(path.decode("utf-8", errors="strict") for path in fields[index:index + count])
                    index += count
        return sorted(paths)
    except UnicodeDecodeError as exc:
        raise ControlPlaneError("Git changed paths are not valid UTF-8") from exc
    except (OSError, subprocess.CalledProcessError) as exc:
        raise ControlPlaneError("cannot establish actual Git changes for handoff acceptance") from exc


def _git_changed_paths(
    repo_root: Path, input_head: str, output_head: str, task_baseline: str | None = None,
    authoritative_main: str | None = None, *, landed_main: bool = False,
) -> list[str]:
    """Read the authorized task diff; handoff heads are claims, not its baseline."""
    root = repo_root.resolve(strict=True)
    try:
        head = subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=root, check=True, capture_output=True, text=True
        ).stdout.strip()
        for sha in (input_head, output_head, task_baseline, authoritative_main):
            if sha is None:
                continue
            subprocess.run(
                ["git", "cat-file", "-e", f"{sha}^{{commit}}"],
                cwd=root, check=True, capture_output=True,
            )
        if output_head != head:
            raise ControlPlaneError("handoff outputHead must equal the checked-out candidate HEAD")
        input_ancestor = subprocess.run(
            ["git", "merge-base", "--is-ancestor", input_head, output_head],
            cwd=root, capture_output=True,
        )
        if input_ancestor.returncode and not landed_main:
            raise ControlPlaneError("handoff inputHead must be an ancestor of outputHead")
        baseline = task_baseline or input_head
        baseline_ancestor = subprocess.run(
            ["git", "merge-base", "--is-ancestor", baseline, output_head],
            cwd=root, capture_output=True,
        )
        if baseline_ancestor.returncode:
            raise ControlPlaneError("candidate output does not descend from the immutable task baseline")
        if authoritative_main is not None:
            main_ref = subprocess.run(
                ["git", "rev-parse", "--verify", "refs/remotes/origin/main^{commit}"],
                cwd=root, capture_output=True, text=True,
            )
            expected_main = output_head if landed_main else authoritative_main
            if main_ref.returncode or main_ref.stdout.strip() != expected_main:
                raise ControlPlaneError("task baseline or landed output does not match trusted origin/main")
            main_ancestor = subprocess.run(
                ["git", "merge-base", "--is-ancestor", authoritative_main, baseline],
                cwd=root, capture_output=True,
            )
            if main_ancestor.returncode:
                raise ControlPlaneError("immutable task baseline does not descend from authoritativeMain")
    except (OSError, subprocess.CalledProcessError) as exc:
        raise ControlPlaneError("cannot establish actual Git changes for handoff acceptance") from exc
    # A reverted out-of-scope edit remains a write in the task history.
    return _git_history_changed_paths(root, baseline, output_head)


def _validate_post_merge_provenance(root: Path, manifest: Mapping[str, Any], landed: str) -> None:
    """Validate local Git shape against an explicitly supplied approved candidate.

    This is a correctness check over caller-supplied metadata, not authentication.
    Track B must provide the trusted approval and merge-event source.
    """
    candidate = manifest.get("approvedCandidate")
    if not isinstance(candidate, str) or not GIT_SHA_RE.fullmatch(candidate):
        raise ControlPlaneError("post-merge verification requires approvedCandidate provenance")
    try:
        baseline = manifest.get("exactHead")
        if not isinstance(baseline, str) or not GIT_SHA_RE.fullmatch(baseline) or candidate == baseline:
            raise ControlPlaneError("approvedCandidate must be a genuine commit distinct from exactHead")
        for ancestor in (baseline, candidate):
            subprocess.run(["git", "cat-file", "-e", f"{ancestor}^{{commit}}"], cwd=root, check=True, capture_output=True)
        descends = subprocess.run(["git", "merge-base", "--is-ancestor", baseline, candidate], cwd=root, capture_output=True)
        if descends.returncode:
            raise ControlPlaneError("approvedCandidate does not descend from immutable exactHead")
        main_ref = subprocess.run(
            ["git", "rev-parse", "--verify", "refs/remotes/origin/main^{commit}"],
            cwd=root, check=True, capture_output=True, text=True,
        ).stdout.strip()
        if main_ref != landed:
            raise ControlPlaneError("post-merge landed commit does not match current trusted main observation")
        # The immutable baseline and authority snapshot must precede the
        # approved candidate. The current main tip may have advanced, so locate
        # the original landing on its first-parent history rather than treating
        # the latest tip as the landing event.
        authority = manifest.get("authoritativeMain")
        if authority is not None and subprocess.run(["git", "merge-base", "--is-ancestor", authority, baseline], cwd=root, capture_output=True).returncode:
            raise ControlPlaneError("authoritativeMain does not precede immutable exactHead")
        first_parent = subprocess.run(
            ["git", "rev-list", "--first-parent", landed], cwd=root,
            check=True, capture_output=True, text=True,
        ).stdout.splitlines()
        # The first introduction is authoritative. A later exact-parent merge
        # cannot erase an earlier unauthorized descendant or tampered landing.
        first_parent.reverse()

        def validate_later_merges(landing_commit: str) -> None:
            """Allow later clean main merges, but reject custom tree edits in them."""
            landing_index = first_parent.index(landing_commit)
            for later_commit in first_parent[landing_index + 1:]:
                later_parents = subprocess.run(
                    ["git", "show", "-s", "--format=%P", later_commit], cwd=root,
                    check=True, capture_output=True, text=True,
                ).stdout.strip().split()
                if len(later_parents) != 2:
                    continue
                if (later_parents[1] != candidate and subprocess.run(
                    ["git", "merge-base", "--is-ancestor", candidate, later_parents[1]],
                    cwd=root, capture_output=True,
                ).returncode == 0):
                    raise ControlPlaneError(
                        "later first-parent merge introduces an unauthorized candidate descendant"
                    )
                expected = subprocess.run(
                    ["git", "merge-tree", "--write-tree", later_parents[0], later_parents[1]],
                    cwd=root, capture_output=True, text=True,
                )
                landed_tree = subprocess.run(
                    ["git", "rev-parse", f"{later_commit}^{{tree}}"], cwd=root,
                    check=True, capture_output=True, text=True,
                ).stdout.strip()
                if (expected.returncode != 0 or not expected.stdout.splitlines()
                        or expected.stdout.splitlines()[0] != landed_tree):
                    raise ControlPlaneError("later first-parent merge contains unapproved edits")

        squash_matches: list[tuple[str, str]] = []
        for commit in first_parent:
            parents = subprocess.run(
                ["git", "show", "-s", "--format=%P", commit], cwd=root,
                check=True, capture_output=True, text=True,
            ).stdout.strip().split()
            if commit == candidate:
                validate_later_merges(commit)
                return  # fast-forward; later mainline advancement is allowed
            if len(parents) == 2:
                candidate_exact_parent = parents[1] == candidate
                candidate_in_second = subprocess.run(
                    ["git", "merge-base", "--is-ancestor", candidate, parents[1]],
                    cwd=root, capture_output=True,
                ).returncode == 0
                candidate_in_first = subprocess.run(
                    ["git", "merge-base", "--is-ancestor", candidate, parents[0]],
                    cwd=root, capture_output=True,
                ).returncode == 0
                if candidate_in_first:
                    # The candidate was introduced earlier on this first-parent path.
                    continue
                if candidate_in_second:
                    if not candidate_exact_parent:
                        raise ControlPlaneError(
                            "earliest candidate introduction is an unauthorized descendant merge"
                        )
                    if squash_matches:
                        # A squash already introduced the tree; this later
                        # exact-parent merge cannot resolve its ambiguity.
                        continue
                    if subprocess.run(
                        ["git", "merge-base", "--is-ancestor", baseline, parents[0]],
                        cwd=root, capture_output=True,
                    ).returncode:
                        raise ControlPlaneError(
                            "original landing first parent does not descend from immutable exactHead"
                        )
                    landing_tree = subprocess.run(
                        ["git", "rev-parse", f"{commit}^{{tree}}"], cwd=root,
                        check=True, capture_output=True, text=True,
                    ).stdout.strip()
                    parent0_tree = subprocess.run(
                        ["git", "rev-parse", f"{parents[0]}^{{tree}}"], cwd=root,
                        check=True, capture_output=True, text=True,
                    ).stdout.strip()
                    if parent0_tree == landing_tree:
                        raise ControlPlaneError(
                            "decoy merge does not introduce approved candidate changes"
                        )
                    merged = subprocess.run(
                        ["git", "merge-tree", "--write-tree", parents[0], candidate],
                        cwd=root, capture_output=True, text=True,
                    )
                    if merged.returncode == 0 and merged.stdout.splitlines()[0] == landing_tree:
                        validate_later_merges(commit)
                        return
                    raise ControlPlaneError("original landing contains unapproved merge edits")
                continue
            if len(parents) != 1:
                continue
            parent = parents[0]
            if subprocess.run(
                ["git", "merge-base", "--is-ancestor", baseline, parent],
                cwd=root, capture_output=True,
            ).returncode:
                continue
            if subprocess.run(
                ["git", "merge-base", "--is-ancestor", candidate, parent],
                cwd=root, capture_output=True,
            ).returncode == 0:
                continue
            parent_tree = subprocess.run(
                ["git", "rev-parse", f"{parent}^{{tree}}"], cwd=root,
                check=True, capture_output=True, text=True,
            ).stdout.strip()
            commit_tree = subprocess.run(
                ["git", "rev-parse", f"{commit}^{{tree}}"], cwd=root,
                check=True, capture_output=True, text=True,
            ).stdout.strip()
            if parent_tree == commit_tree:  # exclude --allow-empty decoys
                continue
            expected_merge = subprocess.run(
                ["git", "merge-tree", "--write-tree", parent, candidate], cwd=root,
                capture_output=True, text=True,
            )
            if (expected_merge.returncode == 0 and expected_merge.stdout.splitlines()
                    and expected_merge.stdout.splitlines()[0] == commit_tree):
                squash_matches.append((commit, parent))
        if len(squash_matches) == 1:
            validate_later_merges(squash_matches[0][0])
            return

    except ControlPlaneError:
        raise
    except (OSError, subprocess.CalledProcessError) as exc:
        raise ControlPlaneError("cannot establish post-merge Git provenance") from exc
    raise ControlPlaneError("landed commit does not correspond to approved candidate")


def _has_trusted_gate_history(_root: Path, _manifest: Mapping[str, Any]) -> bool:
    """No trusted historical gate source is wired in Track A; fail closed."""
    return False


def _validate_claim(claim: Any, index: int) -> dict[str, Any]:
    obj = _require_object(claim, f"claims[{index}]")
    _unknown_keys(obj, {"claimType", "statement", "evidencePointer"}, f"claims[{index}]")
    claim_type = _require_enum(obj.get("claimType"), f"claims[{index}].claimType", CLAIM_TYPES)
    statement = _require_string(obj.get("statement"), f"claims[{index}].statement")
    pointer = obj.get("evidencePointer")
    if claim_type in EVIDENCE_REQUIRED_CLAIM_TYPES:
        if not isinstance(pointer, str) or not pointer.strip():
            raise ControlPlaneError(
                f"claims[{index}] {claim_type} requires evidencePointer"
            )
    elif pointer is not None and pointer != "":
        _require_string(pointer, f"claims[{index}].evidencePointer")
    if claim_type == "INFERENCE" and (not isinstance(pointer, str) or not pointer.strip()):
        raise ControlPlaneError(
            f"claims[{index}] INFERENCE must cite supporting evidence where applicable"
        )
    return {
        "claimType": claim_type,
        "statement": statement,
        "evidencePointer": pointer if isinstance(pointer, str) else None,
    }


def claims_satisfy_required_evidence(
    claims: list[Mapping[str, Any]],
    required_evidence: list[str],
) -> None:
    if not required_evidence:
        return
    qualifying = [
        claim
        for claim in claims
        if claim.get("claimType") in EVIDENCE_REQUIRED_CLAIM_TYPES
        and isinstance(claim.get("evidencePointer"), str)
        and claim.get("evidencePointer", "").strip()
    ]
    unverified = [claim for claim in claims if claim.get("claimType") == UNVERIFIED]
    if unverified and not qualifying:
        raise ControlPlaneError("UNVERIFIED claims cannot satisfy a required evidence gate")
    covered = {claim.get("evidencePointer") for claim in qualifying}
    missing = [item for item in required_evidence if item not in covered]
    if missing:
        if unverified:
            raise ControlPlaneError(
                "UNVERIFIED claims cannot satisfy a required evidence gate"
            )
        raise ControlPlaneError(f"required evidence is not covered by qualifying claims: {missing}")


def validate_handoff(
    handoff: Mapping[str, Any],
    *,
    required_evidence: list[str] | None = None,
    actor_role: str | None = None,
    previous_state: str | None = None,
    machine: Mapping[str, Any] | None = None,
    task_manifest: Mapping[str, Any] | None = None,
    repo_root: Path | str | None = None,
) -> dict[str, Any]:
    """Validate a handoff contract against available evidence and Git state.

    Actor and tool-family fields are caller-supplied claims. This function is
    a structural validator: it does not authenticate an actor, dispatch a
    writer, persist a gate transition, merge, or grant acceptance authority.
    """
    obj = _require_object(handoff, "handoff")
    states = authoritative_states(machine)
    required = {
        "schemaVersion",
        "taskId",
        "phase",
        "inputHead",
        "outputHead",
        "filesChanged",
        "requirementsAddressed",
        "testsExecuted",
        "testResults",
        "runtimeEvidence",
        "securityEvidence",
        "knownFailures",
        "unresolvedRisks",
        "claims",
        "nextState",
        "nextOwner",
        "timestamp",
    }
    missing = sorted(required - set(obj))
    if missing:
        raise ControlPlaneError(f"handoff missing required fields: {missing}")
    _unknown_keys(obj, required, "handoff")
    if _require_string(obj["schemaVersion"], "schemaVersion") != SCHEMA_VERSION:
        raise ControlPlaneError(f"schemaVersion must be {SCHEMA_VERSION}")
    task_id = _require_string(obj["taskId"], "taskId")
    if not TASK_ID_RE.match(task_id):
        raise ControlPlaneError("taskId has an invalid format")
    phase = _require_enum(obj["phase"], "phase", states)
    next_state = _require_enum(obj["nextState"], "nextState", states)
    _require_sha(obj["inputHead"], "inputHead")
    _require_sha(obj["outputHead"], "outputHead")
    _require_string_array(obj["filesChanged"], "filesChanged")
    source_state = previous_state or phase
    if previous_state is not None and previous_state != phase:
        raise ControlPlaneError("handoff phase does not match asserted previous_state")
    if (source_state == "BLOCKED"
            and next_state not in {
                "INTAKE", "REBASELINE", "REQUIREMENTS", "IMPLEMENTATION",
                "DIAGNOSIS", "ROUTING", "REJECTED",
            }
            and not _has_trusted_gate_history(Path(repo_root or REPO_ROOT), task_manifest or {})):
        raise ControlPlaneError("blocked recovery lacks trusted historical gate completion")
    if source_state == "BLOCKED" and next_state in HEAD_REQUIRED_STATES:
        recovery_manifest = _require_object(task_manifest, "task manifest") if task_manifest is not None else {}
        if not recovery_manifest.get("selectedAgents") or not recovery_manifest.get("selectedSkills"):
            raise ControlPlaneError("blocked recovery requires selectedAgents and selectedSkills")
    # Exception transitions must remain available for diagnosis and blocking.
    # Any successful entry into or movement within a frozen/downstream state
    # requires the same evidence regardless of a caller-supplied prior state.
    validate_frozen_candidate = next_state not in EXCEPTION_STATES and (
        source_state in FROZEN_SCOPE_STATES or next_state in FROZEN_SCOPE_STATES
    )
    if validate_frozen_candidate:
        if task_manifest is None:
            raise ControlPlaneError("handoff acceptance requires the task manifest for frozen-scope validation")
        manifest = _require_object(task_manifest, "task manifest")
        scope = _require_string_array(manifest.get("scope"), "task manifest.scope")
        task_baseline = _require_sha(manifest.get("exactHead"), "task manifest.exactHead")
        authoritative_main = _require_sha(
            manifest.get("authoritativeMain"), "task manifest.authoritativeMain"
        )
        root = Path(repo_root or REPO_ROOT)
        assigned_worktree = _require_string(manifest.get("worktree"), "task manifest.worktree")
        try:
            canonical_root = root.resolve(strict=True)
            canonical_assigned = Path(assigned_worktree).resolve(strict=True)
        except OSError as exc:
            raise ControlPlaneError("assigned handoff worktree cannot be resolved") from exc
        if not root.is_absolute() or str(root) != str(canonical_root):
            raise ControlPlaneError("handoff worktree path must not be a symlinked or relative alias")
        if not Path(assigned_worktree).is_absolute() or assigned_worktree != str(canonical_assigned):
            raise ControlPlaneError("task manifest worktree must be an absolute canonical real path")
        if canonical_root != canonical_assigned:
            raise ControlPlaneError("handoff checkout does not match the assigned canonical worktree")
        if next_state in {"POST_MERGE_VERIFY", "COMPLETE"}:
            _validate_post_merge_provenance(root, manifest, obj["outputHead"])
            if next_state == "POST_MERGE_VERIFY" and obj["inputHead"] != manifest.get("approvedCandidate"):
                raise ControlPlaneError("post-merge inputHead must identify the approved candidate")
            if next_state == "COMPLETE" and obj["inputHead"] != obj["outputHead"]:
                raise ControlPlaneError("COMPLETE must revalidate the unchanged landed main commit")
        dirty = subprocess.run(
            ["git", "status", "--porcelain", "--untracked-files=all"],
            cwd=root, capture_output=True, text=True,
        )
        if dirty.returncode or dirty.stdout.strip():
            raise ControlPlaneError("handoff worktree must be clean")
        post_merge = next_state in {"POST_MERGE_VERIFY", "COMPLETE"}
        if post_merge:
            # Scope belongs to the approved task range. Later mainline commits
            # are provenance context and must not be mistaken for task writes.
            actual = _git_history_changed_paths(root, task_baseline, manifest["approvedCandidate"])
            authorized_range = _git_history_changed_paths(
                root, authoritative_main, manifest["approvedCandidate"]
            )
            reported_actual = _git_history_changed_paths(root, authoritative_main, obj["outputHead"])
        else:
            actual = _git_changed_paths(
                root, obj["inputHead"], obj["outputHead"], task_baseline, authoritative_main,
            )
            reported_actual = actual
        complete_task_changes = authorized_range if post_merge else _git_changed_paths(
            root, obj["inputHead"], obj["outputHead"], authoritative_main, authoritative_main,
        )
        assert_write_paths_in_scope(actual, scope, next_state, repo_root=root)
        if sorted(reported_actual) != sorted(obj["filesChanged"]):
            raise ControlPlaneError("handoff filesChanged does not match actual Git changes")
        assert_write_paths_in_scope(complete_task_changes, scope, next_state, repo_root=root)
        audit_only = str(manifest.get("taskType", "")).lower() in {"audit", "evidence", "audit/evidence"}
        if audit_only and complete_task_changes:
            raise ControlPlaneError("audit/evidence-only task cannot contain source changes")
        if next_state in VALIDATION_GATE_STATES and next_state not in {"POST_MERGE_VERIFY", "COMPLETE"} and not complete_task_changes:
            if not audit_only or not manifest.get("requiredEvidence"):
                raise ControlPlaneError("validation gate cannot accept an empty implementation")
    _require_string_array(obj["requirementsAddressed"], "requirementsAddressed")
    _require_string_array(obj["testsExecuted"], "testsExecuted")
    claims_raw = obj["claims"]
    if not isinstance(claims_raw, list):
        raise ControlPlaneError("claims must be an array")
    test_results = obj["testResults"]
    if not isinstance(test_results, list):
        raise ControlPlaneError("testResults must be an array")
    normalized_results: dict[str, str] = {}
    for index, result in enumerate(test_results):
        item = _require_object(result, f"testResults[{index}]")
        _unknown_keys(item, {"name", "status"}, f"testResults[{index}]")
        name = _require_string(item.get("name"), f"testResults[{index}].name")
        if name in normalized_results:
            raise ControlPlaneError(f"duplicate test result name: {name}")
        normalized_results[name] = _require_enum(
            item.get("status"), f"testResults[{index}].status", {"PASS", "FAIL", "SKIP", "ERROR"}
        )
    if next_state in VALIDATION_GATE_STATES:
        if task_manifest is None:
            raise ControlPlaneError(f"entry into {next_state} requires the task manifest")
        required_tests = _require_string_array(
            _require_object(task_manifest, "task manifest").get("requiredTests"),
            "task manifest.requiredTests",
        )
        if not claims_raw:
            raise ControlPlaneError("validation gates require at least one evidence claim")
        manifest_evidence = _require_string_array(
            _require_object(task_manifest, "task manifest").get("requiredEvidence"),
            "task manifest.requiredEvidence",
        )
        if not manifest_evidence:
            raise ControlPlaneError("validation gate requires non-empty task manifest.requiredEvidence")
        failures = [name for name, status in normalized_results.items() if status in {"FAIL", "ERROR"}]
        if failures:
            raise ControlPlaneError(f"reported tests contain failure or error: {failures}; required test did not PASS")
        executed = set(_require_string_array(obj["testsExecuted"], "testsExecuted"))
        for test_name in required_tests:
            status = normalized_results.get(test_name)
            if test_name not in executed or status is None:
                raise ControlPlaneError(f"required test is missing from reported results: {test_name}")
            if status != "PASS":
                raise ControlPlaneError(f"required test did not PASS: {test_name} ({status})")
    _require_string_array(obj["runtimeEvidence"], "runtimeEvidence")
    _require_string_array(obj["securityEvidence"], "securityEvidence")
    _require_string_array(obj["knownFailures"], "knownFailures")
    _require_string_array(obj["unresolvedRisks"], "unresolvedRisks")
    if any(not value.strip() for value in obj["knownFailures"] + obj["unresolvedRisks"]):
        raise ControlPlaneError("knownFailures and unresolvedRisks entries must not be blank")
    claims = [_validate_claim(claim, index) for index, claim in enumerate(claims_raw)]
    _require_string(obj["nextOwner"], "nextOwner")
    _require_iso_time(obj["timestamp"], "timestamp")
    if task_manifest is not None:
        observed_main = None
        observed_head = None
        observed_branch = None
        observed_worktree = None
        if repo_root is not None:
            root = Path(repo_root).resolve(strict=True)
            current_head = subprocess.run(["git", "rev-parse", "HEAD"], cwd=root, check=True, capture_output=True, text=True).stdout.strip()
            if task_manifest and task_manifest.get("writerTool") == "antigravity":
                observed_head = str(task_manifest.get("exactHead", ""))
                try:
                    subprocess.run(["git", "cat-file", "-e", f"{observed_head}^{{commit}}"], cwd=root, check=True, capture_output=True)
                except (OSError, subprocess.CalledProcessError) as exc:
                    raise ControlPlaneError("Antigravity assigned exactHead is not a valid Git commit") from exc
                ancestry = subprocess.run(["git", "merge-base", "--is-ancestor", observed_head, current_head], cwd=root, capture_output=True)
                if ancestry.returncode:
                    raise ControlPlaneError("Antigravity assigned exactHead is not an ancestor of checked-out HEAD")
            observed_main = subprocess.run(["git", "rev-parse", "--verify", "refs/remotes/origin/main^{commit}"], cwd=root, check=True, capture_output=True, text=True).stdout.strip()
            if next_state in {"POST_MERGE_VERIFY", "COMPLETE"}:
                # Historical assignment fields are checked against elevation,
                # while landed main is independently checked by provenance.
                observed_main = None
            observed_branch = subprocess.run(["git", "branch", "--show-current"], cwd=root, check=True, capture_output=True, text=True).stdout.strip()
            if next_state in {"POST_MERGE_VERIFY", "COMPLETE"}:
                # The assigned implementation branch is historical after landing;
                # HEAD/origin/main provenance is checked against the landed commit.
                observed_branch = None
            observed_worktree = str(root)
        manifest = validate_task_manifest(
            task_manifest, observed_main=observed_main, observed_head=observed_head,
            observed_branch=observed_branch, observed_worktree=observed_worktree,
            post_merge=next_state in {"POST_MERGE_VERIFY", "COMPLETE"}, machine=machine,
        )
        if manifest["taskId"] != task_id:
            raise ControlPlaneError("handoff taskId does not match task manifest taskId")
        if manifest["status"] != source_state:
            raise ControlPlaneError("task manifest status does not match handoff source state")
        if (
            repo_root is not None
            and next_state not in {"POST_MERGE_VERIFY", "COMPLETE"}
            and manifest["branch"] != observed_branch
        ):
            raise ControlPlaneError("task manifest branch does not match the checked-out candidate branch")
    else:
        raise ControlPlaneError("transition requires a complete task manifest")
    assert_legal_transition(source_state, next_state, actor_role=actor_role, machine=machine)
    expected_owner = (
        "verifierTool" if next_state in {"LOCAL_VALIDATION", "SOURCE_REVIEW", "ADVERSARIAL_RUNTIME", "SECURITY_DOMAIN_REVIEW", "CI_VALIDATION"}
        else "gatekeeper" if next_state in {"REALITY_GATE", "MERGE_READY", "POST_MERGE_VERIFY", "COMPLETE"}
        else "writerTool" if next_state == "IMPLEMENTATION"
        else None
    )
    if expected_owner and obj["nextOwner"] != expected_owner:
        raise ControlPlaneError(f"nextOwner for {next_state} must be {expected_owner}")
    if next_state in EXCEPTION_STATES:
        failures = obj.get("knownFailures", [])
        risks = obj.get("unresolvedRisks", [])
        if not failures and not risks:
            raise ControlPlaneError(f"{next_state} transition requires blocker or rejection evidence")
        if not any(claim.get("claimType") in EVIDENCE_REQUIRED_CLAIM_TYPES and claim.get("evidencePointer") for claim in claims):
            raise ControlPlaneError(f"{next_state} transition requires a pointer-backed blocker evidence claim")
    if source_state == "BLOCKED" and next_state not in {"BLOCKED", "REJECTED"}:
        if not any(claim.get("claimType") in EVIDENCE_REQUIRED_CLAIM_TYPES and claim.get("evidencePointer") for claim in claims):
            raise ControlPlaneError("BLOCKED recovery requires pointer-backed recovery evidence")
    manifest_required_evidence = []
    if task_manifest is not None:
        task_object = _require_object(task_manifest, "task manifest")
        if "requiredEvidence" in task_object:
            manifest_required_evidence = _require_string_array(
                task_object["requiredEvidence"], "task manifest.requiredEvidence"
            )
        elif next_state in VALIDATION_GATE_STATES:
            raise ControlPlaneError("validation gate requires task manifest.requiredEvidence")
    effective_required_evidence = list(manifest_required_evidence)
    if required_evidence is not None:
        supplied = _require_string_array(required_evidence, "required_evidence")
        effective_required_evidence = list(dict.fromkeys(effective_required_evidence + supplied))
    if next_state in VALIDATION_GATE_STATES:
        claims_satisfy_required_evidence(claims, effective_required_evidence)
    unverified_only = claims and all(claim["claimType"] == UNVERIFIED for claim in claims)
    if unverified_only and next_state in VALIDATION_GATE_STATES:
        raise ControlPlaneError("handoffs cannot silently promote UNVERIFIED claims")
    return dict(obj)


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()
