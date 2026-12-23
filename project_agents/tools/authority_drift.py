"""PACK-2 authority-drift checks for the Platform agent and skill pack.

[claude-cli-authored][POC] POC / NOT_CERTIFIED.

These checks keep the pack from (re)acquiring wording or registry data that
gives a tool merge, certification, approval or gatekeeper authority, and keep
the generated trees an exact projection of canonical source plus the versioned
POC authority overlay. They are additive: nothing here weakens an existing
agent_pack / control_plane check, and nothing here edits AGENTS.md or any
Mother Reference file.

Checks (all return a list of error strings; empty means pass):
  1. check_grant_wording       no clause in a canonical prose file grants a named
                               tool merge/certification/gatekeeper/control-plane
                               authority unless that exact clause is allow-listed
                               (Rules quotes, AGENTS.md mirrors). Stale allow-list
                               entries also fail.
  2. check_prose_tool_names     every tool named in canonical prose maps to an
                               entry in tool_authority.json (or a recorded
                               exception).
  3. check_rules_consistency    POC_20 SHA-256, the overlay, the four PACK-1
                               override lines and the POC-scope registry entries
                               agree.
  4. check_generated_trees      the generated sub-trees equal a fresh sync into
                               an empty temporary copy (directory digest).
  R. check_poc_scope_registry   every tool with status authorized_poc_scope or
                               stood_down holds
                               no may* flag, no authority role and no
                               legalCombinations membership.
"""

from __future__ import annotations

import hashlib
import io
import json
import re
import shutil
import tempfile
from contextlib import redirect_stderr
from pathlib import Path
from typing import Any, Iterable, Iterator

OVERLAY_REL = "project_agents/POC_AUTHORITY_OVERLAY.md"
RULES_REL = "project_documentation/poc/POC_20_Operating_Rules.md"
ALLOWLIST_REL = "project_agents/authority_drift_allowlist.json"
OVERRIDE_DOCS = (
    "START_HERE.md",
    "TOOL_COMPATIBILITY.md",
    "CHATGPT_AGENT_ROUTER.md",
    "USAGE_PLAYBOOK.md",
)
OVERRIDE_LINE = (
    "POC override: for POC work (issue #391) the rules in "
    "project_documentation/poc/POC_20_Operating_Rules.md apply; where this file names "
    "ChatGPT as control plane, CTO, orchestrator or certifier, read it as in that file, "
    "section 1."
)
POC_SCOPE_STATUS = "authorized_poc_scope"
STOOD_DOWN_STATUS = "stood_down"
NO_AUTHORITY_STATUSES = frozenset({POC_SCOPE_STATUS, STOOD_DOWN_STATUS})
POC_SCOPE_TOOL_IDS = ("claude-poc-lead", "claude-cli-poc-builder")
AUTHORITY_ROLES = frozenset(
    {"writer", "verifier", "gatekeeper", "certification", "certification_gate", "control_plane"}
)
REQUIRED_FALSE_FLAGS = ("mayWriteProductCode", "mayVerify", "mayMerge", "mayCertify")
GENERATED_ROOTS = (".agents", ".codex", ".cursor", "skills")
# Sub-trees written only by sync_agent_pack. Other files under the generated
# roots (for example .agents/rules, .cursor/environment.json) are not generated.
GENERATED_SUBTREES = (".agents/agents", ".agents/skills", ".codex/agents", ".cursor/agents", "skills")

# Check 1 vocabulary. A clause is flagged when it names a tool, uses a grant
# phrase, and carries no negation. Matching is per clause so that a negation in
# a neighbouring sentence cannot hide a grant.
TOOL_RE = re.compile(
    r"\b(ChatGPT|Cursor|Codex|Antigravity|Copilot|Claude|Duet|Dot|"
    r"chatgpt-github|cursor-cli|cursor-cloud|codex|antigravity|github-copilot)\b"
)
GRANT_RE = re.compile(
    r"(?i)\b(control[ -]plane|gatekeep\w*|merge authority|"
    r"final (technical )?(certification|authority|gate|acceptance)|certification authority|"
    r"cto\b|orchestrator|(may|can|shall) (merge|certify|gatekeep|approve)|"
    r"retains? [^.;|]{0,40}(certification|merge)|certifies\b|technical authority|"
    r"elevation is authorized by)"
)
NEGATION_RE = re.compile(
    r"(?i)\b(not|never|cannot|no|must not|prohibit\w*|forbid\w*|neither|nor|without|unless)\b|n't\b"
)
UNIT_START_RE = re.compile(r"^([-*|#>]|\d+\.)")
CLAUSE_SPLIT_RE = re.compile(r"(?<=[.;])\s+")

