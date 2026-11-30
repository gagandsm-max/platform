"""Control Plane v2 contract, pack-safety and validator tests."""

from __future__ import annotations

import json
import importlib.util
import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
TOOLS = REPO_ROOT / "project_agents" / "tools"
if str(TOOLS) not in sys.path:
    sys.path.insert(0, str(TOOLS))

import agent_pack  # noqa: E402
import control_plane  # noqa: E402
from tests.engineering_orchestrator import run_tests  # noqa: E402
from tests.engineering_orchestrator.helpers import fixture_skill_markdown  # noqa: E402

SHA_A = "a" * 40
SHA_B = "b" * 40
SHA_C = "c" * 40


def _task(**overrides):
    payload = {
        "schemaVersion": "v2",
        "taskId": "CPV2-1",
        "taskType": "implementation",
        "objective": "repair control plane contracts",
        "repository": "gagandsm-max/platform",
        "authoritativeMain": SHA_A,
        "branch": "feature/control-plane-v2",
        "worktree": "/tmp/worktree",
        "governingRequirements": ["REQ-CPV2"],
        "selectedAgents": ["platform-minimal-change-engineer"],
        "selectedSkills": ["root_cause_first"],
        "scope": ["project_agents/"],
        "nonGoals": ["runtime product changes"],
        "securityBoundaries": ["no secret embedding"],
        "migrationReservations": [],
        "dependencies": [],
        "requiredTests": ["tests/engineering_orchestrator/test_control_plane_v2.py"],
        "requiredEvidence": ["tests/engineering_orchestrator/test_control_plane_v2.py"],
        "stopConditions": ["head drift"],
        "writerTool": "cursor-cli",
        "verifierTool": "chatgpt-github",
        "gatekeeper": "founder",
        "status": "INTAKE",
        "createdAt": "2026-09-12T00:00:00Z",
        "updatedAt": "2026-09-12T00:00:00Z",
    }
    payload.update(overrides)
    return payload


def _handoff(**overrides):
    payload = {
        "schemaVersion": "v2",
        "taskId": "CPV2-1",
        "phase": "IMPLEMENTATION",
        "inputHead": SHA_B,
        "outputHead": SHA_C,
        "filesChanged": ["project_agents/tools/control_plane.py"],
        "requirementsAddressed": ["REQ-CPV2"],
        "testsExecuted": ["tests/engineering_orchestrator/test_control_plane_v2.py"],
        "testResults": [{"name": "control-plane-v2", "status": "PASS"}],
        "runtimeEvidence": [],
        "securityEvidence": [],
        "knownFailures": [],
        "unresolvedRisks": [],
        "claims": [
            {
                "claimType": "EXECUTION_EVIDENCE",
                "statement": "focused tests passed",
                "evidencePointer": "tests/engineering_orchestrator/test_control_plane_v2.py",
            }
        ],
        "nextState": "LOCAL_VALIDATION",
        "nextOwner": "verifierTool",
        "timestamp": "2026-09-12T00:00:00Z",
    }
    payload.update(overrides)
    return payload


def _validate_fixture_handoff(handoff, **kwargs):
    """Expand legacy shorthand into a complete, explicitly synthetic task contract."""
    partial = kwargs.get("task_manifest")
    if partial is not None and "schemaVersion" not in partial:
        source = handoff["phase"]
        complete = _task(
            taskId=handoff["taskId"], status=source,
            authoritativeMain=partial.get("authoritativeMain", SHA_A),
            exactHead=partial.get("exactHead", SHA_B),
            worktree=partial.get("worktree", "/tmp/worktree"),
            scope=partial.get("scope", ["project_agents/"]),
            requiredTests=partial.get("requiredTests", []),
            requiredEvidence=partial.get("requiredEvidence") or [
                claim.get("evidencePointer") for claim in handoff.get("claims", [])
                if claim.get("evidencePointer")
            ],
        )
        if kwargs.get("repo_root") is not None and "branch" not in partial:
            complete["branch"] = subprocess.check_output(
                ["git", "branch", "--show-current"], cwd=kwargs["repo_root"], text=True
            ).strip()
        complete.update(partial)
        complete["status"] = source
        if handoff.get("nextState") in control_plane.VALIDATION_GATE_STATES and not complete["requiredEvidence"]:
            complete["requiredEvidence"] = [
                claim.get("evidencePointer") for claim in handoff.get("claims", [])
                if claim.get("evidencePointer")
            ]
        kwargs["task_manifest"] = complete
    if kwargs.get("actor_role") is None and handoff.get("nextState") in control_plane.PROTECTED_REVIEW_STATES:
        kwargs["actor_role"] = (
            "verifier" if handoff["nextState"] in {"SOURCE_REVIEW", "ADVERSARIAL_RUNTIME", "SECURITY_DOMAIN_REVIEW", "CI_VALIDATION"}
            else "gatekeeper"
        )
    if handoff.get("nextState") in {"REALITY_GATE", "MERGE_READY", "POST_MERGE_VERIFY", "COMPLETE"}:
        handoff = {**handoff, "nextOwner": "gatekeeper"}
    elif handoff.get("nextState") == "IMPLEMENTATION":
        handoff = {**handoff, "nextOwner": "writerTool"}
    if handoff.get("nextState") in control_plane.EXCEPTION_STATES and not (
        handoff.get("knownFailures") or handoff.get("unresolvedRisks")
    ):
        handoff = {**handoff, "knownFailures": ["synthetic fixture blocker evidence"]}
    if handoff.get("phase") == "BLOCKED" and handoff.get("nextState") in control_plane.VALIDATION_GATE_STATES:
        with mock.patch.object(control_plane, "_has_trusted_gate_history", return_value=True):
            return control_plane.validate_handoff(handoff, **kwargs)
    return control_plane.validate_handoff(handoff, **kwargs)


def _write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def _git_repo(root: Path) -> str:
    def git(*args: str) -> str:
        return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
    git("init", "-q")
    git("config", "user.email", "test@example.invalid")
    git("config", "user.name", "Test")
    _write(root / "src/base.txt", "base\n")
    git("add", ".")
    git("commit", "-qm", "authorized baseline")
    base = git("rev-parse", "HEAD")
    git("update-ref", "refs/remotes/origin/main", base)
    return base


def _public_task(root: Path, base: str, branch: str, status: str, **overrides):
    data = _task(
        status=status, exactHead=base, authoritativeMain=base,
        worktree=str(root.resolve()), branch=branch,
        scope=["src/"], requiredTests=[],
        requiredEvidence=["evidence/validation.txt"],
        approvedCandidate=overrides.pop("approvedCandidate", None),
    )
    if data["approvedCandidate"] is None:
        data.pop("approvedCandidate")
    data.update(overrides)
    return data


def _public_handoff(task, phase, next_state, input_head, output_head, files, **overrides):
    data = _handoff(
        taskId=task["taskId"], phase=phase, nextState=next_state,
        inputHead=input_head, outputHead=output_head, filesChanged=files,
        claims=[{"claimType": "EXECUTION_EVIDENCE", "statement": "recorded",
                 "evidencePointer": "evidence/validation.txt"}],
        testsExecuted=[], testResults=[],
        nextOwner=("gatekeeper" if next_state in {"REALITY_GATE", "MERGE_READY", "POST_MERGE_VERIFY", "COMPLETE", "BLOCKED", "REJECTED"}
                   else "writerTool" if next_state == "IMPLEMENTATION" else "verifierTool"),
    )
    data.update(overrides)
    return data


def _require_jsonschema():
    try:
        import jsonschema  # type: ignore
    except ImportError as exc:
        raise RuntimeError("mandatory JSON Schema test dependency jsonschema is unavailable") from exc
    return jsonschema


def _build_fixture(root: Path) -> None:
    canonical = (
        "# Demo Agent\n\n"
        "Fixture canonical agent.\n\n"
        "## Required Skills\n"
        "- `demo_skill`\n\n"
        "## Conditional Skills\n"
        "- `demo_conditional_skill`\n"
    )
    skill = fixture_skill_markdown("demo_skill", "Fixture skill")
    conditional_skill = fixture_skill_markdown(
        "demo_conditional_skill", "Fixture conditional skill"
    )
    manifest = [
        {
            "name": "demo-agent",
            "title": "Demo Agent",
            "tier": "P0",
            "mode": "write",
            "description": "Fixture agent",
            "canonical_path": "canonical/p0/demo-agent.md",
            "sha256": "0" * 64,
        }
    ]
    skills = [
        {"name": "demo_skill", "description": "Fixture skill"},
        {"name": "demo_conditional_skill", "description": "Fixture conditional skill"},
    ]
    matrix = {
        "demo-agent": {
            "requiredSkills": ["demo_skill"],
            "conditionalSkills": ["demo_conditional_skill"],
        }
    }
    authority = json.loads((REPO_ROOT / "project_agents" / "tool_authority.json").read_text(encoding="utf-8"))
    _write(root / "project_agents" / "manifest.json", json.dumps(manifest, indent=2) + "\n")
    _write(root / "project_agents" / "canonical" / "p0" / "demo-agent.md", canonical)
    _write(root / "project_agents" / "skills" / "manifest.json", json.dumps(skills, indent=2) + "\n")
    _write(root / "project_agents" / "skills" / "demo_skill" / "SKILL.md", skill)
    _write(root / "project_agents" / "skills" / "demo_conditional_skill" / "SKILL.md", conditional_skill)
    _write(
        root / "project_agents" / "skills" / "agent_skill_matrix.json",
        json.dumps(matrix, indent=2) + "\n",
    )
    _write(root / "project_agents" / "tool_authority.json", json.dumps(authority, indent=2) + "\n")
    os.symlink("project_documentation/AGENTS.md", root / "AGENTS.md")
    _write(root / "project_documentation" / "AGENTS.md", "# Fixture AGENTS\n")