# Check 2 vocabulary: prose name -> registry ids (any one must exist).
PROSE_TOOL_NAMES: dict[str, tuple[str, ...]] = {
    "ChatGPT": ("chatgpt-github",),
    "Cursor Cloud": ("cursor-cloud",),
    "Cursor": ("cursor-cli",),
    "Codex": ("codex",),
    "Antigravity": ("antigravity",),
    "Copilot": ("github-copilot",),
    "Claude": POC_SCOPE_TOOL_IDS,
    "Duet": ("duet",),
    "Dot": ("dot",),
}
# Names that may appear in prose without a tools{} entry, with the recorded reason.
UNREGISTERED_NAME_EXCEPTIONS: dict[str, str] = {
    "Dot": (
        "TOOL_COMPATIBILITY.md:35 and tool_authority.json rules[] name Dot as restricted "
        "without a tools{} entry; QUESTION FOR LEAD #391 7983149733 default B"
    ),
}


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def load_overlay(repo: Path) -> str | None:
    """Return the overlay text (stripped), or None when the pack carries none.

    Fixture mini-repos used by unit tests carry no overlay; they then render
    exactly as before PACK-2.
    """
    path = repo / OVERLAY_REL
    if not path.is_file() or path.is_symlink():
        return None
    text = path.read_text(encoding="utf-8").strip()
    return text or None


def overlay_block(repo: Path) -> str:
    overlay = load_overlay(repo)
    return f"{overlay}\n\n" if overlay else ""


def prose_files(repo: Path) -> list[Path]:
    pa = repo / "project_agents"
    if not pa.is_dir():
        return []
    out = []
    for path in sorted(pa.rglob("*")):
        if not path.is_file() or path.is_symlink():
            continue
        if path.suffix == ".md" or (path.suffix == ".json" and "skills" in path.relative_to(pa).parts):
            out.append(path)
    return out


def _units(text: str) -> Iterator[tuple[int, str]]:
    """Yield (first line number, joined text) for each paragraph/bullet/row unit."""
    current: list[str] = []
    start = 1
    for number, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        begins = (not stripped) or bool(UNIT_START_RE.match(stripped))
        if begins and current:
            yield start, " ".join(current)
            current = []
        if stripped:
            if not current:
                start = number
            current.append(stripped)
    if current:
        yield start, " ".join(current)


def _clauses(unit: str) -> Iterator[str]:
    if unit.startswith("|"):
        cells = [cell.strip() for cell in unit.strip("|").split("|")]
        subject = cells[0] if cells else ""
        for cell in cells[1:]:
            for clause in CLAUSE_SPLIT_RE.split(cell):
                if clause.strip():
                    yield f"{subject} | {clause.strip()}"
        return
    for clause in CLAUSE_SPLIT_RE.split(unit):
        if clause.strip():
            yield clause.strip()


def find_grant_clauses(repo: Path, files: Iterable[Path] | None = None) -> list[dict[str, Any]]:
    found: list[dict[str, Any]] = []
    for path in files if files is not None else prose_files(repo):
        rel = path.relative_to(repo).as_posix()
        for line_no, unit in _units(path.read_text(encoding="utf-8")):
            for clause in _clauses(unit):
                if TOOL_RE.search(clause) and GRANT_RE.search(clause) and not NEGATION_RE.search(clause):
                    found.append(
                        {"path": rel, "line": line_no, "clause_sha256": sha256_text(clause), "text": clause}
                    )
    return found


def load_allowlist(repo: Path) -> list[dict[str, Any]]:
    path = repo / ALLOWLIST_REL
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or data.get("schemaVersion") != 1 or not isinstance(data.get("entries"), list):
        raise ValueError(f"{ALLOWLIST_REL} must be an object with schemaVersion 1 and entries[]")
    return data["entries"]


def check_grant_wording(repo: Path) -> list[str]:
    errors: list[str] = []
    try:
        entries = load_allowlist(repo)
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        return [f"authority drift (1): allow-list unreadable: {exc}"]
    allowed: dict[tuple[str, str], dict[str, Any]] = {}
    for entry in entries:
        path, digest, text, reason = (
            entry.get("path"), entry.get("clause_sha256"), entry.get("text"), entry.get("reason")
        )
        if not all(isinstance(v, str) and v for v in (path, digest, text, reason)):
            errors.append(f"authority drift (1): allow-list entry incomplete: {entry!r}")
            continue
        if sha256_text(text) != digest:
            errors.append(f"authority drift (1): allow-list text/hash mismatch for {path}")
            continue
        if not reason.startswith(("RULES_QUOTE", "AGENTS_MD_MIRROR")):
            errors.append(f"authority drift (1): allow-list reason must cite RULES_QUOTE or AGENTS_MD_MIRROR: {path}")
        allowed[(path, digest)] = entry
    seen: set[tuple[str, str]] = set()
    for hit in find_grant_clauses(repo):
        key = (hit["path"], hit["clause_sha256"])
        if key in allowed:
            seen.add(key)
            continue
        errors.append(
            f"authority drift (1): {hit['path']}:{hit['line']} grants a tool authority "
            f"outside the allow-list: {hit['text'][:160]}"
        )
    for key, entry in allowed.items():
        if key not in seen:
            errors.append(
                f"authority drift (1): stale allow-list entry (clause no longer present): {entry['path']}"
            )
    return errors


def _registry(repo: Path) -> dict[str, Any]:
    return json.loads((repo / "project_agents" / "tool_authority.json").read_text(encoding="utf-8"))


def check_prose_tool_names(repo: Path) -> list[str]:
    errors: list[str] = []
    try:
        tools = _registry(repo)["tools"]
    except (OSError, KeyError, json.JSONDecodeError) as exc:
        return [f"authority drift (2): registry unreadable: {exc}"]
    patterns = {
        name: re.compile(rf"(?<![./\w-]){re.escape(name)}(?![\w-]*/)\b") for name in PROSE_TOOL_NAMES
    }
    named: dict[str, str] = {}
    for path in prose_files(repo):
        text = path.read_text(encoding="utf-8")
        for name, pattern in patterns.items():
            if name not in named and pattern.search(text):
                named[name] = path.relative_to(repo).as_posix()
    for name, first_path in sorted(named.items()):
        ids = PROSE_TOOL_NAMES[name]
        if any(tool_id in tools for tool_id in ids):
            continue
        if name in UNREGISTERED_NAME_EXCEPTIONS:
            continue
        errors.append(
            f"authority drift (2): tool {name!r} is named in {first_path} but has no "
            f"tool_authority.json entry (expected one of {', '.join(ids)})"
        )
    return errors


def check_poc_scope_registry(authority: dict[str, Any]) -> list[str]:
    errors: list[str] = []
    tools = authority.get("tools", {})
    legal = authority.get("legalCombinations", {})
    listed = {
        tool_id
        for value in legal.values()
        if isinstance(value, list)
        for tool_id in value
        if isinstance(tool_id, str)
    }
    for tool_id, tool in sorted(tools.items()):
        if not isinstance(tool, dict) or tool.get("status") not in NO_AUTHORITY_STATUSES:
            continue
        status = tool.get("status")
        for flag in REQUIRED_FALSE_FLAGS:
            if tool.get(flag) is not False:
                errors.append(f"registry (R): {tool_id} is {status} and must set {flag}=false")
        for key, value in tool.items():
            if key.startswith("may") and value is not False:
                errors.append(f"registry (R): {tool_id} is {status} and must not set {key}")
        if tool.get("defaultWriter") is not False:
            errors.append(f"registry (R): {tool_id} is {status} and must set defaultWriter=false")
        bad_roles = sorted(set(tool.get("roles") or []) & AUTHORITY_ROLES)
        if bad_roles:
            errors.append(f"registry (R): {tool_id} is {status} and must not hold roles {bad_roles}")
        if tool_id in listed:
            errors.append(f"registry (R): {tool_id} is {status} and must not appear in legalCombinations")
    return errors