class ControlPlaneContractTests(unittest.TestCase):
    def test_public_entrypoint_complete_fast_forward_and_provenance_revalidation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/309")
            _write(root / "src/change.txt", "approved\n")
            git("add", ".")
            git("commit", "-qm", "approved implementation")
            candidate = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", candidate)
            files = ["src/change.txt"]
            task = _public_task(root, base, "feature/309", "MERGE_READY", approvedCandidate=candidate)
            pmv = _public_handoff(task, "MERGE_READY", "POST_MERGE_VERIFY", candidate, candidate, files)
            control_plane.validate_handoff(pmv, task_manifest=task, repo_root=root, actor_role="gatekeeper")

            complete_task = dict(task, status="POST_MERGE_VERIFY")
            complete = _public_handoff(complete_task, "POST_MERGE_VERIFY", "COMPLETE", candidate, candidate, files)
            control_plane.validate_handoff(complete, task_manifest=complete_task, repo_root=root, actor_role="gatekeeper")
            wrong_candidate = dict(complete_task, approvedCandidate=base)
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "genuine commit"):
                control_plane.validate_handoff(complete, task_manifest=wrong_candidate, repo_root=root, actor_role="gatekeeper")
            terminal_task = dict(complete_task, status="COMPLETE", approvedCandidate=base)
            repeated = _public_handoff(terminal_task, "COMPLETE", "COMPLETE", candidate, candidate, files)
            with self.assertRaises(control_plane.ControlPlaneError):
                control_plane.validate_handoff(repeated, task_manifest=terminal_task, repo_root=root, actor_role="gatekeeper")

    def test_public_entrypoint_advanced_main_squash_and_misattribution(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/309")
            _write(root / "src/change.txt", "approved\n")
            git("add", ".")
            git("commit", "-qm", "approved implementation")
            candidate = git("rev-parse", "HEAD")
            git("checkout", "-qb", "advanced-main", base)
            _write(root / "src/advance.txt", "main advanced\n")
            git("add", ".")
            git("commit", "-qm", "advance main")
            _write(root / "src/change.txt", "approved\n")
            git("add", ".")
            git("commit", "-qm", "squash approved implementation")
            landed = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", landed)
            task = _public_task(root, base, "feature/309", "MERGE_READY", approvedCandidate=candidate)
            files = ["src/advance.txt", "src/change.txt"]
            pmv = _public_handoff(task, "MERGE_READY", "POST_MERGE_VERIFY", candidate, landed, files)
            # The unique first-parent commit patch identifies the squash
            # landing while preserving the unrelated earlier main change.
            control_plane.validate_handoff(pmv, task_manifest=task, repo_root=root, actor_role="gatekeeper")

            bad_task = dict(task, approvedCandidate=base)
            with self.assertRaises(control_plane.ControlPlaneError):
                control_plane.validate_handoff(pmv, task_manifest=bad_task, repo_root=root, actor_role="gatekeeper")
            bad_task = dict(task, approvedCandidate=git("rev-parse", "HEAD~1"))
            with self.assertRaises(control_plane.ControlPlaneError):
                control_plane.validate_handoff(pmv, task_manifest=bad_task, repo_root=root, actor_role="gatekeeper")

    def test_public_entrypoint_history_rejects_reverted_out_of_scope_commit(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/309")
            _write(root / "core/forbidden.txt", "temporary\n")
            git("add", ".")
            git("commit", "-qm", "unauthorized intermediate write")
            (root / "core/forbidden.txt").unlink()
            git("add", ".")
            git("commit", "-qm", "revert unauthorized write")
            _write(root / "src/change.txt", "implementation\n")
            git("add", ".")
            git("commit", "-qm", "authorized implementation")
            output = git("rev-parse", "HEAD")
            task = _public_task(root, base, "feature/309", "IMPLEMENTATION")
            handoff = _public_handoff(task, "IMPLEMENTATION", "LOCAL_VALIDATION", base, output, ["src/change.txt"])
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "outside frozen scope"):
                control_plane.validate_handoff(handoff, task_manifest=task, repo_root=root)

    def test_public_entrypoint_symlinked_scope_root_and_role_bypasses_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/309")
            (root / "src/alias").symlink_to(root / "src/base.txt")
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "symlink"):
                control_plane.assert_write_paths_in_scope([], ["src/alias/"], "IMPLEMENTATION", repo_root=root)
            for role in ("", "WRITER", "verifier"):
                with self.subTest(role=role):
                    task = _public_task(root, base, "feature/309", "MERGE_READY", approvedCandidate=base)
                    handoff = _public_handoff(task, "MERGE_READY", "POST_MERGE_VERIFY", base, base, [])
                    with self.assertRaises(control_plane.ControlPlaneError):
                        control_plane.validate_handoff(handoff, task_manifest=task, repo_root=root, actor_role=role)
            (root / "src/alias").unlink()
            _write(root / "src/candidate.txt", "valid candidate\n")
            git("add", ".")
            git("commit", "-qm", "candidate")
            candidate = git("rev-parse", "HEAD")
            candidate_task = _public_task(root, base, "feature/309", "LOCAL_VALIDATION")
            candidate_handoff = _public_handoff(
                candidate_task, "LOCAL_VALIDATION", "SOURCE_REVIEW", base, candidate, ["src/candidate.txt"],
            )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "requires verifier"):
                control_plane.validate_handoff(candidate_handoff, task_manifest=candidate_task, repo_root=root, actor_role="writer")

    def test_public_entrypoint_accepts_authorized_antigravity_context_and_rejects_forgery(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/309")
            writer_elevation = {
                "authorizedBy": "chatgpt-github", "reason": "explicit issue assignment",
                "isolatedWorkspace": True, "assignedIssue": 309, "assignedHead": base,
                "assignedBranch": "feature/309", "assignedWorktree": str(root.resolve()),
                "allowedFileScope": ["src/"], "noPush": True, "noMerge": True,
                "noAutonomousDispatch": True,
            }
            task = _public_task(
                root, base, "feature/309", "IMPLEMENTATION", writerTool="antigravity",
                issueNumber=309, writerElevation=writer_elevation,
            )
            handoff = _public_handoff(
                task, "IMPLEMENTATION", "BLOCKED", base, base, [],
                knownFailures=["waiting on assigned dependency"],
            )
            control_plane.validate_handoff(handoff, task_manifest=task, repo_root=root)
            _require_jsonschema().validate(task, control_plane.load_json(control_plane.TASK_SCHEMA_PATH))
            forged = dict(task, writerElevation=dict(writer_elevation, authorizedBy="antigravity"))
            with self.assertRaises(control_plane.ControlPlaneError):
                control_plane.validate_handoff(handoff, task_manifest=forged, repo_root=root)
            missing = dict(task, selectedAgents=[], selectedSkills=[])
            with self.assertRaises(control_plane.ControlPlaneError):
                control_plane.validate_handoff(handoff, task_manifest=missing, repo_root=root)
            no_elevation = dict(task)
            no_elevation.pop("writerElevation")
            with self.assertRaises(_require_jsonschema().ValidationError):
                _require_jsonschema().validate(no_elevation, control_plane.load_json(control_plane.TASK_SCHEMA_PATH))

    def test_public_entrypoint_blocking_recovery_and_reported_failure_contracts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/309")
            _write(root / "src/change.txt", "candidate\n")
            git("add", ".")
            git("commit", "-qm", "implementation")
            candidate = git("rev-parse", "HEAD")
            task = _public_task(root, base, "feature/309", "IMPLEMENTATION")
            blocker = _public_handoff(
                task, "IMPLEMENTATION", "BLOCKED", base, candidate, ["src/change.txt"],
                knownFailures=["test suite failed"], testsExecuted=["suite"],
                testResults=[{"name": "suite", "status": "FAIL"}],
                claims=[{"claimType": "EXECUTION_EVIDENCE", "statement": "blocking evidence",
                         "evidencePointer": "evidence/blocker.txt"}],
            )
            control_plane.validate_handoff(blocker, task_manifest=dict(task, requiredTests=["suite"]), repo_root=root)
            absent_blocker = dict(blocker, claims=[])
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "blocker evidence"):
                control_plane.validate_handoff(absent_blocker, task_manifest=task, repo_root=root)

            recovery_task = dict(task, status="BLOCKED")
            recovery = _public_handoff(
                recovery_task, "BLOCKED", "IMPLEMENTATION", base, candidate, ["src/change.txt"],
                claims=[{"claimType": "EXECUTION_EVIDENCE", "statement": "recovery evidence",
                         "evidencePointer": "evidence/recovery.txt"}],
            )
            control_plane.validate_handoff(recovery, task_manifest=recovery_task, repo_root=root)
            absent_recovery = dict(recovery, claims=[])
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "recovery evidence"):
                control_plane.validate_handoff(absent_recovery, task_manifest=recovery_task, repo_root=root)
            missing_selection = dict(recovery_task, selectedAgents=[], selectedSkills=[])
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "selectedAgents and selectedSkills"):
                control_plane.validate_handoff(recovery, task_manifest=missing_selection, repo_root=root)

    def test_public_entrypoint_allows_source_review_rework_and_rejects_failures_at_success_gates(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/309")
            _write(root / "src/change.txt", "implementation\n")
            git("add", ".")
            git("commit", "-qm", "implementation")
            candidate = git("rev-parse", "HEAD")
            task = _public_task(root, base, "feature/309", "SOURCE_REVIEW")
            rework = _public_handoff(task, "SOURCE_REVIEW", "IMPLEMENTATION", base, candidate, ["src/change.txt"])
            control_plane.validate_handoff(rework, task_manifest=task, repo_root=root)

            validation_task = dict(task, status="LOCAL_VALIDATION", requiredTests=["mandatory"])
            validation = _public_handoff(
                validation_task, "LOCAL_VALIDATION", "SOURCE_REVIEW", base, candidate,
                ["src/change.txt"], testsExecuted=["mandatory"],
                testResults=[{"name": "mandatory", "status": "PASS"},
                             {"name": "unexpected", "status": "FAIL"}],
            )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "failure or error"):
                control_plane.validate_handoff(validation, task_manifest=validation_task, repo_root=root, actor_role="verifier")
            validation["testResults"][1]["status"] = "ERROR"
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "failure or error"):
                control_plane.validate_handoff(validation, task_manifest=validation_task, repo_root=root, actor_role="verifier")

    def test_public_entrypoint_merge_commit_lifecycle_and_invalid_owner(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/309")
            _write(root / "src/change.txt", "approved\n")
            git("add", ".")
            git("commit", "-qm", "approved implementation")
            candidate = git("rev-parse", "HEAD")
            git("checkout", "-qb", "landed", base)
            _write(root / "src/advance.txt", "main update\n")
            git("add", ".")
            git("commit", "-qm", "advanced main")
            git("merge", "--no-ff", "-m", "merge approved candidate", candidate)
            landed = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", landed)
            task = _public_task(root, base, "landed", "MERGE_READY", approvedCandidate=candidate)
            files = ["src/advance.txt", "src/change.txt"]
            pmv = _public_handoff(task, "MERGE_READY", "POST_MERGE_VERIFY", candidate, landed, files)
            bad_owner = dict(pmv, nextOwner="verifierTool")
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "nextOwner"):
                control_plane.validate_handoff(bad_owner, task_manifest=task, repo_root=root, actor_role="gatekeeper")
            control_plane.validate_handoff(pmv, task_manifest=task, repo_root=root, actor_role="gatekeeper")
            complete_task = dict(task, status="POST_MERGE_VERIFY")
            complete = _public_handoff(complete_task, "POST_MERGE_VERIFY", "COMPLETE", landed, landed, files)
            control_plane.validate_handoff(complete, task_manifest=complete_task, repo_root=root, actor_role="gatekeeper")

    def test_runtime_and_schema_parity_for_exact_head_inference_and_required_selections(self) -> None:
        jsonschema = _require_jsonschema()
        schema = control_plane.load_json(control_plane.TASK_SCHEMA_PATH)
        valid = _task(status="IMPLEMENTATION", exactHead=SHA_B)
        jsonschema.validate(valid, schema)
        for invalid in (
            dict(valid, exactHead=None),
            dict(valid, selectedAgents=[]),
            dict(valid, selectedSkills=[]),
        ):
            with self.subTest(invalid=invalid):
                with self.assertRaises(jsonschema.ValidationError):
                    jsonschema.validate(invalid, schema)
                with self.assertRaises(control_plane.ControlPlaneError):
                    control_plane.validate_task_manifest(invalid)
        handoff_schema = control_plane.load_json(control_plane.HANDOFF_SCHEMA_PATH)
        inference_without_pointer = _handoff(claims=[{"claimType": "INFERENCE", "statement": "derived"}])
        with self.assertRaises(jsonschema.ValidationError):
            jsonschema.validate(inference_without_pointer, handoff_schema)
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane._validate_claim(inference_without_pointer["claims"][0], 0)

    def test_public_contract_rejects_blank_blockers_and_schema_parity_gaps(self) -> None:
        task = _task(status="IMPLEMENTATION", exactHead=SHA_B)
        blocked = _handoff(phase="IMPLEMENTATION", nextState="BLOCKED",
                           knownFailures=["   "], outputHead=SHA_B)
        with self.assertRaisesRegex(control_plane.ControlPlaneError, "blank"):
            control_plane.validate_handoff(blocked, task_manifest=task)

        jsonschema = _require_jsonschema()
        task_schema = control_plane.load_json(control_plane.TASK_SCHEMA_PATH)
        for value in (
            _task(status="ROUTING", scope=[]),
            _task(status="IMPLEMENTATION", exactHead=None),
            _task(status="LOCAL_VALIDATION", exactHead=SHA_B, requiredEvidence=[]),
        ):
            with self.subTest(value=value):
                with self.assertRaises(jsonschema.ValidationError):
                    jsonschema.validate(value, task_schema)
                with self.assertRaises(control_plane.ControlPlaneError):
                    control_plane.validate_task_manifest(value)
        handoff_schema = control_plane.load_json(control_plane.HANDOFF_SCHEMA_PATH)
        unverified = _handoff(claims=[{"claimType": "UNVERIFIED", "statement": "not checked", "evidencePointer": ""}])
        jsonschema.validate(unverified, handoff_schema)
        self.assertEqual("", control_plane._validate_claim(unverified["claims"][0], 0)["evidencePointer"])

    def test_public_entrypoint_accepts_utf8_filename_with_space(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/unicode")
            name = "src/café notes.txt"
            _write(root / name, "valid unicode path\n")
            git("add", ".")
            git("commit", "-qm", "unicode filename")
            candidate = git("rev-parse", "HEAD")
            task = _public_task(root, base, "feature/unicode", "IMPLEMENTATION")
            handoff = _public_handoff(task, "IMPLEMENTATION", "LOCAL_VALIDATION", base, candidate, [name])
            control_plane.validate_handoff(handoff, task_manifest=task, repo_root=root, actor_role="verifier")

    def test_scope_duplicate_normalization_preserves_directory_semantics(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write(root / "project_agents" / "child", "x")
            control_plane.assert_write_paths_in_scope(
                ["project_agents", "project_agents/child"],
                ["project_agents", "project_agents/"], "IMPLEMENTATION", repo_root=root,
            )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "symlink|outside frozen scope"):
                control_plane.assert_write_paths_in_scope(
                    ["project_agents"], ["project_agents/"], "IMPLEMENTATION", repo_root=root,
                )

    def test_protected_transition_requires_actor_and_blocked_recovery_fails_closed(self) -> None:
        with self.assertRaisesRegex(control_plane.ControlPlaneError, "actor role is required"):
            control_plane.assert_legal_transition("MERGE_READY", "POST_MERGE_VERIFY")
        with self.assertRaisesRegex(control_plane.ControlPlaneError, "historical gate completion"):
            control_plane.validate_handoff(
                _handoff(phase="BLOCKED", nextState="CI_VALIDATION", knownFailures=["blocked"]),
                task_manifest=None,
            )

    def test_blocked_backward_recovery_accepts_evidence_but_forward_gate_stays_closed(self) -> None:
        task = _task(status="BLOCKED", exactHead=SHA_B)
        handoff = _handoff(
            phase="BLOCKED", nextState="REBASELINE", inputHead=SHA_B, outputHead=SHA_B,
            filesChanged=[], claims=[{"claimType":"EXECUTION_EVIDENCE", "statement":"recovery decision", "evidencePointer":"evidence/recovery.md"}],
        )
        control_plane.validate_handoff(handoff, task_manifest=task)
        forward = dict(handoff, nextState="LOCAL_VALIDATION", filesChanged=[])
        with self.assertRaisesRegex(control_plane.ControlPlaneError, "historical gate completion"):
            control_plane.validate_handoff(forward, task_manifest=task)

    def test_task_manifest_and_handoff_ids_must_match(self) -> None:
        task = _task(status="IMPLEMENTATION", exactHead=SHA_B,
                     requiredEvidence=["tests/engineering_orchestrator/test_control_plane_v2.py"])
        handoff = _handoff(taskId="CPV2-other", phase="IMPLEMENTATION", nextState="BLOCKED",
                           knownFailures=["synthetic blocker"])
        with self.assertRaisesRegex(control_plane.ControlPlaneError, "taskId does not match"):
            control_plane.validate_handoff(handoff, task_manifest=task)

    def test_post_merge_provenance_distinguishes_fast_forward_merge_and_squash(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "Test")
            _write(root / "a", "base")
            git("add", ".")
            git("commit", "-qm", "main")
            base = git("rev-parse", "HEAD")
            _write(root / "a", "candidate")
            git("commit", "-qam", "approved candidate")
            candidate = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", candidate)
            control_plane._validate_post_merge_provenance(
                root, {"approvedCandidate": candidate, "exactHead": base}, candidate
            )
            git("checkout", "-q", "-b", "merge-target", base)
            _write(root / "b", "main-side")
            git("add", ".")
            git("commit", "-qm", "main-side change")
            git("merge", "--no-ff", "-m", "merge approved candidate", candidate)
            merge_commit = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", merge_commit)
            control_plane._validate_post_merge_provenance(
                root, {"approvedCandidate": candidate, "exactHead": base}, merge_commit
            )
            git("checkout", "-q", "--orphan", "squashed")
            _write(root / "a", "candidate")
            (root / "b").unlink()
            git("add", ".")
            git("commit", "-qm", "squash")
            squash = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", squash)
            with self.assertRaises(control_plane.ControlPlaneError):
                control_plane._validate_post_merge_provenance(
                    root, {"approvedCandidate": candidate, "exactHead": base}, squash
                )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "approvedCandidate"):
                control_plane._validate_post_merge_provenance(root, {"exactHead": base}, squash)

    def test_public_post_merge_rejects_descendant_and_followon_merge_tampering(self) -> None:
        for attack in ("descendant", "followon"):
            with self.subTest(attack=attack), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                base = _git_repo(root)
                def git(*args: str) -> str:
                    return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
                git("checkout", "-qb", "feature/309")
                _write(root / "src/approved.txt", "approved\n")
                git("add", ".")
                git("commit", "-qm", "approved candidate")
                candidate = git("rev-parse", "HEAD")
                git("checkout", "-qb", "main", base)
                _write(root / "docs/unrelated.txt", "unrelated\n")
                git("add", ".")
                git("commit", "-qm", "advance main")
                if attack == "descendant":
                    git("checkout", "-qb", "evil-feature", candidate)
                    _write(root / "core/backdoor.txt", "unapproved\n")
                    git("add", ".")
                    git("commit", "-qm", "unapproved descendant")
                    evil = git("rev-parse", "HEAD")
                    git("checkout", "-q", "main")
                    git("merge", "--no-ff", "-m", "merge descendant", evil)
                else:
                    git("merge", "--no-ff", "--no-commit", candidate)
                    _write(root / "src/injected.txt", "merge resolution injection\n")
                    git("add", ".")
                    git("commit", "-qm", "M1 injected merge")
                    git("checkout", "-qb", "second-feature", base)
                    _write(root / "docs/second.txt", "second\n")
                    git("add", ".")
                    git("commit", "-qm", "second candidate")
                    second = git("rev-parse", "HEAD")
                    git("checkout", "-q", "main")
                    git("merge", "--no-ff", "-m", "M2 clean follow-on", second)
                landed = git("rev-parse", "HEAD")
                git("update-ref", "refs/remotes/origin/main", landed)
                task = _public_task(root, base, "main", "MERGE_READY", approvedCandidate=candidate)
                files = control_plane._git_history_changed_paths(root, base, landed)
                pmv = _public_handoff(task, "MERGE_READY", "POST_MERGE_VERIFY", candidate, landed, files)
                with self.assertRaises(control_plane.ControlPlaneError):
                    control_plane.validate_handoff(pmv, task_manifest=task, repo_root=root, actor_role="gatekeeper")

    def test_public_post_merge_rejects_descendant_then_tree_restoration_at_both_gates(self) -> None:
        for next_state in ("POST_MERGE_VERIFY", "COMPLETE"):
            with self.subTest(next_state=next_state), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                base = _git_repo(root)
                def git(*args: str) -> str:
                    return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
                git("checkout", "-qb", "feature/309")
                _write(root / "src/approved.txt", "approved\n")
                git("add", ".")
                git("commit", "-qm", "approved candidate")
                candidate = git("rev-parse", "HEAD")
                git("checkout", "-qb", "unauthorized-descendant", candidate)
                _write(root / "core/backdoor.txt", "unauthorized\n")
                git("add", ".")
                git("commit", "-qm", "unauthorized descendant")
                descendant = git("rev-parse", "HEAD")
                git("checkout", "-qb", "main", base)
                git("merge", "--no-ff", "-m", "merge unauthorized descendant", descendant)
                (root / "core/backdoor.txt").unlink()
                git("add", "-A")
                git("commit", "-qm", "restore candidate tree")
                landed = git("rev-parse", "HEAD")
                self.assertEqual(
                    git("rev-parse", f"{landed}^{{tree}}"),
                    git("rev-parse", f"{candidate}^{{tree}}"),
                )
                git("update-ref", "refs/remotes/origin/main", landed)
                task = _public_task(root, base, "main", "MERGE_READY", approvedCandidate=candidate)
                phase = "MERGE_READY" if next_state == "POST_MERGE_VERIFY" else "POST_MERGE_VERIFY"
                if next_state == "COMPLETE":
                    task = dict(task, status="POST_MERGE_VERIFY")
                input_head = candidate if next_state == "POST_MERGE_VERIFY" else landed
                handoff = _public_handoff(
                    task, phase, next_state, input_head, landed,
                    control_plane._git_history_changed_paths(root, base, landed),
                )
                with self.assertRaises(control_plane.ControlPlaneError):
                    control_plane.validate_handoff(
                        handoff, task_manifest=task, repo_root=root, actor_role="gatekeeper"
                    )

    def test_public_post_merge_rejects_late_provenance_decoys_at_both_gates(self) -> None:
        for attack in (
            "descendant_noop", "descendant_revert_noop", "descendant_decoy",
            "earlier_tamper_decoy", "ambiguous_squash",
            "squash_descendant_decoy", "squash_descendant_revert_decoy",
        ):
            for next_state in ("POST_MERGE_VERIFY", "COMPLETE"):
                with self.subTest(attack=attack, next_state=next_state), tempfile.TemporaryDirectory() as tmp:
                    root = Path(tmp)
                    base = _git_repo(root)
                    def git(*args: str) -> str:
                        return subprocess.check_output(
                            ["git", *args], cwd=root, text=True, stdin=subprocess.DEVNULL
                        ).strip()
                    git("checkout", "-qb", "feature/309")
                    _write(root / "src/approved.txt", "approved\n")
                    git("add", ".")
                    git("commit", "-qm", "approved candidate")
                    candidate = git("rev-parse", "HEAD")
                    git("checkout", "-qb", "main", base)
                    if attack == "ambiguous_squash":
                        git("merge", "--squash", candidate)
                        git("commit", "-qm", "first squash")
                        (root / "src/approved.txt").unlink()
                        git("add", "-A")
                        git("commit", "-qm", "revert first squash")
                        git("merge", "--squash", candidate)
                        git("commit", "-qm", "second squash")
                        git("merge", "--no-ff", "-m", "later exact-parent decoy", candidate)
                    elif attack == "squash_descendant_decoy":
                        git("checkout", "-qb", "unauthorized", candidate)
                        _write(root / "core/backdoor.txt", "unauthorized\n")
                        git("add", ".")
                        git("commit", "-qm", "unauthorized descendant")
                        descendant = git("rev-parse", "HEAD")
                        git("checkout", "-q", "main")
                        git("merge", "--squash", descendant)
                        git("commit", "-qm", "squash unauthorized descendant")
                        first = git("rev-parse", "HEAD")
                        tree = git("rev-parse", f"{first}^{{tree}}")
                        decoy = git("commit-tree", tree, "-p", first, "-p", candidate, "-m", "descendant decoy")
                        git("update-ref", "refs/heads/main", decoy)
                        git("reset", "--hard", decoy)
                    elif attack == "squash_descendant_revert_decoy":
                        git("checkout", "-qb", "unauthorized", candidate)
                        _write(root / "core/backdoor.txt", "unauthorized\n")
                        git("add", ".")
                        git("commit", "-qm", "unauthorized descendant")
                        descendant = git("rev-parse", "HEAD")
                        git("checkout", "-q", "main")
                        git("merge", "--squash", descendant)
                        git("commit", "-qm", "squash unauthorized descendant")
                        (root / "core/backdoor.txt").unlink()
                        git("add", "-A")
                        git("commit", "-qm", "revert to candidate tree")
                        first = git("rev-parse", "HEAD")
                        tree = git("rev-parse", f"{first}^{{tree}}")
                        decoy = git("commit-tree", tree, "-p", first, "-p", candidate, "-m", "descendant decoy")
                        git("update-ref", "refs/heads/main", decoy)
                        git("reset", "--hard", decoy)
                    elif attack.startswith("descendant"):
                        git("checkout", "-qb", "unauthorized", candidate)
                        _write(root / "core/backdoor.txt", "unauthorized\n")
                        git("add", ".")
                        git("commit", "-qm", "unauthorized descendant")
                        descendant = git("rev-parse", "HEAD")
                        git("checkout", "-q", "main")
                        git("merge", "--no-ff", "-m", "merge unauthorized descendant", descendant)
                        if attack == "descendant_revert_noop":
                            (root / "core/backdoor.txt").unlink()
                            git("add", "-A")
                            git("commit", "-qm", "restore candidate tree")
                        if attack == "descendant_decoy":
                            first = git("rev-parse", "HEAD")
                            tree = git("rev-parse", f"{first}^{{tree}}")
                            decoy = git("commit-tree", tree, "-p", first, "-p", candidate, "-m", "descendant decoy")
                            git("update-ref", "refs/heads/main", decoy)
                            git("reset", "--hard", decoy)
                        else:
                            git("commit", "--allow-empty", "-qm", "no-op decoy")
                    else:
                        git("merge", "--no-ff", "--no-commit", candidate)
                        _write(root / "core/backdoor.txt", "tampered\n")
                        git("add", ".")
                        git("commit", "-qm", "tampered first merge")
                        first = git("rev-parse", "HEAD")
                        tree = git("rev-parse", f"{first}^{{tree}}")
                        decoy = git("commit-tree", tree, "-p", first, "-p", candidate, "-m", "tampered first merge decoy")
                        git("update-ref", "refs/heads/main", decoy)
                        git("reset", "--hard", decoy)
                    landed = git("rev-parse", "HEAD")
                    git("update-ref", "refs/remotes/origin/main", landed)
                    task = _public_task(root, base, "main", "MERGE_READY", approvedCandidate=candidate)
                    phase = "MERGE_READY" if next_state == "POST_MERGE_VERIFY" else "POST_MERGE_VERIFY"
                    if next_state == "COMPLETE":
                        task = dict(task, status="POST_MERGE_VERIFY")
                    input_head = candidate if next_state == "POST_MERGE_VERIFY" else landed
                    handoff = _public_handoff(
                        task, phase, next_state, input_head, landed,
                        control_plane._git_history_changed_paths(root, base, landed),
                    )
                    with self.assertRaises(control_plane.ControlPlaneError):
                        control_plane.validate_handoff(
                            handoff, task_manifest=task, repo_root=root, actor_role="gatekeeper"
                        )

    def test_public_post_merge_accepts_squash_followed_by_noop_at_both_gates(self) -> None:
        for next_state in ("POST_MERGE_VERIFY", "COMPLETE"):
            with self.subTest(next_state=next_state), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                base = _git_repo(root)
                def git(*args: str) -> str:
                    return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
                git("checkout", "-qb", "feature/309")
                _write(root / "src/approved.txt", "approved\n")
                git("add", ".")
                git("commit", "-qm", "approved candidate")
                candidate = git("rev-parse", "HEAD")
                git("checkout", "-qb", "main", base)
                git("merge", "--squash", candidate)
                git("commit", "-qm", "clean squash")
                git("commit", "--allow-empty", "-qm", "later no-op")
                landed = git("rev-parse", "HEAD")
                git("update-ref", "refs/remotes/origin/main", landed)
                task = _public_task(root, base, "main", "MERGE_READY", approvedCandidate=candidate)
                phase = "MERGE_READY" if next_state == "POST_MERGE_VERIFY" else "POST_MERGE_VERIFY"
                if next_state == "COMPLETE":
                    task = dict(task, status="POST_MERGE_VERIFY")
                input_head = candidate if next_state == "POST_MERGE_VERIFY" else landed
                handoff = _public_handoff(
                    task, phase, next_state, input_head, landed,
                    control_plane._git_history_changed_paths(root, base, landed),
                )
                control_plane.validate_handoff(
                    handoff, task_manifest=task, repo_root=root, actor_role="gatekeeper"
                )

    def test_public_post_merge_rejects_tampered_later_merge_after_fast_forward(self) -> None:
        for next_state in ("POST_MERGE_VERIFY", "COMPLETE"):
            with self.subTest(next_state=next_state), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                base = _git_repo(root)
                def git(*args: str) -> str:
                    return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
                git("checkout", "-qb", "main", base)
                _write(root / "src/main.txt", "main advancement\n")
                git("add", ".")
                git("commit", "-qm", "main advance")
                main_advance = git("rev-parse", "HEAD")
                git("checkout", "-qb", "feature/309", base)
                _write(root / "src/approved.txt", "approved\n")
                git("add", ".")
                git("commit", "-qm", "approved candidate")
                candidate = git("rev-parse", "HEAD")
                git("merge", "--no-ff", "--no-commit", main_advance)
                _write(root / "core/backdoor.txt", "tampered merge resolution\n")
                git("add", ".")
                git("commit", "-qm", "tampered reverse merge")
                landed = git("rev-parse", "HEAD")
                git("update-ref", "refs/remotes/origin/main", landed)
                task = _public_task(root, base, "feature/309", "MERGE_READY", approvedCandidate=candidate)
                phase = "MERGE_READY" if next_state == "POST_MERGE_VERIFY" else "POST_MERGE_VERIFY"
                if next_state == "COMPLETE":
                    task = dict(task, status="POST_MERGE_VERIFY")
                input_head = candidate if next_state == "POST_MERGE_VERIFY" else landed
                handoff = _public_handoff(
                    task, phase, next_state, input_head, landed,
                    control_plane._git_history_changed_paths(root, base, landed),
                )
                with self.assertRaisesRegex(control_plane.ControlPlaneError, "later first-parent merge"):
                    control_plane.validate_handoff(
                        handoff, task_manifest=task, repo_root=root, actor_role="gatekeeper"
                    )

    def test_public_post_merge_rejects_clean_merge_of_candidate_descendant_after_fast_forward(self) -> None:
        for next_state in ("POST_MERGE_VERIFY", "COMPLETE"):
            with self.subTest(next_state=next_state), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                base = _git_repo(root)
                def git(*args: str) -> str:
                    return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
                git("checkout", "-qb", "feature/309")
                _write(root / "src/approved.txt", "approved\n")
                git("add", ".")
                git("commit", "-qm", "approved candidate")
                candidate = git("rev-parse", "HEAD")
                git("checkout", "-qb", "main", candidate)
                git("checkout", "-qb", "unauthorized-descendant", candidate)
                _write(root / "core/backdoor.txt", "unauthorized descendant\n")
                git("add", ".")
                git("commit", "-qm", "unauthorized descendant")
                descendant = git("rev-parse", "HEAD")
                git("checkout", "-q", "main")
                git("merge", "--no-ff", "-m", "merge unauthorized descendant", descendant)
                landed = git("rev-parse", "HEAD")
                git("update-ref", "refs/remotes/origin/main", landed)
                task = _public_task(root, base, "main", "MERGE_READY", approvedCandidate=candidate)
                phase = "MERGE_READY" if next_state == "POST_MERGE_VERIFY" else "POST_MERGE_VERIFY"
                if next_state == "COMPLETE":
                    task = dict(task, status="POST_MERGE_VERIFY")
                input_head = candidate if next_state == "POST_MERGE_VERIFY" else landed
                handoff = _public_handoff(
                    task, phase, next_state, input_head, landed,
                    control_plane._git_history_changed_paths(root, base, landed),
                )
                with self.assertRaisesRegex(control_plane.ControlPlaneError, "unauthorized candidate descendant"):
                    control_plane.validate_handoff(
                        handoff, task_manifest=task, repo_root=root, actor_role="gatekeeper"
                    )

    def test_public_post_merge_checks_authoritative_main_scope_beyond_exact_head(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            authority = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "main", authority)
            _write(root / "outside/hidden.txt", "out of scope before exactHead\n")
            git("add", ".")
            git("commit", "-qm", "out of scope change")
            baseline = git("rev-parse", "HEAD")
            git("checkout", "-qb", "feature/309", baseline)
            _write(root / "src/approved.txt", "approved\n")
            git("add", ".")
            git("commit", "-qm", "approved candidate")
            candidate = git("rev-parse", "HEAD")
            git("checkout", "-qb", "landed", candidate)
            landed = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", landed)
            task = _public_task(
                root, baseline, "landed", "MERGE_READY", approvedCandidate=candidate,
                authoritativeMain=authority, scope=["src/"],
            )
            handoff = _public_handoff(
                task, "MERGE_READY", "POST_MERGE_VERIFY", candidate, landed,
                control_plane._git_history_changed_paths(root, authority, landed),
            )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "outside frozen scope"):
                control_plane.validate_handoff(
                    handoff, task_manifest=task, repo_root=root, actor_role="gatekeeper"
                )

    def test_public_post_merge_accepts_fast_forward_with_later_main_advancement(self) -> None:
        for later_change in ("ordinary", "unrelated_merge"):
            with self.subTest(later_change=later_change), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                base = _git_repo(root)
                def git(*args: str) -> str:
                    return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
                git("checkout", "-qb", "feature/309")
                _write(root / "src/approved.txt", "approved\n")
                git("add", ".")
                git("commit", "-qm", "approved candidate")
                candidate = git("rev-parse", "HEAD")
                git("checkout", "-qb", "main", candidate)
                if later_change == "ordinary":
                    _write(root / "src/later.txt", "later main change\n")
                    git("add", ".")
                    git("commit", "-qm", "later ordinary main commit")
                else:
                    git("checkout", "-qb", "unrelated", base)
                    _write(root / "src/unrelated.txt", "unrelated merge change\n")
                    git("add", ".")
                    git("commit", "-qm", "unrelated branch commit")
                    unrelated = git("rev-parse", "HEAD")
                    git("checkout", "-q", "main")
                    git("merge", "--no-ff", "-m", "later unrelated merge", unrelated)
                landed = git("rev-parse", "HEAD")
                git("update-ref", "refs/remotes/origin/main", landed)
                task = _public_task(root, base, "main", "MERGE_READY", approvedCandidate=candidate)
                files = control_plane._git_history_changed_paths(root, base, landed)
                pmv = _public_handoff(task, "MERGE_READY", "POST_MERGE_VERIFY", candidate, landed, files)
                control_plane.validate_handoff(pmv, task_manifest=task, repo_root=root, actor_role="gatekeeper")
                complete_task = dict(task, status="POST_MERGE_VERIFY")
                complete = _public_handoff(complete_task, "POST_MERGE_VERIFY", "COMPLETE", landed, landed, files)
                control_plane.validate_handoff(
                    complete, task_manifest=complete_task, repo_root=root, actor_role="gatekeeper"
                )

    def test_public_post_merge_accepts_exact_merge_and_squash_with_later_advancement(self) -> None:
        for landing_kind in ("merge", "squash"):
            with self.subTest(landing_kind=landing_kind), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                base = _git_repo(root)
                def git(*args: str) -> str:
                    return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
                git("checkout", "-qb", "feature/309")
                _write(root / "src/approved.txt", "approved\n")
                git("add", ".")
                git("commit", "-qm", "approved candidate")
                candidate = git("rev-parse", "HEAD")
                git("checkout", "-qb", "main", base)
                if landing_kind == "merge":
                    git("merge", "--no-ff", "-m", "exact candidate merge", candidate)
                else:
                    git("merge", "--squash", candidate)
                    git("commit", "-qm", "clean candidate squash")
                _write(root / "src/later.txt", "later main advancement\n")
                git("add", ".")
                git("commit", "-qm", "later main advancement")
                landed = git("rev-parse", "HEAD")
                git("update-ref", "refs/remotes/origin/main", landed)
                task = _public_task(root, base, "main", "MERGE_READY", approvedCandidate=candidate)
                files = control_plane._git_history_changed_paths(root, base, landed)
                pmv = _public_handoff(task, "MERGE_READY", "POST_MERGE_VERIFY", candidate, landed, files)
                control_plane.validate_handoff(pmv, task_manifest=task, repo_root=root, actor_role="gatekeeper")
                complete_task = dict(task, status="POST_MERGE_VERIFY")
                complete = _public_handoff(complete_task, "POST_MERGE_VERIFY", "COMPLETE", landed, landed, files)
                control_plane.validate_handoff(
                    complete, task_manifest=complete_task, repo_root=root, actor_role="gatekeeper"
                )

    def test_public_post_merge_rejects_forged_authoritative_main(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/309")
            _write(root / "src/approved.txt", "approved\n")
            git("add", ".")
            git("commit", "-qm", "approved candidate")
            candidate = git("rev-parse", "HEAD")
            git("checkout", "--orphan", "unrelated")
            _write(root / "unrelated.txt", "orphan\n")
            git("add", ".")
            git("commit", "-qm", "unrelated authority")
            unrelated = git("rev-parse", "HEAD")
            git("checkout", "-q", "feature/309")
            git("update-ref", "refs/remotes/origin/main", candidate)
            task = _public_task(root, base, "feature/309", "MERGE_READY", approvedCandidate=candidate,
                                authoritativeMain=unrelated)
            files = control_plane._git_history_changed_paths(root, unrelated, candidate)
            pmv = _public_handoff(task, "MERGE_READY", "POST_MERGE_VERIFY", candidate, candidate, files)
            with self.assertRaises(control_plane.ControlPlaneError):
                control_plane.validate_handoff(pmv, task_manifest=task, repo_root=root, actor_role="gatekeeper")

    def test_scope_runtime_rejects_whitespace_before_directory_slash_like_schema(self) -> None:
        task = _task(status="IMPLEMENTATION", exactHead=SHA_B, scope=["src /"])
        jsonschema = _require_jsonschema()
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(task)
        with self.assertRaises(jsonschema.ValidationError):
            jsonschema.validate(task, control_plane.load_json(control_plane.TASK_SCHEMA_PATH))

    def test_manifest_derived_inventories(self) -> None:
        agents = control_plane.load_agent_names()
        skills = control_plane.load_skill_names()
        manifest = control_plane.load_json(control_plane.MANIFEST_PATH)
        skill_manifest = control_plane.load_json(control_plane.SKILLS_MANIFEST_PATH)
        self.assertEqual(len(agents), len(manifest))
        self.assertEqual(len(skills), len(skill_manifest))
        self.assertIn("platform-code-reviewer", agents)
        self.assertIn("root_cause_first", skills)

    def test_selected_agent_and_skill_resolution(self) -> None:
        control_plane.validate_selected_agents(["platform-minimal-change-engineer"])
        control_plane.validate_selected_skills(["evidence_bundle"])
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_selected_agents(["not-a-real-agent"])
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_selected_skills(["not_a_real_skill"])

    def test_schema_enums_match_state_machine(self) -> None:
        control_plane.assert_schema_state_enums_match_machine()
        states = control_plane.authoritative_states()
        self.assertIn("MERGE_READY", states)
        self.assertIn("POST_MERGE_VERIFY", states)
        self.assertIn("BLOCKED", states)
        self.assertIn("REJECTED", states)

    def test_phase_aware_task_validation(self) -> None:
        control_plane.validate_task_manifest(_task(status="INTAKE", selectedAgents=[], selectedSkills=[], scope=[]))
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(_task(status="ROUTING", selectedAgents=["platform-minimal-change-engineer"]))
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(
                _task(
                    status="IMPLEMENTATION",
                    exactHead=SHA_B,
                    scope=[],
                    selectedAgents=["platform-minimal-change-engineer"],
                    selectedSkills=["root_cause_first"],
                )
            )
        control_plane.validate_task_manifest(
            _task(
                status="IMPLEMENTATION",
                exactHead=SHA_B,
                selectedAgents=["platform-minimal-change-engineer"],
                selectedSkills=["root_cause_first"],
                scope=["project_agents/"],
            )
        )

    def test_routing_rejects_empty_selected_skills(self) -> None:
        control_plane.validate_task_manifest(
            _task(status="INTAKE", selectedAgents=[], selectedSkills=[], scope=[])
        )
        control_plane.validate_task_manifest(
            _task(status="DIAGNOSIS", selectedAgents=[], selectedSkills=[], scope=[])
        )
        with self.assertRaises(control_plane.ControlPlaneError) as ctx:
            control_plane.validate_task_manifest(
                _task(
                    status="ROUTING",
                    exactHead=SHA_B,
                    selectedAgents=["platform-minimal-change-engineer"],
                    selectedSkills=[],
                    scope=[],
                )
            )
        self.assertIn("selectedSkills must be resolved before ROUTING", str(ctx.exception))
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(
                _task(
                    status="ROUTING",
                    exactHead=SHA_B,
                    selectedAgents=["platform-minimal-change-engineer"],
                    selectedSkills=["not_a_real_skill"],
                    scope=[],
                )
            )
        control_plane.validate_task_manifest(
            _task(
                status="ROUTING",
                exactHead=SHA_B,
                selectedAgents=["platform-minimal-change-engineer"],
                selectedSkills=["source_truth_rebaseline", "bounded_implementation"],
                scope=["project_agents/"],
            )
        )

    def test_writer_verifier_aliases_rejected(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(_task(writer="cursor-cloud"))

    def test_head_and_main_drift_rejected(self) -> None:
        manifest = _task(status="IMPLEMENTATION", exactHead=SHA_B)
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(manifest, observed_main=SHA_C, observed_head=SHA_B)
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(manifest, observed_main=SHA_A, observed_head=SHA_C)

    def test_evidence_pointer_required_for_source_facts(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError):
            _validate_fixture_handoff(
                _handoff(
                    claims=[{"claimType": "SOURCE_FACT", "statement": "file exists"}],
                )
            )

    def test_unverified_cannot_satisfy_evidence_gate(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError):
            _validate_fixture_handoff(
                _handoff(
                    claims=[
                        {
                            "claimType": "UNVERIFIED",
                            "statement": "tests probably passed",
                        }
                    ],
                    nextState="LOCAL_VALIDATION",
                ),
                required_evidence=["tests/engineering_orchestrator/test_control_plane_v2.py"],
            )

    def test_writer_cannot_self_certify(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.assert_legal_transition(
                "CI_VALIDATION", "REALITY_GATE", actor_role="writer"
            )
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.assert_legal_transition(
                "REALITY_GATE", "MERGE_READY", actor_role="writer"
            )
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.assert_legal_transition(
                "MERGE_READY", "POST_MERGE_VERIFY", actor_role="writer"
            )

    def test_illegal_and_legal_transitions(self) -> None:
        control_plane.assert_legal_transition("INTAKE", "REBASELINE")
        control_plane.assert_legal_transition("IMPLEMENTATION", "DIAGNOSIS")
        control_plane.assert_legal_transition("IMPLEMENTATION", "ROUTING")
        control_plane.assert_legal_transition("MERGE_READY", "POST_MERGE_VERIFY", actor_role="gatekeeper")
        control_plane.assert_legal_transition("POST_MERGE_VERIFY", "COMPLETE", actor_role="gatekeeper")
        control_plane.assert_legal_transition("DIAGNOSIS", "BLOCKED")
        control_plane.assert_legal_transition("BLOCKED", "IMPLEMENTATION")
        control_plane.assert_legal_transition("ROUTING", "REJECTED")
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.assert_legal_transition("MERGE_READY", "COMPLETE")
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.assert_legal_transition("INTAKE", "IMPLEMENTATION")

    def test_frozen_scope_rejects_silent_expansion(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.assert_write_paths_in_scope(
                ["core/src/Main.java"],
                ["project_agents/"],
                "IMPLEMENTATION",
            )

    def test_frozen_scope_rejects_unsafe_paths_and_symlink_escape(self) -> None:
        with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryDirectory() as outside:
            root = Path(tmp)
            (root / "project_agents").mkdir()
            (root / "core").mkdir()
            (root / "core" / "payload").write_text("protected\n", encoding="utf-8")
            (root / "project_agents" / "linked_core").symlink_to(root / "core", target_is_directory=True)
            (root / "project_agents" / "linked").symlink_to(outside, target_is_directory=True)
            for path in ("project_agents/../core/pom.xml", "/tmp/absolute", "project_agents\\evil", "project_agents//bad"):
                with self.subTest(path=path), self.assertRaises(control_plane.ControlPlaneError):
                    control_plane.assert_write_paths_in_scope(
                        [path], ["project_agents/"], "IMPLEMENTATION", repo_root=root
                    )
            with self.assertRaises(control_plane.ControlPlaneError):
                control_plane.assert_write_paths_in_scope(
                    ["project_agents/linked/payload"], ["project_agents/"], "IMPLEMENTATION", repo_root=root
                )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "symlink|outside frozen scope"):
                control_plane.assert_write_paths_in_scope(
                    ["project_agents/linked_core/payload"], ["project_agents/"], "IMPLEMENTATION", repo_root=root
                )
            control_plane.assert_write_paths_in_scope(
                ["project_agents/tools/validator.py"], ["project_agents/"], "IMPLEMENTATION", repo_root=root
            )

    def test_handoff_scope_uses_actual_git_diff_and_rejects_out_of_scope(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()

            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "Test")
            (root / "project_agents").mkdir()
            (root / "project_agents" / "manifest.json").write_text("{}\n", encoding="utf-8")
            git("add", ".")
            git("commit", "-qm", "base")
            base = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", base)
            (root / "project_agents" / "manifest.json").write_text('{"changed": true}\n', encoding="utf-8")
            git("add", ".")
            git("commit", "-qm", "in-scope")
            output = git("rev-parse", "HEAD")
            task = {"scope": ["project_agents/"], "worktree": str(root.resolve()),
                    "exactHead": base, "authoritativeMain": base, "requiredTests": [], "requiredEvidence": []}
            handoff = _handoff(inputHead=base, outputHead=output, filesChanged=["project_agents/manifest.json"])
            _validate_fixture_handoff(handoff, task_manifest=task, repo_root=root)
            evidence_only = _task(
                status="IMPLEMENTATION", taskType="evidence", worktree=str(root.resolve()),
                exactHead=base, authoritativeMain=base, requiredTests=[],
                requiredEvidence=["tests/engineering_orchestrator/test_control_plane_v2.py"],
            )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "cannot contain source changes"):
                control_plane.validate_handoff(handoff, task_manifest=evidence_only, repo_root=root)

            (root / "core").mkdir()
            (root / "core" / "pom.xml").write_text("<project/>\n", encoding="utf-8")
            git("add", ".")
            git("commit", "-qm", "out-of-scope")
            escaped_output = git("rev-parse", "HEAD")
            claimed = _handoff(
                inputHead=base, outputHead=escaped_output,
                filesChanged=["project_agents/manifest.json"],
            )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "outside frozen scope"):
                _validate_fixture_handoff(claimed, task_manifest=task, repo_root=root)

            alias = root.parent / f"{root.name}-alias"
            alias.symlink_to(root, target_is_directory=True)
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "symlinked or relative alias"):
                _validate_fixture_handoff(handoff, task_manifest=task, repo_root=alias)

    def test_required_tests_gate_local_validation_to_source_review(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "Test")
            _write(root / "project_agents" / "manifest.json", "{}\n")
            git("add", ".")
            git("commit", "-qm", "base")
            base = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", base)
            _write(root / "project_agents" / "manifest.json", '{"changed":true}\n')
            git("add", ".")
            git("commit", "-qm", "implementation")
            head = git("rev-parse", "HEAD")
            required = ["unit-suite", "contract-suite"]
            task = {
                "scope": ["project_agents/"], "worktree": str(root.resolve()),
                "requiredTests": required, "exactHead": base, "authoritativeMain": base,
                "requiredEvidence": ["evidence/report.md"],
            }
            baseline = _handoff(
                phase="LOCAL_VALIDATION", nextState="SOURCE_REVIEW",
                inputHead=base, outputHead=head,
                filesChanged=["project_agents/manifest.json"],
                testsExecuted=required,
                testResults=[{"name": name, "status": "PASS"} for name in required],
                claims=[{"claimType": "EXECUTION_EVIDENCE", "statement": "evidence exists",
                         "evidencePointer": "evidence/report.md"}],
            )
            _validate_fixture_handoff(baseline, task_manifest=task, repo_root=root)
            for override in (None, []):
                with self.subTest(required_evidence_override=override):
                    _validate_fixture_handoff(
                        baseline, task_manifest=task, repo_root=root, required_evidence=override
                    )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "required evidence"):
                _validate_fixture_handoff(
                    {**baseline, "claims": [{"claimType": "EXECUTION_EVIDENCE",
                     "statement": "missing required pointer", "evidencePointer": "other.md"}]},
                    task_manifest=task, repo_root=root, required_evidence=[],
                )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "evidence claim"):
                _validate_fixture_handoff(
                    {**baseline, "claims": []}, task_manifest=task, repo_root=root
                )
            for gate in ("ADVERSARIAL_RUNTIME", "SECURITY_DOMAIN_REVIEW"):
                phase = "SOURCE_REVIEW" if gate == "ADVERSARIAL_RUNTIME" else "ADVERSARIAL_RUNTIME"
                with self.subTest(unverified_gate=gate), self.assertRaisesRegex(
                    control_plane.ControlPlaneError, "UNVERIFIED"
                ):
                    _validate_fixture_handoff(
                        {**baseline, "phase": phase, "nextState": gate,
                         "claims": [{"claimType": "UNVERIFIED", "statement": "unverified"}]},
                        task_manifest=task, repo_root=root,
                    )
            for status in ("SKIP", "FAIL", "ERROR"):
                results = [dict(item) for item in baseline["testResults"]]
                results[1]["status"] = status
                with self.subTest(status=status), self.assertRaisesRegex(
                    control_plane.ControlPlaneError, "did not PASS"
                ):
                    _validate_fixture_handoff(
                        {**baseline, "testResults": results}, task_manifest=task, repo_root=root
                    )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "missing from reported results"):
                _validate_fixture_handoff(
                    {**baseline, "testResults": baseline["testResults"][:1]},
                    task_manifest=task, repo_root=root,
                )
            # Failed evidence remains recordable when the handoff does not claim successful advancement.
            _validate_fixture_handoff(
                {**baseline, "nextState": "BLOCKED", "testResults": [
                    {"name": required[0], "status": "PASS"},
                    {"name": required[1], "status": "SKIP"},
                ]},
                task_manifest=task, repo_root=root,
            )

    def test_empty_implementation_rejected_but_status_noop_allowed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "Test")
            _write(root / "project_agents" / "manifest.json", "{}\n")
            git("add", ".")
            git("commit", "-qm", "base")
            head = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", head)
            task = {"scope": ["project_agents/"], "worktree": str(root.resolve()),
                    "exactHead": head, "authoritativeMain": head,
                    "requiredTests": ["suite"], "requiredEvidence": ["tests/engineering_orchestrator/test_control_plane_v2.py"]}
            noop = _handoff(phase="IMPLEMENTATION", nextState="LOCAL_VALIDATION", inputHead=head,
                            outputHead=head, filesChanged=[], testsExecuted=["suite"],
                            testResults=[{"name": "suite", "status": "PASS"}])
            with self.assertRaisesRegex(
                control_plane.ControlPlaneError, "empty implementation"
            ):
                _validate_fixture_handoff(noop, task_manifest=task, repo_root=root)
            status = _handoff(phase="IMPLEMENTATION", nextState="BLOCKED", inputHead=head,
                              outputHead=head, filesChanged=[])
            _validate_fixture_handoff(status, task_manifest=task, repo_root=root)
            recovery_cases = (
                ("BLOCKED", "LOCAL_VALIDATION", "BLOCKED"),
                ("BLOCKED", "SOURCE_REVIEW", "BLOCKED"),
                ("LOCAL_VALIDATION", "SOURCE_REVIEW", "LOCAL_VALIDATION"),
            )
            for phase, target, previous in recovery_cases:
                attack = _handoff(phase=phase, nextState=target, inputHead=head,
                                  outputHead=head, filesChanged=[], testsExecuted=["suite"],
                                  testResults=[{"name": "suite", "status": "PASS"}])
                with self.subTest(phase=phase, target=target), self.assertRaisesRegex(
                    control_plane.ControlPlaneError, "empty implementation"
                ):
                    _validate_fixture_handoff(
                        attack, previous_state=previous, task_manifest=task, repo_root=root
                    )
            mismatch = _handoff(phase="BLOCKED", nextState="LOCAL_VALIDATION",
                                inputHead=head, outputHead=head, filesChanged=[])
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "phase does not match"):
                _validate_fixture_handoff(
                    mismatch, previous_state="IMPLEMENTATION", task_manifest=task, repo_root=root
                )

    def test_blocked_recovery_enforces_complete_task_diff_and_test_gates(self) -> None:
        for attack in ("out_of_scope", "falsified_files", "failed_test"):
            with self.subTest(attack=attack), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                def git(*args: str) -> str:
                    return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
                git("init", "-q")
                git("config", "user.email", "test@example.invalid")
                git("config", "user.name", "Test")
                _write(root / "project_agents" / "file.txt", "base\n")
                git("add", ".")
                git("commit", "-qm", "baseline")
                baseline = git("rev-parse", "HEAD")
                git("update-ref", "refs/remotes/origin/main", baseline)
                if attack == "out_of_scope":
                    _write(root / "core" / "escape.txt", "escape\n")
                else:
                    _write(root / "project_agents" / "file.txt", "changed\n")
                git("add", ".")
                git("commit", "-qm", "candidate")
                output = git("rev-parse", "HEAD")
                files = ["core/escape.txt"] if attack == "out_of_scope" else ["project_agents/file.txt"]
                tests = [{"name": "suite", "status": "FAIL" if attack == "failed_test" else "PASS"}]
                task = {"scope": ["project_agents/"], "worktree": str(root.resolve()),
                        "exactHead": baseline, "authoritativeMain": baseline,
                        "requiredTests": ["suite"]}
                task["requiredEvidence"] = []
                handoff = _handoff(
                    phase="BLOCKED", nextState="SOURCE_REVIEW", inputHead=baseline,
                    outputHead=output, filesChanged=[] if attack == "falsified_files" else files,
                    testsExecuted=["suite"], testResults=tests,
                )
                expected = {"out_of_scope": "outside frozen scope",
                            "falsified_files": "filesChanged does not match",
                            "failed_test": "did not PASS"}[attack]
                with self.assertRaisesRegex(control_plane.ControlPlaneError, expected):
                    _validate_fixture_handoff(
                        handoff, previous_state="BLOCKED", task_manifest=task, repo_root=root
                    )

    def test_input_head_cannot_narrow_authorized_diff_and_must_be_ancestor(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "Test")
            _write(root / "project_agents" / "file.txt", "base\n")
            git("add", ".")
            git("commit", "-qm", "baseline")
            baseline = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", baseline)
            _write(root / "core" / "escape.txt", "escape\n")
            git("add", ".")
            git("commit", "-qm", "hidden out-of-scope commit")
            intermediate = git("rev-parse", "HEAD")
            _write(root / "project_agents" / "file.txt", "candidate\n")
            git("add", ".")
            git("commit", "-qm", "in-scope commit")
            output = git("rev-parse", "HEAD")
            git("branch", "candidate", output)
            task = {"scope": ["project_agents/"], "worktree": str(root.resolve()),
                    "exactHead": baseline, "authoritativeMain": baseline,
                    "requiredTests": ["suite"]}
            task["requiredEvidence"] = []
            passing = {"testsExecuted": ["suite"],
                       "testResults": [{"name": "suite", "status": "PASS"}]}
            hidden = _handoff(phase="BLOCKED", nextState="SOURCE_REVIEW", inputHead=intermediate,
                              outputHead=output, filesChanged=["project_agents/file.txt"], **passing)
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "outside frozen scope"):
                _validate_fixture_handoff(hidden, previous_state="BLOCKED",
                                               task_manifest=task, repo_root=root)
            # A valid commit object on a sibling branch cannot claim the range.
            git("checkout", "-q", "--orphan", "sibling")
            _write(root / "sibling.txt", "sibling\n")
            git("add", ".")
            git("commit", "-qm", "sibling")
            sibling = git("rev-parse", "HEAD")
            git("checkout", "-q", "candidate")
            nonancestor = _handoff(phase="BLOCKED", nextState="SOURCE_REVIEW", inputHead=sibling,
                                  outputHead=output, filesChanged=["project_agents/file.txt"], **passing)
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "inputHead must be an ancestor"):
                _validate_fixture_handoff(nonancestor, previous_state="BLOCKED",
                                               task_manifest=task, repo_root=root)

    def test_candidate_must_descend_from_authoritative_task_baseline(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "Test")
            _write(root / "file.txt", "first\n")
            git("add", ".")
            git("commit", "-qm", "first lineage")
            main = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", main)
            _write(root / "file.txt", "second\n")
            git("commit", "-qam", "first candidate")
            candidate = git("rev-parse", "HEAD")
            git("checkout", "-q", "--orphan", "unrelated")
            _write(root / "other.txt", "unrelated\n")
            git("add", ".")
            git("commit", "-qm", "unrelated baseline")
            unrelated = git("rev-parse", "HEAD")
            git("branch", "candidate", candidate)
            git("checkout", "-q", "candidate")
            task = {"scope": ["/"], "worktree": str(root.resolve()),
                    "exactHead": unrelated, "authoritativeMain": main}
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "does not descend from"):
                _validate_fixture_handoff(
                    _handoff(phase="BLOCKED", nextState="SOURCE_REVIEW", inputHead=main,
                             outputHead=candidate, filesChanged=[]),
                    previous_state="BLOCKED", task_manifest=task, repo_root=root,
                )

    def test_unchanged_candidate_can_be_re_reviewed_with_preserved_test_provenance(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "Test")
            _write(root / "project_agents" / "file.txt", "base\n")
            git("add", ".")
            git("commit", "-qm", "main")
            main = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", main)
            _write(root / "project_agents" / "file.txt", "validated\n")
            git("commit", "-qam", "already validated immutable candidate")
            head = git("rev-parse", "HEAD")
            task = {"scope": ["project_agents/"], "worktree": str(root.resolve()),
                    "exactHead": head, "authoritativeMain": main,
                    "requiredTests": ["suite"], "requiredEvidence": ["tests/engineering_orchestrator/test_control_plane_v2.py"]}
            handoff = _handoff(phase="LOCAL_VALIDATION", nextState="SOURCE_REVIEW",
                               inputHead=head, outputHead=head, filesChanged=[],
                               testsExecuted=["suite"],
                               testResults=[{"name": "suite", "status": "PASS"}])
            _validate_fixture_handoff(handoff, task_manifest=task, repo_root=root)

    def test_required_test_evidence_gates_all_downstream_states(self) -> None:
        for next_state in sorted(control_plane.VALIDATION_GATE_STATES):
            with self.subTest(next_state=next_state), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                def git(*args: str) -> str:
                    return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
                git("init", "-q")
                git("config", "user.email", "test@example.invalid")
                git("config", "user.name", "Test")
                _write(root / "project_agents" / "file.txt", "base\n")
                git("add", ".")
                git("commit", "-qm", "baseline")
                baseline = git("rev-parse", "HEAD")
                git("update-ref", "refs/remotes/origin/main", baseline)
                task = {"scope": ["project_agents/"], "worktree": str(root.resolve()),
                        "exactHead": baseline, "authoritativeMain": baseline,
                        "requiredTests": ["suite"]}
                task["requiredEvidence"] = []
                handoff = _handoff(phase="BLOCKED", nextState=next_state,
                                  inputHead=baseline, outputHead=baseline, filesChanged=[])
                for results, executed in (([], []), ([{"name": "suite", "status": "FAIL"}], ["suite"]),
                                          ([{"name": "suite", "status": "PASS"}], [])):
                    with self.subTest(results=results, executed=executed), self.assertRaises(
                        control_plane.ControlPlaneError
                    ):
                        _validate_fixture_handoff(
                            {**handoff, "testResults": results, "testsExecuted": executed},
                            previous_state="BLOCKED", task_manifest=task, repo_root=root,
                        )

    def test_allowed_file_scope_rejects_empty_or_blank_entries(self) -> None:
        for value in ([], [""], ["  \t"]):
            with self.subTest(value=value), self.assertRaisesRegex(
                control_plane.ControlPlaneError, "allowedFileScope must contain"
            ):
                control_plane.validate_writer_elevation({
                    "authorizedBy": "founder", "reason": "test", "isolatedWorkspace": True,
                    "assignedIssue": 309, "assignedHead": SHA_B, "assignedBranch": "branch",
                    "assignedWorktree": "/tmp/worktree", "allowedFileScope": value,
                    "noPush": True, "noMerge": True, "noAutonomousDispatch": True,
                })
        for value in (None, "project_agents/", 7):
            with self.subTest(value=value), self.assertRaises(control_plane.ControlPlaneError):
                control_plane.validate_writer_elevation({
                    "authorizedBy": "founder", "reason": "test", "isolatedWorkspace": True,
                    "assignedIssue": 309, "assignedHead": SHA_B, "assignedBranch": "branch",
                    "assignedWorktree": "/tmp/worktree", "allowedFileScope": value,
                    "noPush": True, "noMerge": True, "noAutonomousDispatch": True,
                })

    def test_malformed_scope_paths_rejected_by_runtime_and_schema(self) -> None:
        import jsonschema  # type: ignore

        schema = json.loads((REPO_ROOT / "project_agents/schemas/task_manifest.schema.json").read_text())
        validator = jsonschema.Draft202012Validator(schema)
        malformed = ["../core/", "/etc/passwd", "a\\b", "a//b", ".", "./a",
                     "a/../b", "a\x00b", " a", "a "]
        for path in malformed:
            with self.subTest(path=path):
                self.assertFalse(validator.is_valid(_task(scope=[path])))
                with self.assertRaises(control_plane.ControlPlaneError):
                    control_plane.validate_task_manifest(_task(scope=[path]))
                with self.assertRaises(control_plane.ControlPlaneError):
                    control_plane.validate_writer_elevation({
                        "authorizedBy": "founder", "reason": "test", "isolatedWorkspace": True,
                        "assignedIssue": 309, "assignedHead": SHA_B, "assignedBranch": "branch",
                        "assignedWorktree": "/tmp/worktree", "allowedFileScope": [path],
                        "noPush": True, "noMerge": True, "noAutonomousDispatch": True,
                    })
        self.assertTrue(validator.is_valid(_task(scope=["project_agents/"])))
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "project_agents").write_text("file", encoding="utf-8")
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "outside frozen scope"):
                control_plane.assert_write_paths_in_scope(
                    ["project_agents"], ["project_agents/"], "IMPLEMENTATION", repo_root=root
                )

    def test_handoff_rejects_spoofed_main_and_test_result_extras(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "Test")
            _write(root / "project_agents/file", "base\n")
            git("add", ".")
            git("commit", "-qm", "main")
            main = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", main)
            _write(root / "project_agents/file", "changed\n")
            git("commit", "-qam", "candidate")
            head = git("rev-parse", "HEAD")
            task = {"scope": ["project_agents/"], "worktree": str(root.resolve()),
                    "exactHead": main, "authoritativeMain": main, "requiredTests": [],
                    "requiredEvidence": []}
            handoff = _handoff(phase="IMPLEMENTATION", nextState="LOCAL_VALIDATION",
                               inputHead=main, outputHead=head,
                               filesChanged=["project_agents/file"])
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "unsupported fields"):
                _validate_fixture_handoff(
                    {**handoff, "nextState": "BLOCKED",
                     "testResults": [{"name": "x", "status": "PASS", "extra": True}]},
                    task_manifest=task, repo_root=root,
                )
            forged = dict(task, authoritativeMain=head)
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "trusted origin/main"):
                _validate_fixture_handoff(handoff, task_manifest=forged, repo_root=root)
            _write(root / "core/uncommitted", "dirty")
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "worktree must be clean"):
                _validate_fixture_handoff(handoff, task_manifest=task, repo_root=root)

    def test_spoofed_exact_head_cannot_hide_prior_out_of_scope_commit(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "Test")
            _write(root / "project_agents/file", "base\n")
            git("add", ".")
            git("commit", "-qm", "main")
            main = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", main)
            _write(root / "core/escape", "hidden\n")
            git("add", ".")
            git("commit", "-qm", "out of scope before task baseline")
            forged_baseline = git("rev-parse", "HEAD")
            _write(root / "project_agents/file", "candidate\n")
            git("commit", "-qam", "in scope")
            output = git("rev-parse", "HEAD")
            task = {"scope": ["project_agents/"], "worktree": str(root.resolve()),
                    "exactHead": forged_baseline, "authoritativeMain": main,
                    "requiredTests": [], "requiredEvidence": []}
            handoff = _handoff(phase="IMPLEMENTATION", nextState="LOCAL_VALIDATION",
                               inputHead=forged_baseline, outputHead=output,
                               filesChanged=["project_agents/file"])
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "outside frozen scope"):
                _validate_fixture_handoff(handoff, task_manifest=task, repo_root=root)

        try:
            jsonschema = _require_jsonschema()
        except RuntimeError as exc:
            self.fail(str(exc))

            schema = json.loads(
                (REPO_ROOT / "project_agents" / "schemas" / "task_manifest.schema.json").read_text(
                    encoding="utf-8"
                )
            )
            validator = jsonschema.Draft202012Validator(schema)
            for value in ([], [""], [" \t"], None, "project_agents/", 7,
                          ["../core/"], ["/etc/passwd"], ["project_agents\\evil"],
                          ["project_agents//bad"], ["."], ["./project_agents/"],
                          ["project_agents/\x00evil"], ["  project_agents/  "]):
                with self.subTest(schema_value=value):
                    payload = _task(
                        writerTool="antigravity",
                        verifierTool="chatgpt-github",
                        status="IMPLEMENTATION",
                        exactHead=SHA_B,
                        issueNumber=309,
                        writerElevation={
                            "authorizedBy": "founder", "reason": "test", "isolatedWorkspace": True,
                            "assignedIssue": 309, "assignedHead": SHA_B,
                            "assignedBranch": "feature/control-plane-v2",
                            "assignedWorktree": "/tmp/worktree", "allowedFileScope": value,
                            "noPush": True, "noMerge": True, "noAutonomousDispatch": True,
                        },
                    )
                    self.assertFalse(validator.is_valid(payload))

    def test_test_runner_fails_when_mandatory_suite_skips(self) -> None:
        class Result:
            skipped = [("test", "reason")]
            def wasSuccessful(self):
                return True
        with mock.patch.object(run_tests.unittest.defaultTestLoader, "discover", return_value=object()), \
             mock.patch.object(run_tests.unittest, "TextTestRunner") as runner:
            runner.return_value.run.return_value = Result()
            self.assertEqual(run_tests.main(), 1)

    def test_missing_jsonschema_dependency_is_a_test_failure(self) -> None:
        real_import = __import__
        def without_jsonschema(name, *args, **kwargs):
            if name == "jsonschema":
                raise ImportError("simulated missing dependency")
            return real_import(name, *args, **kwargs)
        with mock.patch("builtins.__import__", side_effect=without_jsonschema):
            with self.assertRaisesRegex(RuntimeError, "mandatory JSON Schema test dependency"):
                _require_jsonschema()