def check_rules_consistency(repo: Path) -> list[str]:
    errors: list[str] = []
    overlay = load_overlay(repo)
    rules = repo / RULES_REL
    if overlay is None:
        return [f"authority drift (3): missing overlay {OVERLAY_REL}"]
    if not rules.is_file() or rules.is_symlink():
        return [f"authority drift (3): missing rules file {RULES_REL}"]
    pinned = re.findall(r"sha256:([0-9a-f]{64})", overlay)
    actual = hashlib.sha256(rules.read_bytes()).hexdigest()
    if len(pinned) != 1:
        errors.append("authority drift (3): overlay must pin exactly one rules sha256")
    elif pinned[0] != actual:
        errors.append(f"authority drift (3): {RULES_REL} sha256 {actual} differs from overlay pin {pinned[0]}")
    if RULES_REL not in overlay:
        errors.append(f"authority drift (3): overlay must cite {RULES_REL}")
    for doc in OVERRIDE_DOCS:
        path = repo / "project_agents" / doc
        first = path.read_text(encoding="utf-8").splitlines()[0] if path.is_file() else None
        if first != OVERRIDE_LINE:
            errors.append(f"authority drift (3): project_agents/{doc} line 1 is not the PACK-1 POC override line")
    if RULES_REL not in OVERRIDE_LINE:
        errors.append("authority drift (3): override line must cite the rules file")
    try:
        authority = _registry(repo)
    except (OSError, json.JSONDecodeError) as exc:
        return errors + [f"authority drift (3): registry unreadable: {exc}"]
    tools = authority.get("tools", {})
    for tool_id in POC_SCOPE_TOOL_IDS:
        tool = tools.get(tool_id)
        if not isinstance(tool, dict):
            errors.append(f"authority drift (3): registry lacks POC-scope entry {tool_id}")
            continue
        if tool.get("status") != POC_SCOPE_STATUS:
            errors.append(f"authority drift (3): {tool_id} status must be {POC_SCOPE_STATUS}")
        if "#391" not in str(tool.get("notes", "")):
            errors.append(f"authority drift (3): {tool_id} notes must cite issue #391")
    errors.extend(check_poc_scope_registry(authority))
    return errors


def overlay_presence_errors(rel: str, text: str, overlay: str | None) -> list[str]:
    """Independent of the renderer: each generated file carries the overlay exactly once."""
    if overlay is None:
        return []
    count = text.count(overlay)
    if count != 1:
        return [f"authority drift (overlay): {rel} must carry the POC authority overlay exactly once (found {count})"]
    return []


def tree_digest(root: Path) -> dict[str, str]:
    digests: dict[str, str] = {}
    if not root.exists():
        return digests
    for path in sorted(root.rglob("*")):
        rel = path.relative_to(root).as_posix()
        if path.is_symlink():
            digests[rel] = "symlink:" + str(path.readlink())
        elif path.is_file():
            digests[rel] = hashlib.sha256(path.read_bytes()).hexdigest()
    return digests


def combined_digest(digests: dict[str, str]) -> str:
    return sha256_text("".join(f"{rel}\0{value}\n" for rel, value in sorted(digests.items())))


def check_generated_trees(repo: Path) -> list[str]:
    """Sync canonical source into an empty temporary copy; the generated
    sub-trees and the manifest must equal the repository's byte for byte.

    The copy starts with no generated trees, so a stray or hand-edited file in
    the repository cannot survive into the comparison.
    """
    from agent_pack import AgentPackError, sync_agent_pack  # local import: avoid cycle

    errors: list[str] = []
    with tempfile.TemporaryDirectory(prefix="pack2-sync-") as tmp:
        copy = Path(tmp) / "repo"
        copy.mkdir()
        shutil.copytree(repo / "project_agents", copy / "project_agents", symlinks=True)
        rules = repo / RULES_REL
        if rules.is_file():
            (copy / RULES_REL).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(rules, copy / RULES_REL)
        try:
            with redirect_stderr(io.StringIO()):
                sync_agent_pack(copy)
        except AgentPackError as exc:
            return [f"authority drift (4): sync failed in temporary copy: {exc}"]
        for name in GENERATED_SUBTREES:
            before, after = tree_digest(repo / name), tree_digest(copy / name)
            if before != after:
                changed = sorted(
                    rel for rel in set(before) | set(after) if before.get(rel) != after.get(rel)
                )
                errors.append(
                    f"authority drift (4): {name}/ differs from fresh sync output: "
                    + ", ".join(changed[:10])
                    + (" …" if len(changed) > 10 else "")
                )
        manifest = "project_agents/manifest.json"
        if (repo / manifest).read_bytes() != (copy / manifest).read_bytes():
            errors.append(f"authority drift (4): {manifest} differs from fresh sync output")
    return errors


def validate_authority_drift(repo: Path, *, include_sync: bool = True) -> list[str]:
    """All PACK-2 checks. Active only when the pack carries the overlay."""
    if load_overlay(repo) is None:
        return []
    errors: list[str] = []
    errors.extend(check_grant_wording(repo))
    errors.extend(check_prose_tool_names(repo))
    errors.extend(check_rules_consistency(repo))
    if include_sync:
        errors.extend(check_generated_trees(repo))
    return errors


def generated_tree_hashes(repo: Path) -> dict[str, str]:
    """Combined content digests of the generated trees (reporting aid)."""
    return {name: combined_digest(tree_digest(repo / name)) for name in GENERATED_SUBTREES}