class AgentPackSafetyTests(unittest.TestCase):
    def test_sync_validate_sync_zero_second_diff(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            first = {
                path.relative_to(root).as_posix(): path.read_bytes()
                for path in root.rglob("*")
                if path.is_file() and not path.is_symlink()
            }
            self.assertEqual(agent_pack.validate_agent_pack(root), [])
            self.assertTrue((root / ".agents" / "skills" / "demo_skill" / "SKILL.md").is_file())
            self.assertTrue((root / "skills" / "demo_skill" / "SKILL.md").is_file())
            self.assertFalse((root / ".cursor" / "skills").exists())
            agent_pack.sync_agent_pack(root)
            second = {
                path.relative_to(root).as_posix(): path.read_bytes()
                for path in root.rglob("*")
                if path.is_file() and not path.is_symlink()
            }
            self.assertEqual(first, second)

    def test_generated_tampering_detected_then_restored(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            adapter = root / ".cursor" / "agents" / "demo-agent.md"
            original = adapter.read_text(encoding="utf-8")
            adapter.write_text(original + "\n# tampered\n", encoding="utf-8")
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(any("adapter drift" in item for item in errors), errors)
            agent_pack.sync_agent_pack(root)
            self.assertEqual(agent_pack.validate_agent_pack(root), [])
            self.assertEqual(adapter.read_text(encoding="utf-8"), original)

    def test_unknown_adapter_is_not_deleted(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            unknown = root / ".cursor" / "agents" / "manual-notes.md"
            unknown.write_text("# manually maintained\n", encoding="utf-8")
            agent_pack.sync_agent_pack(root)
            self.assertTrue(unknown.is_file())
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(any("unowned adapter requires review" in item for item in errors), errors)

    def test_unknown_root_skill_is_not_deleted(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            unknown = root / "skills" / "manual_review_skill" / "SKILL.md"
            _write(unknown, "# manually maintained skill\n")
            agent_pack.sync_agent_pack(root)
            self.assertTrue(unknown.is_file())
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(
                any("unowned" in item and "requires review" in item for item in errors),
                errors,
            )

    def test_proven_generated_leftovers_are_pruned(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            leftover_adapter = root / ".cursor" / "agents" / "retired-agent.md"
            leftover_adapter.write_text(
                "<!-- generated from project_agents/canonical/p0/retired-agent.md sha256:"
                + ("a" * 64)
                + " -->\n# retired\n",
                encoding="utf-8",
            )
            leftover_skill = root / "skills" / "retired_skill" / "SKILL.md"
            leftover_native = root / ".agents" / "skills" / "retired_skill" / "SKILL.md"
            marker = (
                "<!-- generated from project_agents/skills/retired_skill/SKILL.md sha256:"
                + ("b" * 64)
                + " -->\n# retired\n"
            )
            _write(leftover_skill, marker)
            _write(leftover_native, marker)
            agent_pack.sync_agent_pack(root)
            self.assertFalse(leftover_adapter.exists())
            self.assertFalse(leftover_skill.exists())
            self.assertFalse(leftover_native.exists())
            self.assertEqual(agent_pack.validate_agent_pack(root), [])

    def test_symlink_adapters_are_not_followed_for_deletion(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            target = root / "outside.txt"
            target.write_text("do not delete me\n", encoding="utf-8")
            link = root / ".cursor" / "agents" / "outside-link.md"
            os.symlink(target, link)
            agent_pack.sync_agent_pack(root)
            self.assertTrue(link.is_symlink())
            self.assertEqual(target.read_text(encoding="utf-8"), "do not delete me\n")
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(any("symlink not deleted" in item for item in errors), errors)

    def test_path_traversal_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            owned = root / ".cursor" / "agents"
            owned.mkdir(parents=True)
            with self.assertRaises(agent_pack.AgentPackError):
                agent_pack.owned_path(owned, "../AGENTS.md", agent_pack.AGENT_NAME_RE, "adapter")
            with self.assertRaises(agent_pack.AgentPackError):
                agent_pack.assert_safe_name("../AGENTS.md", agent_pack.AGENT_NAME_RE, "agent")

    def test_root_agents_symlink_in_fixture(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            self.assertTrue((root / "AGENTS.md").is_symlink())
            self.assertEqual(agent_pack.validate_agent_pack(root), [])


class RepositoryGovernanceTests(unittest.TestCase):
    def test_current_repo_pack_and_symlink(self) -> None:
        errors = agent_pack.validate_agent_pack(REPO_ROOT)
        self.assertEqual(errors, [], errors)
        self.assertTrue((REPO_ROOT / "AGENTS.md").is_symlink())
        self.assertEqual(
            os.readlink(REPO_ROOT / "AGENTS.md"),
            "project_documentation/AGENTS.md",
        )

    def test_ci_filter_includes_root_skills(self) -> None:
        text = (REPO_ROOT / ".github" / "workflows" / "platform-ci.yml").read_text(encoding="utf-8")
        self.assertIn("|skills/)", text)
        self.assertIn(".agents/skills/", text)
        self.assertIn("project_agents/", text)
        self.assertIn(".cursor/agents/", text)
        self.assertIn(".agents/agents/", text)
        self.assertIn(".codex/agents/", text)
        self.assertIn("python3 project_agents/tools/validate_agents.py", text)

    def test_task_schema_uses_writer_tool_names(self) -> None:
        schema = json.loads(
            (REPO_ROOT / "project_agents" / "schemas" / "task_manifest.schema.json").read_text(
                encoding="utf-8"
            )
        )
        self.assertIn("writerTool", schema["properties"])
        self.assertIn("verifierTool", schema["properties"])
        self.assertNotIn("writer", schema["properties"])
        self.assertNotIn("verifier", schema["properties"])
        self.assertNotIn("state", schema["properties"])

    def test_no_hardcoded_inventory_policy_in_validator(self) -> None:
        source = (TOOLS / "agent_pack.py").read_text(encoding="utf-8") + (
            TOOLS / "validate_agents.py"
        ).read_text(encoding="utf-8")
        self.assertNotIn("len(manifest) == 27", source)
        self.assertNotIn("len(manifest) == 33", source)
        self.assertNotIn("len(manifest) == 34", source)
        self.assertNotIn("P0=12", source)
        self.assertNotIn("P1=15", source)
        self.assertNotIn("P1=21", source)
        self.assertNotIn("P1=22", source)


class ToolAuthorityTests(unittest.TestCase):
    def test_effective_verifier_and_gatekeeper_status_capability_and_role_are_enforced(self) -> None:
        import copy

        base = control_plane.load_tool_authority()
        cases = (
            ("verifier", "status", "prohibited"),
            ("verifier", "status", "suspended"),
            ("verifier", "mayVerify", False),
            ("verifier", "roles", ["writer"]),
            ("gatekeeper", "status", "prohibited"),
            ("gatekeeper", "status", "suspended"),
            ("gatekeeper", "mayCertify", False),
            ("gatekeeper", "roles", ["writer"]),
        )
        for kind, key, value in cases:
            with self.subTest(kind=kind, key=key, value=value):
                authority = copy.deepcopy(base)
                tool_id = "chatgpt-github" if kind == "verifier" else "founder"
                authority["tools"][tool_id][key] = value
                with self.assertRaises(control_plane.ControlPlaneError):
                    control_plane.assert_legal_tool_roles(
                        writer_tool="cursor-cli", verifier_tool="chatgpt-github",
                        gatekeeper="founder", status="IMPLEMENTATION", authority=authority,
                    )

    def test_structural_handoff_binds_assigned_branch_to_actual_checkout(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = _git_repo(root)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("checkout", "-qb", "feature/actual")
            _write(root / "src/candidate.txt", "candidate\n")
            git("add", ".")
            git("commit", "-qm", "candidate")
            candidate = git("rev-parse", "HEAD")
            task = _public_task(root, base, "feature/claimed", "IMPLEMENTATION")
            handoff = _public_handoff(
                task, "IMPLEMENTATION", "LOCAL_VALIDATION", base, candidate,
                ["src/candidate.txt"],
            )
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "branch"):
                control_plane.validate_handoff(handoff, task_manifest=task, repo_root=root)

    def test_antigravity_symlinked_worktree_admission_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            real = Path(tmp) / "real"
            alias = Path(tmp) / "alias"
            real.mkdir()
            alias.symlink_to(real, target_is_directory=True)
            elevation = {
                "authorizedBy": "founder", "reason": "issue assignment",
                "isolatedWorkspace": True, "assignedIssue": 309,
                "assignedHead": SHA_B, "assignedBranch": "feature/control-plane-v2",
                "assignedWorktree": str(alias), "allowedFileScope": ["project_agents/"],
                "noPush": True, "noMerge": True, "noAutonomousDispatch": True,
            }
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "canonical path"):
                control_plane.validate_task_manifest(
                    _task(writerTool="antigravity", status="IMPLEMENTATION", exactHead=SHA_B,
                          issueNumber=309, worktree=str(alias), writerElevation=elevation),
                    observed_main=SHA_A, observed_head=SHA_B,
                    observed_branch="feature/control-plane-v2", observed_worktree=str(alias),
                )

    def test_prohibited_cursor_cloud_writer_rejected(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError) as ctx:
            control_plane.validate_task_manifest(_task(writerTool="cursor-cloud"))
        self.assertIn("prohibited", str(ctx.exception).lower())

    def test_illegal_writer_verifier_pairing_rejected(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(
                _task(writerTool="cursor-cli", verifierTool="cursor-cli")
            )
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(
                _task(writerTool="cursor-cli", verifierTool="github-copilot")
            )

    def test_writer_self_certification_as_gatekeeper_rejected(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(
                _task(
                    writerTool="cursor-cli",
                    verifierTool="chatgpt-github",
                    gatekeeper="cursor-cli",
                    status="MERGE_READY",
                    exactHead=SHA_B,
                    scope=["project_agents/"],
                    requiredEvidence=["tests/engineering_orchestrator/test_control_plane_v2.py"],
                )
            )

    def test_authorized_cursor_cli_writer_accepted(self) -> None:
        control_plane.validate_task_manifest(
            _task(writerTool="cursor-cli", verifierTool="antigravity", gatekeeper="founder")
        )

    def test_default_cursor_cli_rejects_unexpected_elevation(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError) as ctx:
            control_plane.validate_task_manifest(
                _task(
                    writerTool="cursor-cli",
                    writerElevation={
                        "authorizedBy": "founder",
                        "reason": "unnecessary",
                        "isolatedWorkspace": True,
                    },
                )
            )
        self.assertIn("must not include writerElevation", str(ctx.exception))

    def test_antigravity_writer_without_assignment_rejected(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError) as ctx:
            control_plane.validate_task_manifest(_task(writerTool="antigravity", status="IMPLEMENTATION", exactHead=SHA_B))
        self.assertIn("writerElevation", str(ctx.exception))

    def test_antigravity_self_review_rejected(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError) as ctx:
            control_plane.validate_task_manifest(
                _task(
                    writerTool="antigravity",
                    verifierTool="antigravity",
                    status="IMPLEMENTATION",
                    exactHead=SHA_B,
                    issueNumber=309,
                    writerElevation={
                        "authorizedBy": "founder",
                        "reason": "explicit issue assignment",
                        "isolatedWorkspace": True,
                        "assignedIssue": 309,
                        "assignedHead": SHA_B,
                        "assignedBranch": "feature/control-plane-v2",
                        "assignedWorktree": "/tmp/worktree",
                        "allowedFileScope": ["project_agents/"],
                        "noPush": True,
                        "noMerge": True,
                        "noAutonomousDispatch": True,
                    },
                )
            )
        self.assertIn("cannot verify", str(ctx.exception).lower())

    def test_antigravity_explicit_issue_bound_writer_accepted(self) -> None:
        elevation = {
            "authorizedBy": "founder", "reason": "Issue 309 assignment",
            "isolatedWorkspace": True, "assignedIssue": 309,
            "assignedHead": SHA_B, "assignedBranch": "feature/control-plane-v2",
            "assignedWorktree": "/tmp/worktree", "allowedFileScope": ["project_agents/"],
            "noPush": True, "noMerge": True, "noAutonomousDispatch": True,
        }
        control_plane.validate_task_manifest(_task(
            writerTool="antigravity", verifierTool="chatgpt-github",
            status="IMPLEMENTATION", exactHead=SHA_B, issueNumber=309,
            writerElevation=elevation,
        ), observed_main=SHA_A, observed_head=SHA_B,
           observed_branch="feature/control-plane-v2", observed_worktree="/tmp/worktree")

    def test_antigravity_requires_observed_checkout_before_authorization(self) -> None:
        elevation = {
            "authorizedBy": "founder", "reason": "Issue 309 assignment",
            "isolatedWorkspace": True, "assignedIssue": 309,
            "assignedHead": SHA_B, "assignedBranch": "feature/control-plane-v2",
            "assignedWorktree": "/tmp/worktree", "allowedFileScope": ["project_agents/"],
            "noPush": True, "noMerge": True, "noAutonomousDispatch": True,
        }
        with self.assertRaisesRegex(control_plane.ControlPlaneError, "requires observed authoritativeMain"):
            control_plane.validate_task_manifest(_task(
                writerTool="antigravity", verifierTool="chatgpt-github",
                status="IMPLEMENTATION", exactHead=SHA_B, issueNumber=309,
                writerElevation=elevation,
            ))

    def test_antigravity_issue_scope_and_authority_mismatches_fail_closed(self) -> None:
        elevation = {
            "authorizedBy": "founder", "reason": "Issue 309 assignment",
            "isolatedWorkspace": True, "assignedIssue": 309,
            "assignedHead": SHA_B, "assignedBranch": "feature/control-plane-v2",
            "assignedWorktree": "/tmp/worktree", "allowedFileScope": ["project_agents/"],
            "noPush": True, "noMerge": True, "noAutonomousDispatch": True,
        }
        for case in (
            {"issueNumber": 310},
            {"branch": "other-branch"},
            {"worktree": "/tmp/other"},
            {"scope": ["project_documentation/"]},
            {"exactHead": SHA_C},
            {"writerElevation": {**elevation, "noPush": False}},
            {"writerElevation": {**elevation, "authorizedBy": "antigravity"}},
        ):
            with self.subTest(case=case), self.assertRaises(control_plane.ControlPlaneError):
                manifest = _task(
                    writerTool="antigravity", verifierTool="chatgpt-github",
                    status="IMPLEMENTATION", exactHead=SHA_B, issueNumber=309,
                    writerElevation=elevation,
                )
                manifest.update(case)
                control_plane.validate_task_manifest(manifest)

    def test_authorized_codex_writer_accepted(self) -> None:
        control_plane.validate_task_manifest(
            _task(writerTool="codex", verifierTool="antigravity", gatekeeper="founder")
        )

    def test_all_writer_families_require_distinct_independent_reviewer(self) -> None:
        authority = control_plane.load_tool_authority()
        writers = authority["legalCombinations"]["writerTools"]
        verifiers = authority["legalCombinations"]["verifierTools"]
        import jsonschema
        schema = json.loads((REPO_ROOT / "project_agents/schemas/task_manifest.schema.json").read_text(encoding="utf-8"))
        validator = jsonschema.Draft202012Validator(schema)
        elevation = {
            "authorizedBy": "founder", "reason": "Issue 364 assignment",
            "isolatedWorkspace": True, "assignedIssue": 309, "assignedHead": SHA_B,
            "assignedBranch": "feature/issue-364", "assignedWorktree": "/tmp/issue-364",
            "allowedFileScope": ["project_agents/"], "noPush": True,
            "noMerge": True, "noAutonomousDispatch": True,
        }
        for writer in writers:
            for verifier in verifiers:
                if writer == verifier:
                    with self.subTest(writer=writer, verifier=verifier), self.assertRaisesRegex(
                        control_plane.ControlPlaneError, "distinct|own writes"
                    ):
                        control_plane.assert_legal_tool_roles(
                            writer_tool=writer, verifier_tool=verifier,
                            gatekeeper="founder" if writer == "chatgpt-github" else "chatgpt-github",
                            status="IMPLEMENTATION",
                            writer_elevation=(
                                {"authorizedBy": "founder", "reason": "Issue 364 assignment",
                                 "isolatedWorkspace": True, "assignedIssue": 364,
                                 "assignedHead": SHA_B, "assignedBranch": "feature/issue-364",
                                 "assignedWorktree": "/tmp/issue-364", "allowedFileScope": ["project_agents/"],
                                 "noPush": True, "noMerge": True, "noAutonomousDispatch": True}
                                if writer == "antigravity" else None
                            ),
                        )
                    invalid_payload = _task(
                        writerTool=writer, verifierTool=writer,
                        gatekeeper="founder" if writer == "chatgpt-github" else "chatgpt-github",
                        **({"issueNumber": 309, "writerElevation": elevation} if writer == "antigravity" else {}),
                    )
                    with self.assertRaises(jsonschema.ValidationError):
                        validator.validate(invalid_payload)
                    continue
                with self.subTest(writer=writer, verifier=verifier):
                    payload = _task(
                        writerTool=writer, verifierTool=verifier,
                        gatekeeper="founder" if writer == "chatgpt-github" else "chatgpt-github",
                        **({"issueNumber": 309, "writerElevation": elevation} if writer == "antigravity" else {}),
                    )
                    validator.validate(payload)
                    control_plane.assert_legal_tool_roles(
                        writer_tool=writer, verifier_tool=verifier,
                        gatekeeper="founder" if writer == "chatgpt-github" else "chatgpt-github",
                        status="IMPLEMENTATION",
                        writer_elevation=(
                            {"authorizedBy": "founder", "reason": "Issue 364 assignment",
                             "isolatedWorkspace": True, "assignedIssue": 364,
                             "assignedHead": SHA_B, "assignedBranch": "feature/issue-364",
                             "assignedWorktree": "/tmp/issue-364", "allowedFileScope": ["project_agents/"],
                             "noPush": True, "noMerge": True, "noAutonomousDispatch": True}
                            if writer == "antigravity" else None
                        ),
                    )

    def test_chatgpt_writer_requires_independent_review_and_founder_gatekeeper(self) -> None:
        control_plane.validate_task_manifest(
            _task(writerTool="chatgpt-github", verifierTool="codex", gatekeeper="founder")
        )
        with self.assertRaisesRegex(control_plane.ControlPlaneError, "Founder as gatekeeper"):
            control_plane.validate_task_manifest(
                _task(writerTool="chatgpt-github", verifierTool="codex", gatekeeper="chatgpt-github")
            )
        with self.assertRaisesRegex(control_plane.ControlPlaneError, "distinct"):
            control_plane.validate_task_manifest(
                _task(writerTool="chatgpt-github", verifierTool="chatgpt-github", gatekeeper="founder")
            )

    def test_codex_rejects_writer_elevation(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError) as ctx:
            control_plane.validate_task_manifest(
                _task(
                    writerTool="codex",
                    verifierTool="antigravity",
                    gatekeeper="chatgpt-github",
                    writerElevation={
                        "authorizedBy": "founder",
                        "reason": "unnecessary",
                        "isolatedWorkspace": True,
                    },
                )
            )
        self.assertIn("must not include writerElevation", str(ctx.exception))

    def test_codex_writer_plus_codex_verifier_rejected(self) -> None:
        with self.assertRaisesRegex(control_plane.ControlPlaneError, "distinct"):
            control_plane.validate_task_manifest(
                _task(writerTool="codex", verifierTool="codex")
            )

    def test_codex_writer_plus_codex_gatekeeper_rejected(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError) as ctx:
            control_plane.validate_task_manifest(
                _task(writerTool="codex", verifierTool="antigravity", gatekeeper="codex")
            )
        self.assertIn("prohibited", str(ctx.exception).lower())

    def test_cursor_and_codex_cannot_both_own_one_manifest(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError):
            control_plane.validate_task_manifest(
                _task(writerTool=["cursor-cli", "codex"])
            )

    def test_cursor_cloud_elevation_rejected(self) -> None:
        elevation = {
            "authorizedBy": "founder", "reason": "attempt to elevate prohibited cloud writer",
            "isolatedWorkspace": True, "assignedIssue": 309, "assignedHead": SHA_B,
            "assignedBranch": "feature/control-plane-v2", "assignedWorktree": "/tmp/worktree",
            "allowedFileScope": ["project_agents/"], "noPush": True,
            "noMerge": True, "noAutonomousDispatch": True,
        }
        for manifest in (
            _task(writerTool="cursor-cloud"),
            _task(writerTool="cursor-cloud", writerElevation=elevation),
        ):
            with self.subTest(elevation="writerElevation" in manifest), self.assertRaises(
                control_plane.ControlPlaneError
            ):
                control_plane.validate_task_manifest(manifest)

        authority = control_plane.load_tool_authority()
        self.assertFalse(authority["tools"]["cursor-cloud"]["mayWriteProductCode"])
        self.assertNotIn("writer", authority["tools"]["cursor-cloud"]["roles"])
        self.assertIn("cursor-cloud", authority["legalCombinations"]["neverWriterTools"])
        self.assertIn("cursor-cloud", authority["legalCombinations"]["prohibitedWriterTools"])
        with self.assertRaisesRegex(control_plane.ControlPlaneError, "prohibited"):
            control_plane.assert_legal_tool_roles(
                writer_tool="cursor-cloud", verifier_tool="codex", gatekeeper="founder",
                status="IMPLEMENTATION", writer_elevation=elevation, authority=authority,
            )

    def test_cursor_cloud_capability_drift_fails_closed_at_authority_load(self) -> None:
        authority = control_plane.load_tool_authority()
        authority["tools"]["cursor-cloud"]["mayWriteProductCode"] = True
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "tool_authority.json"
            path.write_text(json.dumps(authority), encoding="utf-8")
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "restricted tool"):
                control_plane.load_tool_authority(path)

        authority["tools"]["cursor-cloud"]["mayWriteProductCode"] = False
        authority["tools"]["cursor-cloud"]["roles"] = ["writer"]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "tool_authority.json"
            path.write_text(json.dumps(authority), encoding="utf-8")
            with self.assertRaisesRegex(control_plane.ControlPlaneError, "restricted tool"):
                control_plane.load_tool_authority(path)

    def test_github_copilot_elevation_rejected(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError) as ctx:
            control_plane.validate_task_manifest(
                _task(
                    writerTool="github-copilot",
                    writerElevation={
                        "authorizedBy": "founder",
                        "reason": "attempt to elevate copilot",
                        "isolatedWorkspace": True,
                    },
                )
            )
        self.assertIn("prohibited", str(ctx.exception).lower())

    def test_writer_equals_verifier_fails(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError) as ctx:
            control_plane.validate_task_manifest(
                _task(
                    writerTool="codex",
                    verifierTool="codex",
                    gatekeeper="founder",
                )
            )
        self.assertIn("distinct", str(ctx.exception).lower())

    def test_writer_equals_gatekeeper_fails(self) -> None:
        with self.assertRaises(control_plane.ControlPlaneError) as ctx:
            control_plane.validate_task_manifest(
                _task(
                    writerTool="codex",
                    verifierTool="antigravity",
                    gatekeeper="codex",
                )
            )
        message = str(ctx.exception).lower()
        self.assertTrue(
            "gatekeeper" in message or "self-certify" in message or "authorized gatekeeper" in message,
            message,
        )

    def test_antigravity_read_only_and_codex_mode_derived_renderers(self) -> None:
        write_entry = {
            "name": "platform-minimal-change-engineer",
            "description": "demo",
            "mode": "write",
            "tier": "P0",
        }
        body = "# demo\n"
        sha = "a" * 64
        canonical = REPO_ROOT / "project_agents" / "canonical" / "p0" / "platform-minimal-change-engineer.md"
        agy = agent_pack.render_antigravity(write_entry, body, sha, canonical, REPO_ROOT)
        self.assertNotIn("replace_file_content", agy.split("---", 2)[1])
        codex_write = agent_pack.render_codex(write_entry, body, sha, canonical, REPO_ROOT)
        self.assertIn('sandbox_mode = "workspace-write"', codex_write)
        self.assertNotIn("danger-full-access", codex_write)
        self.assertIn("operate only in the assigned worktree and task scope", codex_write)
        self.assertIn("do not merge, certify, self-verify", codex_write)

        read_entry = dict(write_entry, mode="read")
        codex_read = agent_pack.render_codex(read_entry, body, sha, canonical, REPO_ROOT)
        self.assertIn('sandbox_mode = "read-only"', codex_read)
        self.assertNotIn("workspace-write", codex_read)

    def test_duplicate_required_skill_rejected(self) -> None:
        with self.assertRaises(agent_pack.AgentPackError) as ctx:
            agent_pack.assert_unique_skill_list(
                ["evidence_bundle", "evidence_bundle"],
                "demo requiredSkills",
            )
        self.assertIn("duplicate", str(ctx.exception).lower())

    def test_duplicate_conditional_skill_rejected(self) -> None:
        with self.assertRaises(agent_pack.AgentPackError) as ctx:
            agent_pack.assert_unique_skill_list(
                ["kafka", "kafka"],
                "demo conditionalSkills",
            )
        self.assertIn("duplicate", str(ctx.exception).lower())

    def test_unknown_skill_in_matrix_fails_pack_validation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            matrix_path = root / "project_agents" / "skills" / "agent_skill_matrix.json"
            matrix = json.loads(matrix_path.read_text(encoding="utf-8"))
            matrix["demo-agent"]["requiredSkills"] = ["demo_skill", "not_a_real_skill"]
            matrix_path.write_text(json.dumps(matrix, indent=2) + "\n", encoding="utf-8")
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(
                any("unknown skill" in item for item in errors),
                errors,
            )

    def test_canonical_agent_matrix_skill_mismatch_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            matrix_path = root / "project_agents" / "skills" / "agent_skill_matrix.json"
            matrix = json.loads(matrix_path.read_text(encoding="utf-8"))
            matrix["demo-agent"]["requiredSkills"] = ["demo_conditional_skill"]
            matrix["demo-agent"]["conditionalSkills"] = ["demo_skill"]
            matrix_path.write_text(json.dumps(matrix, indent=2) + "\n", encoding="utf-8")
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(
                any("mismatch between canonical agent and matrix" in item for item in errors),
                errors,
            )

    def test_missing_codex_adapter_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            codex = root / ".codex" / "agents" / "demo-agent.toml"
            self.assertTrue(codex.is_file())
            codex.unlink()
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(
                any("missing Codex adapter" in item or "missing adapters" in item for item in errors),
                errors,
            )

    def test_adapter_drift_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            adapter = root / ".cursor" / "agents" / "demo-agent.md"
            adapter.write_text(adapter.read_text(encoding="utf-8") + "\n# drift\n", encoding="utf-8")
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(any("adapter drift" in item for item in errors), errors)

    def test_skill_mirror_drift_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            mirror = root / "skills" / "demo_skill" / "SKILL.md"
            mirror.write_text(mirror.read_text(encoding="utf-8") + "\n# drift\n", encoding="utf-8")
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(
                any("generated skill drift" in item for item in errors),
                errors,
            )

    def test_tool_authority_source_present_and_cursor_cloud_prohibited(self) -> None:
        authority = control_plane.load_tool_authority()
        self.assertEqual(authority["tools"]["cursor-cloud"]["status"], "prohibited")
        self.assertFalse(authority["tools"]["cursor-cloud"]["mayWriteProductCode"])
        self.assertNotIn("writer", authority["tools"]["cursor-cloud"]["roles"])
        self.assertIn("cursor-cli", authority["legalCombinations"]["defaultWriterTools"])
        self.assertIn("cursor-cli", authority["legalCombinations"]["writerTools"])
        self.assertNotIn("cursor-cloud", authority["legalCombinations"]["writerTools"])
        self.assertEqual(authority["legalCombinations"]["exceptionalWriterTools"], ["antigravity"])
        self.assertEqual(
            set(authority["legalCombinations"]["writerTools"]),
            {"cursor-cli", "codex", "antigravity", "chatgpt-github"},
        )
        self.assertEqual(
            set(authority["legalCombinations"]["verifierTools"]),
            {"cursor-cli", "codex", "antigravity", "chatgpt-github"},
        )
        self.assertIn("codex", authority["legalCombinations"]["writerTools"])
        self.assertIn("chatgpt-github", authority["legalCombinations"]["writerTools"])
        self.assertIn("antigravity", authority["legalCombinations"]["writerTools"])
        self.assertEqual(authority["tools"]["codex"]["status"], "authorized")
        self.assertIn("independent verifier of other tool families' candidates", authority["tools"]["codex"]["notes"])
        self.assertIn("cannot verify or certify its own candidate", authority["tools"]["codex"]["notes"])
        self.assertNotIn("codex", authority["legalCombinations"]["neverWriterTools"])
        self.assertNotIn("codex", authority["legalCombinations"]["prohibitedWriterTools"])
        self.assertIn("cursor-cloud", authority["legalCombinations"]["neverWriterTools"])
        self.assertIn("github-copilot", authority["legalCombinations"]["neverWriterTools"])
        self.assertTrue(authority["tools"]["antigravity"]["mayWriteProductCode"])
        self.assertFalse(authority["tools"]["antigravity"]["mayCertify"])
        self.assertTrue(authority["tools"]["codex"]["mayWriteProductCode"])
        self.assertFalse(authority["tools"]["codex"]["mayCertify"])
        self.assertEqual(
            authority["tools"]["antigravity"]["defaultGeneratedCapability"], "read-only"
        )
        self.assertEqual(authority["tools"]["codex"]["readAgentSandboxMode"], "read-only")
        self.assertEqual(
            authority["tools"]["codex"]["writeAgentSandboxMode"], "workspace-write"
        )
        self.assertEqual(
            set(authority["tools"]["codex"]["clientInterfaces"]),
            {"codex-cli", "chatgpt-desktop-codex-mode"},
        )
        self.assertIn("auditor", authority["tools"]["antigravity"]["roles"])
        self.assertIn("certification_gate", authority["tools"]["antigravity"]["roles"])
        self.assertEqual(set(authority["tools"]["cursor-cli"]["roles"]), {"writer", "verifier"})
        self.assertTrue(authority["tools"]["cursor-cli"]["mayWriteProductCode"])
        self.assertTrue(authority["tools"]["cursor-cli"]["defaultWriter"])
        self.assertFalse(authority["tools"]["cursor-cli"]["mayMerge"])
        self.assertFalse(authority["tools"]["cursor-cli"]["mayCertify"])
        self.assertIn("writer", authority["tools"]["codex"]["roles"])
        self.assertFalse(authority["tools"]["codex"]["defaultWriter"])
        self.assertFalse(authority["tools"]["codex"]["mayMerge"])
        self.assertTrue(authority["tools"]["chatgpt-github"]["mayWriteProductCode"])
        self.assertTrue(authority["tools"]["chatgpt-github"]["mayMerge"])
        self.assertTrue(authority["tools"]["chatgpt-github"]["mayCertify"])

    def test_schema_writer_elevation_conditionals_match_runtime(self) -> None:
        schema = json.loads(
            (REPO_ROOT / "project_agents" / "schemas" / "task_manifest.schema.json").read_text(
                encoding="utf-8"
            )
        )
        control_plane.assert_schema_writer_elevation_conditionals(schema)
        control_plane.assert_schema_tool_enums_match_authority(task_schema=schema)
        writer_enum = schema["properties"]["writerTool"]["enum"]
        self.assertEqual(writer_enum, ["cursor-cli", "codex", "antigravity", "chatgpt-github"])
        verifier_enum = schema["properties"]["verifierTool"]["enum"]
        self.assertEqual(verifier_enum, ["cursor-cli", "codex", "antigravity", "chatgpt-github"])
        for never in ("cursor-cloud", "github-copilot", "founder"):
            self.assertNotIn(never, writer_enum)

    def test_schema_and_runtime_agree_on_writer_elevation_matrix(self) -> None:
        """Deterministic agreement matrix; optional JSON Schema engine is best-effort."""
        import importlib.util

        valid_elevation = {
            "authorizedBy": "founder",
            "reason": "isolated exceptional write lane",
            "isolatedWorkspace": True,
            "assignedIssue": 309,
            "assignedHead": SHA_B,
            "assignedBranch": "feature/control-plane-v2",
            "assignedWorktree": "/tmp/worktree",
            "allowedFileScope": ["project_agents/"],
            "noPush": True,
            "noMerge": True,
            "noAutonomousDispatch": True,
        }
        cases = [
            ("cursor-cli-no-elevation", {"writerTool": "cursor-cli"}, True),
            ("cursor-cli-self-review", {"writerTool": "cursor-cli", "verifierTool": "cursor-cli"}, False),
            ("chatgpt-writer-founder-gatekeeper", {"writerTool": "chatgpt-github", "verifierTool": "codex", "gatekeeper": "founder"}, True),
            ("chatgpt-writer-self-gatekeeper", {"writerTool": "chatgpt-github", "verifierTool": "codex", "gatekeeper": "chatgpt-github"}, False),
            (
                "cursor-cli-with-elevation",
                {"writerTool": "cursor-cli", "writerElevation": valid_elevation},
                False,
            ),
            (
                "codex-no-elevation",
                {
                    "writerTool": "codex",
                    "verifierTool": "antigravity",
                },
                True,
            ),
            (
                "codex-with-elevation",
                {
                    "writerTool": "codex",
                    "verifierTool": "antigravity",
                    "gatekeeper": "chatgpt-github",
                    "writerElevation": valid_elevation,
                },
                False,
            ),
            (
                "antigravity-no-elevation",
                {
                    "writerTool": "antigravity",
                    "verifierTool": "chatgpt-github",
                },
                False,
            ),
            (
                "antigravity-with-elevation",
                {
                    "writerTool": "antigravity",
                    "verifierTool": "chatgpt-github",
                    "writerElevation": valid_elevation,
                    "issueNumber": 309,
                    "status": "IMPLEMENTATION",
                    "exactHead": SHA_B,
                },
                True,
            ),
        ]

        schema = json.loads(
            (REPO_ROOT / "project_agents" / "schemas" / "task_manifest.schema.json").read_text(
                encoding="utf-8"
            )
        )
        control_plane.assert_schema_writer_elevation_conditionals(schema)

        try:
            jsonschema_mod = _require_jsonschema()
        except RuntimeError as exc:
            self.fail(str(exc))

        engine_results: list[str] = []
        for name, overrides, expect_valid in cases:
            payload = _task(**overrides)
            runtime_ok = True
            try:
                if payload["writerTool"] == "antigravity" and expect_valid:
                    control_plane.validate_task_manifest(
                        payload, observed_main=SHA_A, observed_head=SHA_B,
                        observed_branch="feature/control-plane-v2", observed_worktree="/tmp/worktree",
                    )
                else:
                    control_plane.validate_task_manifest(payload)
            except control_plane.ControlPlaneError:
                runtime_ok = False
            self.assertEqual(
                runtime_ok,
                expect_valid,
                f"runtime mismatch for {name}: expected_valid={expect_valid}",
            )

            # Structural expectation encoded in schema allOf (defense for schema-only consumers).
            writer = payload["writerTool"]
            has_elevation = "writerElevation" in payload
            if writer in {"cursor-cli", "codex", "chatgpt-github"}:
                structural_ok = not has_elevation and payload.get("verifierTool") != writer and payload.get("gatekeeper") != writer
                if writer == "chatgpt-github":
                    structural_ok = structural_ok and payload.get("gatekeeper") == "founder"
            elif writer == "antigravity":
                structural_ok = has_elevation and payload.get("issueNumber") == 309 and payload.get("verifierTool") != writer and payload.get("gatekeeper") != writer
            else:
                structural_ok = False
            self.assertEqual(
                structural_ok,
                expect_valid,
                f"schema-structure expectation mismatch for {name}",
            )

            try:
                jsonschema_mod.Draft202012Validator(schema).validate(payload)
                engine_ok = True
            except Exception:
                engine_ok = False
            self.assertEqual(
                engine_ok,
                expect_valid,
                f"jsonschema engine mismatch for {name}",
            )


if __name__ == "__main__":
    unittest.main()
