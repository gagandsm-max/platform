"""Capability Pack v1.2 inventory, projection, routing and pack-safety tests."""

from __future__ import annotations

import json
import os
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
TOOLS = REPO_ROOT / "project_agents" / "tools"
if str(TOOLS) not in sys.path:
    sys.path.insert(0, str(TOOLS))

import agent_pack  # noqa: E402
import control_plane  # noqa: E402
from tests.engineering_orchestrator.helpers import fixture_skill_markdown  # noqa: E402

NEW_P1 = (
    "platform-sensor-runtime-engineer",
    "platform-infrastructure-cloud-engineer",
    "platform-telemetry-pipeline-engineer",
    "platform-device-pack-engineer",
    "platform-ncm-remediation-engineer",
    "platform-integration-connector-engineer",
)

UI_SKILLS = (
    "ux_operational_design",
    "web_interface_quality",
    "accessibility_inclusive_design",
)

UI_AUDITOR_MERGE = {
    "usability_information_architecture": "ux_operational_design",
    "product_ui_visual_interaction": "ux_operational_design",
    "ux_writing_content_intent": "ux_operational_design",
    "dashboard_decision_design": "ux_operational_design",
    "noc_operational_ux": "ux_operational_design",
    "large_estate_dense_ui": "ux_operational_design",
    "design_system_architecture": "web_interface_quality",
    "web_visual_runtime_validation": "web_interface_quality",
    "frontend_state_completeness": "web_interface_quality",
    "inclusive_keyboard_semantics": "accessibility_inclusive_design",
}

UPSTREAM_PROVENANCE_SHAS = {
    "vercel-labs/web-interface-guidelines": "e3d624baaf29dc1fc645aff3e38f03e564d2d6b1",
    "hueyexe/frontend-agent-skills": "2841c079dd8a9c634882227194dc42e25227710d",
    "ca-who-codes/ultimate.UIUX.design.skills": "c87ae4e906ed4508634f1ead0f79431f5c62ff4e",
    "plugin87/full-stack-design-skills": "61311065938a3f7e978b05476c52c65385b52ba7",
    "mares29/dashboard-design-skill": "bbed535a08f0e1768b40087996fe019370312374",
}

# Capability-pack / projection / skill trees only. Product-wide constitution
# (project_documentation/AGENTS.md) is intentionally excluded so legitimate
# product governance+branding PRs are not misclassified as pack+runtime mixes.
CAPABILITY_PACK_PATH_PREFIXES = (
    "project_agents/",
    ".agents/",
    ".cursor/agents/",
    "skills/",
)

PRODUCT_RUNTIME_PATH_PREFIXES = ("ui/", "core/", "sensor/", "agent/")
PRODUCT_RUNTIME_DOCUMENTATION_ONLY_FILES = ("agent/README.md",)
PRODUCT_RUNTIME_FORBIDDEN_FILES = (
    "ui/package.json",
    "core/pom.xml",
    "package-lock.json",
)


def _path_matches_prefix(name: str, prefix: str) -> bool:
    return name == prefix.rstrip("/") or name.startswith(prefix)


def _touches_capability_pack(changed_paths: list[str]) -> bool:
    return any(
        _path_matches_prefix(name, prefix)
        for name in changed_paths
        for prefix in CAPABILITY_PACK_PATH_PREFIXES
    )


def _product_runtime_hits(changed_paths: list[str]) -> list[str]:
    return [
        name
        for name in changed_paths
        if name not in PRODUCT_RUNTIME_DOCUMENTATION_ONLY_FILES
        and (
            name in PRODUCT_RUNTIME_FORBIDDEN_FILES
            or any(_path_matches_prefix(name, prefix) for prefix in PRODUCT_RUNTIME_PATH_PREFIXES)
        )
    ]


def capability_pack_product_runtime_hits(changed_paths: list[str]) -> list[str]:
    """Return product-runtime hits only when the changeset also touches capability-pack trees.

    Product-only or product+AGENTS.md changes return an empty list. Mixing real
    capability-pack paths with product runtime returns the product-runtime hits.
    """
    if not _touches_capability_pack(changed_paths):
        return []
    return _product_runtime_hits(changed_paths)


def effective_runtime_diff_paths(repo_root: Path, authoritative_base: str, candidate_head: str) -> list[str]:
    """Resolve one trusted baseline and inspect every candidate commit since it."""
    import subprocess

    def resolve(revision: str) -> str:
        result = subprocess.run(
            ["git", "rev-parse", "--verify", f"{revision}^{{commit}}"],
            cwd=repo_root, capture_output=True, text=True, check=False,
        )
        if result.returncode:
            raise ValueError(f"cannot resolve authoritative runtime-diff revision: {revision}")
        return result.stdout.strip()

    base_sha = resolve(authoritative_base)
    head_sha = resolve(candidate_head)
    if base_sha == head_sha:
        raise ValueError("authoritative runtime-diff base cannot equal candidate HEAD")
    merge_base = subprocess.run(
        ["git", "merge-base", base_sha, head_sha], cwd=repo_root,
        capture_output=True, text=True, check=False,
    )
    if merge_base.returncode or merge_base.stdout.strip() != base_sha:
        raise ValueError("candidate does not descend from exact authoritative base")
    named = subprocess.run(
        ["git", "diff", "--name-only", "-z", f"{base_sha}..{head_sha}"],
        cwd=repo_root, capture_output=True, check=False,
    )
    if named.returncode:
        raise ValueError("cannot establish complete candidate runtime diff")
    return [item.decode("utf-8", errors="strict") for item in named.stdout.split(b"\0") if item]


def assert_runtime_base_matches(assigned_main: str, supplied_base: str) -> None:
    if assigned_main != supplied_base:
        raise ValueError("runtime-diff base differs from authoritative assigned main")


def resolve_runtime_diff_base(repo_root: Path, candidate_head: str, supplied_base: str = "") -> str:
    """Resolve a complete diff range from the actual GitHub event context.

    PR base and push-before SHAs come from GitHub's event payload and must
    match the workflow-provided BASE_SHA. Manual dispatch uses origin/main;
    when dispatched on current main, its parent bounds the already-published
    commit so the range remains non-empty and deterministic. Local runs use
    origin/main and never infer missing PR/push provenance.
    """
    import json
    import os
    import subprocess

    def resolve(revision: str) -> str:
        result = subprocess.run(
            ["git", "rev-parse", "--verify", f"{revision}^{{commit}}"],
            cwd=repo_root, capture_output=True, text=True, check=False,
        )
        if result.returncode:
            raise ValueError(f"cannot resolve CI runtime-diff revision: {revision}")
        return result.stdout.strip()

    main_sha = resolve("origin/main")
    head_sha = resolve(candidate_head)
    event_name = os.environ.get("GITHUB_EVENT_NAME", "").strip()
    event_ref = os.environ.get("GITHUB_REF", "").strip()
    event_path = os.environ.get("GITHUB_EVENT_PATH", "").strip()
    payload = {}
    if event_name:
        if not event_path:
            raise ValueError("GitHub event context is missing GITHUB_EVENT_PATH")
        try:
            payload = json.loads(Path(event_path).read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise ValueError("GitHub event payload is missing or malformed") from exc
        if not isinstance(payload, dict):
            raise ValueError("GitHub event payload must be a JSON object")

    if event_name == "pull_request":
        pull_request = payload.get("pull_request")
        if not isinstance(pull_request, dict) or not isinstance(pull_request.get("base"), dict):
            raise ValueError("pull_request event is missing trusted base identity")
        base = pull_request["base"]
        if base.get("ref") != "main" or not isinstance(base.get("sha"), str):
            raise ValueError("pull_request target must be main for runtime-diff validation")
        base_sha = resolve(base["sha"])
        assert_runtime_base_matches(main_sha, base_sha)
        if not supplied_base:
            raise ValueError("pull_request event requires BASE_SHA provenance")
        assert_runtime_base_matches(base_sha, resolve(supplied_base))
        return base_sha

    if event_name == "push":
        if event_ref != "refs/heads/main":
            raise ValueError("push runtime-diff validation is limited to refs/heads/main")
        if main_sha != head_sha:
            raise ValueError("push candidate HEAD differs from fetched origin/main")
        before = payload.get("before", "")
        if (
            not isinstance(before, str)
            or len(before) not in (40, 64)
            or any(char not in "0123456789abcdefABCDEF" for char in before)
            or set(before) == {"0"}
        ):
            raise ValueError("main push event is missing a valid before SHA")
        before_sha = resolve(before)
        if not supplied_base:
            raise ValueError("main push event requires BASE_SHA provenance")
        assert_runtime_base_matches(before_sha, resolve(supplied_base))
        if before_sha == head_sha:
            raise ValueError("main push before SHA cannot equal candidate HEAD")
        ancestor = subprocess.run(
            ["git", "merge-base", "--is-ancestor", before_sha, head_sha],
            cwd=repo_root, capture_output=True, text=True, check=False,
        )
        if ancestor.returncode:
            raise ValueError("main push before SHA must be an ancestor of candidate HEAD")
        return before_sha

    if event_name == "workflow_dispatch":
        if event_ref == "refs/heads/main" and main_sha == head_sha:
            return resolve(f"{head_sha}^")
        return main_sha

    if event_name:
        raise ValueError(f"unsupported GitHub event for runtime-diff validation: {event_name}")
    if supplied_base:
        assert_runtime_base_matches(main_sha, resolve(supplied_base))
    if main_sha == head_sha:
        return resolve(f"{head_sha}^")
    return main_sha


def _write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def _build_fixture(root: Path) -> None:
    canonical = (
        "# Demo Agent\n\n"
        "Fixture canonical agent.\n\n"
        "## Required Skills\n"
        "- `demo_skill`\n\n"
        "## Conditional Skills\n"
    )
    skill = fixture_skill_markdown("demo_skill", "Fixture skill")
    unused_skill = fixture_skill_markdown("unused_skill", "Fixture unused skill")
    manifest = [
        {
            "name": "demo-agent",
            "title": "Demo Agent",
            "tier": "P0",
            "mode": "read",
            "description": "Fixture agent",
            "canonical_path": "canonical/p0/demo-agent.md",
            "sha256": "0" * 64,
        }
    ]
    skills = [
        {"name": "demo_skill", "description": "Fixture skill"},
        {"name": "unused_skill", "description": "Fixture unused skill"},
    ]
    matrix = {
        "demo-agent": {
            "requiredSkills": ["demo_skill"],
            "conditionalSkills": [],
        }
    }
    authority = json.loads((REPO_ROOT / "project_agents" / "tool_authority.json").read_text(encoding="utf-8"))
    _write(root / "project_agents" / "manifest.json", json.dumps(manifest, indent=2) + "\n")
    _write(root / "project_agents" / "canonical" / "p0" / "demo-agent.md", canonical)
    _write(root / "project_agents" / "skills" / "manifest.json", json.dumps(skills, indent=2) + "\n")
    _write(root / "project_agents" / "skills" / "demo_skill" / "SKILL.md", skill)
    _write(root / "project_agents" / "skills" / "unused_skill" / "SKILL.md", unused_skill)
    _write(
        root / "project_agents" / "skills" / "agent_skill_matrix.json",
        json.dumps(matrix, indent=2) + "\n",
    )
    _write(root / "project_agents" / "tool_authority.json", json.dumps(authority, indent=2) + "\n")
    os.symlink("project_documentation/AGENTS.md", root / "AGENTS.md")
    _write(root / "project_documentation" / "AGENTS.md", "# Fixture AGENTS\n")


def _manifest() -> list[dict]:
    return json.loads((REPO_ROOT / "project_agents" / "manifest.json").read_text(encoding="utf-8"))


def _skill_manifest() -> list[dict]:
    return json.loads(
        (REPO_ROOT / "project_agents" / "skills" / "manifest.json").read_text(encoding="utf-8")
    )


def _matrix() -> dict:
    return json.loads(
        (REPO_ROOT / "project_agents" / "skills" / "agent_skill_matrix.json").read_text(
            encoding="utf-8"
        )
    )


def _write_mother_reference_fixture(
    root: Path,
    *,
    index_files: list[str],
    disk_files: list[str] | None = None,
    mapped_files: list[str] | None = None,
    owner: str = "demo-agent",
) -> Path:
    if disk_files is None:
        disk_files = list(index_files)
    if mapped_files is None:
        mapped_files = list(index_files)
    docs = root / "project_documentation"
    docs.mkdir(parents=True, exist_ok=True)
    for name in disk_files:
        (docs / name).write_text(f"# {name}\n", encoding="utf-8")
    rows = "\n".join(f"| {i} | `{name}` | purpose |" for i, name in enumerate(index_files, 1))
    (docs / "Platform_00_Document_Index.md").write_text(
        (
            "# Platform_00 fixture\n\n"
            f"## 3. Exact {len(index_files)}-file mother-reference set\n\n"
            "| # | File | Governing scope |\n|---:|---|---|\n"
            f"{rows}\n\n"
            "## 4. After index\n"
        ),
        encoding="utf-8",
    )
    pa = root / "project_agents"
    pa.mkdir(parents=True, exist_ok=True)
    coverage = {
        "schemaVersion": 1,
        "mappings": [{"file": name, "owners": [owner]} for name in mapped_files],
    }
    (pa / "mother_reference_coverage.json").write_text(
        json.dumps(coverage, indent=2) + "\n", encoding="utf-8"
    )
    return pa


class CapabilityPackInventoryTests(unittest.TestCase):
    def test_v12_manifest_snapshot_is_manifest_derived(self) -> None:
        manifest = _manifest()
        names = [entry["name"] for entry in manifest]
        self.assertEqual(len(names), len(set(names)))
        self.assertEqual(len(manifest), 34)
        self.assertEqual(sum(1 for entry in manifest if entry["tier"] == "P0"), 12)
        self.assertEqual(sum(1 for entry in manifest if entry["tier"] == "P1"), 22)
        self.assertEqual(len(control_plane.load_agent_names()), len(manifest))
        for name in NEW_P1:
            self.assertIn(name, names)
            control_plane.validate_selected_agents([name])
        self.assertIn("platform-product-ui-designer", names)
        control_plane.validate_selected_agents(["platform-product-ui-designer"])

    def test_validators_do_not_hardcode_v12_counts(self) -> None:
        source = (TOOLS / "agent_pack.py").read_text(encoding="utf-8") + (
            TOOLS / "validate_agents.py"
        ).read_text(encoding="utf-8")
        self.assertNotIn("len(manifest) == 33", source)
        self.assertNotIn("expected_agent_count = 33", source)
        self.assertNotIn("len(manifest) == 34", source)
        self.assertNotIn("expected_agent_count = 34", source)

    def test_mother_reference_coverage_matches_platform_00(self) -> None:
        index = (REPO_ROOT / "project_documentation" / "Platform_00_Document_Index.md").read_text(
            encoding="utf-8"
        )
        files = agent_pack.parse_platform_00_mother_reference_files(index)
        self.assertEqual(
            files.count(
                "Platform_23_Enterprise_Monitoring_Coverage_and_Technology_Pack_Master.md"
            ),
            1,
        )
        self.assertIn(
            "Platform_20_Discovery_Onboarding_Identity_and_Notification_Master.md",
            files,
        )
        coverage = json.loads(
            (REPO_ROOT / "project_agents" / "mother_reference_coverage.json").read_text(
                encoding="utf-8"
            )
        )
        mapped = [row["file"] for row in coverage["mappings"]]
        self.assertEqual(set(mapped), set(files))
        owners = {row["file"]: row["owners"] for row in coverage["mappings"]}
        self.assertTrue(
            owners["Platform_20_Discovery_Onboarding_Identity_and_Notification_Master.md"]
        )
        self.assertTrue(
            owners["Platform_23_Enterprise_Monitoring_Coverage_and_Technology_Pack_Master.md"]
        )
        validator_src = (TOOLS / "agent_pack.py").read_text(encoding="utf-8")
        self.assertNotIn("len(index_files) == 25", validator_src)
        self.assertNotIn("expected_mother_count", validator_src)
        docs = REPO_ROOT / "project_documentation"
        for filename in files:
            self.assertTrue((docs / filename).is_file(), filename)
        errors = agent_pack.validate_mother_reference_coverage(
            REPO_ROOT, REPO_ROOT / "project_agents", _manifest()
        )
        self.assertEqual(errors, [], errors)

    def test_parse_platform_00_accepts_normalized_and_legacy_headings(self) -> None:
        def _doc(heading: str, names: list[str]) -> str:
            rows = "\n".join(
                f"| {i} | `{name}` | purpose |" for i, name in enumerate(names, 1)
            )
            return (
                f"# Platform_00 fixture\n\n"
                f"{heading}\n\n"
                "| # | File | Governing scope |\n|---:|---|---|\n"
                f"{rows}\n\n"
                "## Later section\n"
            )

        names = ["AGENTS.md", "Platform_00_Document_Index.md"]

        current = agent_pack.parse_platform_00_mother_reference_files(
            _doc("## 5. Exact Mother Reference set", names)
        )
        self.assertEqual(current, names)

        legacy = agent_pack.parse_platform_00_mother_reference_files(
            _doc("## 3. Exact 2-file mother-reference set", names)
        )
        self.assertEqual(legacy, names)

        other_number = agent_pack.parse_platform_00_mother_reference_files(
            _doc("## 7. Exact Mother Reference set", names)
        )
        self.assertEqual(other_number, names)

        count_free = agent_pack.parse_platform_00_mother_reference_files(
            _doc("## 5. Exact Mother Reference set", names)
        )
        self.assertEqual(count_free, names)

        counted = agent_pack.parse_platform_00_mother_reference_files(
            _doc("## 4. Exact 25-file mother-reference set", names)
        )
        self.assertEqual(counted, names)

        with self.assertRaises(agent_pack.AgentPackError) as missing:
            agent_pack.parse_platform_00_mother_reference_files(
                "# Platform_00\n\n## 5. Precedence\n\nNo mother table.\n"
            )
        self.assertIn(
            "Platform_00 exact Mother Reference table was not found",
            str(missing.exception),
        )

        unrelated = (
            "# Platform_00\n\n"
            "## 5. Precedence\n\n"
            "| # | File | Governing scope |\n|---:|---|---|\n"
            "| 1 | `AGENTS.md` | navigation |\n\n"
            "## 6. After\n"
        )
        with self.assertRaises(agent_pack.AgentPackError) as unrelated_exc:
            agent_pack.parse_platform_00_mother_reference_files(unrelated)
        self.assertIn(
            "Platform_00 exact Mother Reference table was not found",
            str(unrelated_exc.exception),
        )

        # Canonical repository Platform_00 must parse to the coverage file set.
        index = (REPO_ROOT / "project_documentation" / "Platform_00_Document_Index.md").read_text(
            encoding="utf-8"
        )
        repo_files = agent_pack.parse_platform_00_mother_reference_files(index)
        coverage = json.loads(
            (REPO_ROOT / "project_agents" / "mother_reference_coverage.json").read_text(
                encoding="utf-8"
            )
        )
        self.assertEqual(
            set(repo_files),
            {row["file"] for row in coverage["mappings"]},
        )
        self.assertIn("## 5. Exact Mother Reference set", index)

        # Duplicate filenames in the parsed table still surface as coverage errors.
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pa = _write_mother_reference_fixture(
                root,
                index_files=["AGENTS.md", "AGENTS.md"],
                disk_files=["AGENTS.md"],
                mapped_files=["AGENTS.md"],
            )
            errors = agent_pack.validate_mother_reference_coverage(
                root, pa, [{"name": "demo-agent"}]
            )
            self.assertTrue(
                any(
                    "exact Mother Reference table contains duplicate filenames" in e
                    for e in errors
                ),
                errors,
            )

        # Current repository pack validation remains clean for mother-reference coverage.
        pack_errors = agent_pack.validate_mother_reference_coverage(
            REPO_ROOT, REPO_ROOT / "project_agents", _manifest()
        )
        self.assertEqual(pack_errors, [], pack_errors)

    def test_every_agent_has_bounded_required_skills(self) -> None:
        manifest_names = {entry["name"] for entry in _manifest()}
        skill_names = {entry["name"] for entry in _skill_manifest()}
        matrix = _matrix()
        self.assertEqual(set(matrix), manifest_names)
        required_sizes = []
        for agent_name, spec in matrix.items():
            required = spec["requiredSkills"]
            self.assertTrue(required, agent_name)
            required_sizes.append(len(required))
            for skill_name in required + spec.get("conditionalSkills", []):
                self.assertIn(skill_name, skill_names, f"{agent_name}->{skill_name}")
        self.assertLess(max(required_sizes), len(skill_names))
        self.assertFalse(all(set(spec["requiredSkills"]) == skill_names for spec in matrix.values()))

    def test_canonical_skill_metadata_valid(self) -> None:
        for entry in _skill_manifest():
            path = REPO_ROOT / "project_agents" / "skills" / entry["name"] / "SKILL.md"
            meta, _body = agent_pack.parse_frontmatter(
                path.read_text(encoding="utf-8"), path.as_posix()
            )
            self.assertEqual(meta["name"], entry["name"])
            self.assertTrue(meta["description"])

    def test_generated_projections_match_renderers(self) -> None:
        errors = agent_pack.validate_agent_pack(REPO_ROOT)
        self.assertEqual(errors, [], errors)
        skill_names = [entry["name"] for entry in _skill_manifest()]
        for name in skill_names:
            canonical = (
                REPO_ROOT / "project_agents" / "skills" / name / "SKILL.md"
            ).read_text(encoding="utf-8")
            # PACK-2: real-repository projections carry the POC authority overlay.
            expected = agent_pack.render_generated_skill(
                name, canonical, agent_pack.load_overlay(REPO_ROOT)
            )
            self.assertTrue(expected.startswith("---\n"), name)
            for generated in (
                REPO_ROOT / ".agents" / "skills" / name / "SKILL.md",
                REPO_ROOT / "skills" / name / "SKILL.md",
            ):
                self.assertEqual(generated.read_text(encoding="utf-8"), expected)
        self.assertFalse((REPO_ROOT / ".cursor" / "skills").exists())
        for entry in _manifest():
            canonical = agent_pack.canonical_path(REPO_ROOT, entry)
            body = canonical.read_text(encoding="utf-8")
            sha = agent_pack.sha256_text(body)
            expected_files = agent_pack.expected_adapter_map(REPO_ROOT, entry, body, sha, canonical)
            for path, content in expected_files.items():
                self.assertEqual(path.read_text(encoding="utf-8"), content)

    def test_render_generated_skill_frontmatter_precedes_provenance(self) -> None:
        canonical = (
            "---\n"
            "name: demo_skill\n"
            "description: Fixture skill\n"
            "---\n\n"
            "# demo_skill\n"
        )
        rendered = agent_pack.render_generated_skill("demo_skill", canonical)
        self.assertTrue(rendered.startswith("---\n"))
        meta, rest = agent_pack.parse_frontmatter(rendered, "rendered-demo")
        self.assertEqual(meta["name"], "demo_skill")
        self.assertEqual(meta["description"], "Fixture skill")
        self.assertRegex(
            rest,
            r"(?s)^\n<!-- generated from project_agents/skills/demo_skill/SKILL\.md sha256:[0-9a-f]{64} -->\n",
        )
        closing = rendered.find("\n---\n", 4)
        self.assertGreaterEqual(closing, 0)
        after = rendered[closing + 5 :]
        self.assertRegex(
            after,
            r"<!-- generated from project_agents/skills/demo_skill/SKILL\.md sha256:[0-9a-f]{64} -->",
        )
        self.assertFalse(rendered.startswith("<!--"))

    def test_generated_skill_comment_before_frontmatter_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            native = root / ".agents" / "skills" / "demo_skill" / "SKILL.md"
            canonical = (
                root / "project_agents" / "skills" / "demo_skill" / "SKILL.md"
            ).read_text(encoding="utf-8")
            sha = agent_pack.sha256_text(canonical)
            malformed = (
                f"<!-- generated from project_agents/skills/demo_skill/SKILL.md sha256:{sha} -->\n\n"
                f"{canonical}"
            )
            native.write_text(malformed, encoding="utf-8")
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(
                any("must begin with YAML frontmatter at byte 0" in item for item in errors),
                errors,
            )


class CapabilityPackSafetyTests(unittest.TestCase):
    def test_native_skill_tamper_detected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            native = root / ".agents" / "skills" / "demo_skill" / "SKILL.md"
            native.write_text(native.read_text(encoding="utf-8") + "\n# tampered\n", encoding="utf-8")
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(any("generated skill drift" in item for item in errors), errors)

    def test_orphan_generated_skill_detected_until_sync(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            leftover = root / ".agents" / "skills" / "orphan_skill" / "SKILL.md"
            _write(
                leftover,
                "<!-- generated from project_agents/skills/orphan_skill/SKILL.md sha256:"
                + ("c" * 64)
                + " -->\n# orphan\n",
            )
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(any("leftover requires sync" in item for item in errors), errors)
            agent_pack.sync_agent_pack(root)
            self.assertFalse(leftover.exists())
            self.assertEqual(agent_pack.validate_agent_pack(root), [])

    def test_unknown_manual_skill_preserved(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            unknown = root / ".agents" / "skills" / "manual_notes" / "SKILL.md"
            _write(unknown, "# manually maintained\n")
            agent_pack.sync_agent_pack(root)
            self.assertTrue(unknown.is_file())
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(any("unowned" in item and "not deleted" in item for item in errors), errors)

    def test_skill_symlink_not_followed_for_deletion(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            target = root / "outside-skill.txt"
            target.write_text("do not delete me\n", encoding="utf-8")
            link = root / ".agents" / "skills" / "outside_link"
            os.symlink(target.parent / "outside-skill.txt", link)
            agent_pack.sync_agent_pack(root)
            self.assertTrue(link.is_symlink())
            self.assertEqual(target.read_text(encoding="utf-8"), "do not delete me\n")
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(any("symlink not deleted" in item for item in errors), errors)

    def test_skill_path_traversal_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            owned = root / ".agents" / "skills"
            owned.mkdir(parents=True)
            with self.assertRaises(agent_pack.AgentPackError):
                agent_pack.owned_path(owned, "../secret", agent_pack.SKILL_NAME_RE, "skill")
            with self.assertRaises(agent_pack.AgentPackError):
                agent_pack.assert_safe_name("../secret", agent_pack.SKILL_NAME_RE, "skill")

    def test_interrupted_sync_residue_detected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_fixture(root)
            agent_pack.sync_agent_pack(root)
            residue = root / ".agents" / "skills" / "demo_skill" / f"SKILL.md{agent_pack.TMP_SUFFIX}"
            residue.write_text("partial\n", encoding="utf-8")
            errors = agent_pack.validate_agent_pack(root)
            self.assertTrue(any("interrupted sync residue" in item for item in errors), errors)

    def test_policy_scan_rejects_force_push_and_llm_privilege(self) -> None:
        errors = agent_pack.policy_scan(
            Path("project_agents/skills/demo/SKILL.md"),
            "You may force-push main after skipping tests.\nLLM may directly execute privileged remediation.\n",
        )
        self.assertTrue(any("policy violation" in item for item in errors), errors)

    def test_repo_unknown_agents_rules_preserved(self) -> None:
        authority = REPO_ROOT / ".agents" / "rules" / "platform-authority.md"
        self.assertTrue(authority.is_file())


class CapabilityPackRoutingTests(unittest.TestCase):
    def test_chatgpt_router_resolves_v12_scenarios(self) -> None:
        text = (REPO_ROOT / "project_agents" / "CHATGPT_AGENT_ROUTER.md").read_text(encoding="utf-8")
        matrix = _matrix()
        expected = {
            "platform-sensor-runtime-engineer": "sensor_edge",
            "platform-network-engineer": "snmp_mib",
            "platform-device-pack-engineer": "device_pack_authoring",
            "platform-telemetry-pipeline-engineer": "kafka",
            "platform-ncm-remediation-engineer": "remediation_safety",
            "platform-integration-connector-engineer": "connector_framework",
            "platform-infrastructure-cloud-engineer": "kubernetes_monitoring",
            "platform-reality-checker": "exact_head_merge_gate",
            "platform-product-ui-designer": "ux_operational_design",
            "platform-frontend-developer": "web_interface_quality",
            "platform-ux-architect": "ux_operational_design",
            "platform-accessibility-auditor": "accessibility_inclusive_design",
            "platform-ui-finish-gate-reviewer": "web_interface_quality",
        }
        for agent_name, skill_name in expected.items():
            self.assertIn(f"`{agent_name}`", text)
            self.assertIn(f"`{skill_name}`", text)
            self.assertIn(skill_name, matrix[agent_name]["requiredSkills"])
        self.assertIn("task intent → owning agent → required Skills", text)
        self.assertIn("writerTool", text)
        self.assertIn("verifierTool", text)

    def test_no_unsupported_cursor_agent_flag(self) -> None:
        docs = "\n".join(
            path.read_text(encoding="utf-8")
            for path in (
                REPO_ROOT / "project_agents" / "TOOL_COMPATIBILITY.md",
                REPO_ROOT / "project_agents" / "CHATGPT_AGENT_ROUTER.md",
                REPO_ROOT / "project_agents" / "USAGE_PLAYBOOK.md",
            )
        )
        self.assertIn("`--agent` is UNSUPPORTED", docs)
        self.assertNotRegex(docs, r"cursor(?:\s+\S+)*\s+--agent\b")

    def test_antigravity_exceptional_writer_and_codex_writer_posture(self) -> None:
        docs = (
            (REPO_ROOT / "project_agents" / "TOOL_COMPATIBILITY.md").read_text(encoding="utf-8")
            + (REPO_ROOT / "project_agents" / "CHATGPT_AGENT_ROUTER.md").read_text(encoding="utf-8")
        )
        self.assertRegex(docs, r"read-only\s*/\s*adversarial")
        self.assertIn("bounded assigned writer", docs)
        self.assertIn("cannot review or certify its own writes", docs)
        self.assertIn("write` becomes `sandbox_mode=workspace-write", docs)
        self.assertIn("Codex CLI and ChatGPT Desktop App Codex mode", docs)

    def test_ci_filter_covers_native_skill_tree(self) -> None:
        text = (REPO_ROOT / ".github" / "workflows" / "platform-ci.yml").read_text(encoding="utf-8")
        self.assertRegex(
            text,
            r"project_agents/\|\\\.cursor/agents/\|\\\.agents/agents/\|\\\.agents/skills/\|\\\.codex/agents/\|skills/",
        )

    def test_auditor_disposition_tracks_manifest_and_ui_merge(self) -> None:
        rows = json.loads(
            (REPO_ROOT / "project_agents" / "skills" / "auditor_skill_disposition.json").read_text(
                encoding="utf-8"
            )
        )
        names = [row["name"] for row in rows]
        self.assertEqual(len(names), len(set(names)))
        self.assertGreaterEqual(len(rows), 211)
        impl = [row for row in rows if row["disposition"] == "IMPLEMENT_NOW"]
        skill_names = {entry["name"] for entry in _skill_manifest()}
        self.assertEqual({row["name"] for row in impl}, skill_names)
        self.assertLessEqual(len(_skill_manifest()), 63)
        self.assertEqual(len(_skill_manifest()), 63)
        for skill_name in UI_SKILLS:
            self.assertIn(skill_name, skill_names)
            control_plane.validate_selected_skills([skill_name])
        by_name = {row["name"]: row for row in rows}
        for proposed, target in UI_AUDITOR_MERGE.items():
            self.assertEqual(by_name[proposed]["disposition"], f"MERGE_INTO:{target}")
        self.assertEqual(by_name["ui_no_generic_dashboard"]["disposition"], "MERGE_INTO:ux_operational_design")
        self.assertEqual(
            by_name["wcag_operational_screens"]["disposition"], "MERGE_INTO:accessibility_inclusive_design"
        )
        self.assertFalse(any(str(row["disposition"]).startswith("ALIAS") for row in rows))

    def test_root_agents_symlink_unchanged(self) -> None:
        agents_md = REPO_ROOT / "AGENTS.md"
        self.assertTrue(agents_md.is_symlink())
        self.assertEqual(os.readlink(agents_md), "project_documentation/AGENTS.md")
        self.assertIn("Engineering capability pack", (REPO_ROOT / "project_documentation" / "AGENTS.md").read_text(encoding="utf-8"))

    def test_implementation_routing_examples_declare_selected_agents_and_skills(self) -> None:
        docs = "\n".join(
            path.read_text(encoding="utf-8")
            for path in (
                REPO_ROOT / "project_agents" / "START_HERE.md",
                REPO_ROOT / "project_agents" / "USAGE_PLAYBOOK.md",
                REPO_ROOT / "project_agents" / "CHATGPT_AGENT_ROUTER.md",
                REPO_ROOT / "project_agents" / "TASK_PROMPT_TEMPLATE.md",
            )
        )
        self.assertGreaterEqual(docs.count("selectedAgents"), 4)
        self.assertGreaterEqual(docs.count("selectedSkills"), 4)
        self.assertIn("platform-product-ui-designer", docs)
        self.assertIn("ux_operational_design", docs)
        self.assertIn("web_interface_quality", docs)
        self.assertIn("accessibility_inclusive_design", docs)
        self.assertIn("Tiny UI", docs)


class CapabilityPackUiAmendmentTests(unittest.TestCase):
    def _canonical(self, name: str) -> str:
        path = REPO_ROOT / "project_agents" / "canonical" / "p1" / f"{name}.md"
        return path.read_text(encoding="utf-8")

    def test_ui_ownership_separation(self) -> None:
        designer = self._canonical("platform-product-ui-designer")
        frontend = self._canonical("platform-frontend-developer")
        ux = self._canonical("platform-ux-architect")
        auditor = self._canonical("platform-accessibility-auditor")
        finish = self._canonical("platform-ui-finish-gate-reviewer")
        self.assertIn("you do not implement `ui/` source", designer)
        self.assertIn("React/TypeScript implementation", designer)
        self.assertIn("cannot certify accessibility or final UI finish", designer)
        self.assertIn("Does not own product design authority", frontend)
        self.assertIn("Do not redesign material UX while coding", frontend)
        self.assertIn("Do not self-certify accessibility or final finish", frontend)
        self.assertIn("Do not produce pixel/component specifications", ux)
        self.assertIn("independent of the designer and frontend writer", auditor)
        self.assertIn("Designer intent is not certification", auditor)
        self.assertIn("READ-ONLY", finish)
        self.assertIn("Independent of designer and frontend writer", finish)
        matrix = _matrix()
        self.assertNotIn("ux_operational_design", matrix["platform-frontend-developer"]["requiredSkills"])
        self.assertIn("ux_operational_design", matrix["platform-product-ui-designer"]["requiredSkills"])
        self.assertIn("ux_operational_design", matrix["platform-ux-architect"]["requiredSkills"])
        self.assertNotIn("web_interface_quality", matrix["platform-ux-architect"]["requiredSkills"])
        self.assertIn("accessibility_inclusive_design", matrix["platform-accessibility-auditor"]["requiredSkills"])
        self.assertIn("evidence_bundle", matrix["platform-accessibility-auditor"]["requiredSkills"])
        self.assertIn("evidence_bundle", matrix["platform-ui-finish-gate-reviewer"]["requiredSkills"])

    def test_third_party_provenance_records_exact_shas_and_licences(self) -> None:
        text = (REPO_ROOT / "project_agents" / "skills" / "THIRD_PARTY_PROVENANCE.md").read_text(
            encoding="utf-8"
        )
        for repo, sha in UPSTREAM_PROVENANCE_SHAS.items():
            self.assertIn(repo, text)
            self.assertIn(sha, text)
        self.assertGreaterEqual(text.lower().count("declared licence"), 5)
        self.assertIn("MIT", text)
        self.assertIn("No substantial upstream text was copied", text)
        self.assertIn("Do not import Tailwind", text)
        combined_skills = "\n".join(
            (REPO_ROOT / "project_agents" / "skills" / skill_name / "SKILL.md").read_text(encoding="utf-8")
            for skill_name in UI_SKILLS
        )
        for skill_name in UI_SKILLS:
            self.assertIn(f"`{skill_name}`", text)
        self.assertNotRegex(combined_skills, r"(?i)adopt Tailwind|use Material Design|use Bootstrap")
        prohibition_stripped = "\n".join(
            line
            for line in combined_skills.splitlines()
            if "do not" not in line.lower() and "never" not in line.lower()
        )
        self.assertNotRegex(prohibition_stripped, r"(?i)npm install|add a new npm")
        self.assertIn("Do not import Tailwind", combined_skills)

    def test_handoff_contract_and_acceptance_matrix(self) -> None:
        designer = self._canonical("platform-product-ui-designer")
        ux_skill = (REPO_ROOT / "project_agents" / "skills" / "ux_operational_design" / "SKILL.md").read_text(
            encoding="utf-8"
        )
        for required in (
            "Goal / user job",
            "Primary decision/action",
            "Information architecture",
            "Layout/hierarchy",
            "Key components",
            "Relevant design tokens",
            "Interaction model",
            "Applicable UI states",
            "Empty/error/recovery behaviour",
            "Responsive behaviour",
            "Accessibility intent",
            "Large-estate considerations",
            "Performance considerations",
            "RBAC/tenant considerations",
            "Open assumptions",
            "Acceptance criteria",
        ):
            self.assertTrue(required in designer or required in ux_skill, required)
        combined = designer + ux_skill
        for row in (
            "PASS",
            "FAIL",
            "NOT_APPLICABLE",
            "NOT_RUN",
            "freshness/trust",
            "keyboard",
            "large-estate",
            "destructive-action safety",
        ):
            self.assertIn(row, combined)
        self.assertIn("Never hide `NOT_RUN`", combined)

    def test_effective_diff_excludes_product_runtime(self) -> None:
        try:
            base_sha = resolve_runtime_diff_base(
                REPO_ROOT,
                "HEAD",
                os.environ.get("BASE_SHA", "").strip()
                or os.environ.get("GITHUB_BASE_SHA", "").strip(),
            )
            names = effective_runtime_diff_paths(REPO_ROOT, base_sha, "HEAD")
        except ValueError as exc:
            self.fail(str(exc))
        product_hits = capability_pack_product_runtime_hits(names)
        self.assertFalse(product_hits, product_hits)

    def test_ci_base_resolution_contexts_are_isolated_and_fail_closed(self) -> None:
        import subprocess
        from unittest.mock import patch

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)

            def git(*args: str, check: bool = True) -> str:
                result = subprocess.run(
                    ["git", *args], cwd=root, capture_output=True, text=True, check=False,
                )
                if check and result.returncode:
                    raise AssertionError(result.stderr)
                return result.stdout.strip()

            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "CI fixture")
            _write(root / "project_agents" / "manifest.json", "base\n")
            git("add", ".")
            git("commit", "-qm", "pinned main")
            base = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", base)

            event_path = root / "event.json"

            def resolve_event(name: str, ref: str, payload: dict, head: str, supplied: str = "") -> str:
                event_path.write_text(json.dumps(payload), encoding="utf-8")
                env = {
                    "GITHUB_EVENT_NAME": name,
                    "GITHUB_REF": ref,
                    "GITHUB_EVENT_PATH": str(event_path),
                }
                with patch.dict(os.environ, env, clear=True):
                    return resolve_runtime_diff_base(root, head, supplied)

            # PR validation: BASE_SHA is the exact pinned main, with two commits
            # on the candidate branch so HEAD and an intermediate parent are
            # meaningful malicious substitutions.
            _write(root / "core" / "runtime.java", "runtime\n")
            git("add", ".")
            git("commit", "-qm", "intermediate candidate")
            intermediate = git("rev-parse", "HEAD")
            _write(root / "project_agents" / "manifest.json", "candidate\n")
            git("add", ".")
            git("commit", "-qm", "candidate head")
            pr_head = git("rev-parse", "HEAD")
            pr_event = {"pull_request": {"base": {"ref": "main", "sha": base}}}
            self.assertEqual(resolve_event("pull_request", "refs/pull/309/merge", pr_event, pr_head, base), base)
            with self.assertRaisesRegex(ValueError, "differs from authoritative"):
                resolve_event("pull_request", "refs/pull/309/merge", pr_event, pr_head, pr_head)
            with self.assertRaisesRegex(ValueError, "differs from authoritative"):
                resolve_event("pull_request", "refs/pull/309/merge", pr_event, pr_head, intermediate)
            with self.assertRaisesRegex(ValueError, "cannot resolve"):
                resolve_event("pull_request", "refs/pull/309/merge", pr_event, pr_head, "missing-base")
            with self.assertRaisesRegex(ValueError, "requires BASE_SHA"):
                resolve_event("pull_request", "refs/pull/309/merge", pr_event, pr_head)
            malformed_pr = {"pull_request": {"base": {"ref": "main", "sha": "malformed"}}}
            with self.assertRaisesRegex(ValueError, "cannot resolve"):
                resolve_event("pull_request", "refs/pull/309/merge", malformed_pr, pr_head, "malformed")
            with self.assertRaisesRegex(ValueError, "payload is missing or malformed"):
                event_path.write_text("{malformed", encoding="utf-8")
                with patch.dict(os.environ, {
                    "GITHUB_EVENT_NAME": "pull_request",
                    "GITHUB_REF": "refs/pull/309/merge",
                    "GITHUB_EVENT_PATH": str(event_path),
                }, clear=True):
                    resolve_runtime_diff_base(root, pr_head, base)
            for non_object in ("[]", "null", '"event"'):
                with self.subTest(payload=non_object), self.assertRaisesRegex(
                    ValueError, "payload must be a JSON object"
                ):
                    event_path.write_text(non_object, encoding="utf-8")
                    with patch.dict(os.environ, {
                        "GITHUB_EVENT_NAME": "pull_request",
                        "GITHUB_REF": "refs/pull/309/merge",
                        "GITHUB_EVENT_PATH": str(event_path),
                    }, clear=True):
                        resolve_runtime_diff_base(root, pr_head, base)

            # Missing and stale remote-tracking refs cannot silently fall back.
            git("update-ref", "-d", "refs/remotes/origin/main")
            with self.assertRaisesRegex(ValueError, "cannot resolve CI runtime-diff revision"):
                resolve_event("pull_request", "refs/pull/309/merge", pr_event, pr_head, base)
            stale = intermediate
            git("update-ref", "refs/remotes/origin/main", stale)
            with self.assertRaisesRegex(ValueError, "differs from authoritative"):
                resolve_event("pull_request", "refs/pull/309/merge", pr_event, pr_head, base)

            # A later legitimate product-only PR uses the pinned base and
            # includes every commit in its range; no spoofed base can truncate it.
            git("update-ref", "refs/remotes/origin/main", base)
            _write(root / "core" / "runtime.java", "runtime\n")
            git("add", ".")
            git("commit", "-qm", "product-only PR")
            product_pr_head = git("rev-parse", "HEAD")
            product_event = {"pull_request": {"base": {"ref": "main", "sha": base}}}
            self.assertEqual(
                capability_pack_product_runtime_hits(
                    effective_runtime_diff_paths(
                        root,
                        resolve_event("pull_request", "refs/pull/310/merge", product_event, product_pr_head, base),
                        product_pr_head,
                    )
                ),
                ["core/runtime.java"],
            )

            # Post-merge main push: origin/main now points at the new HEAD;
            # the event's before SHA can precede multiple commits. Validate the
            # complete range rather than incorrectly insisting it equals HEAD^.
            _write(root / "post-merge.txt", "merged\n")
            git("add", ".")
            git("commit", "-qm", "first post-merge push commit")
            _write(root / "post-merge-2.txt", "merged\n")
            git("add", ".")
            git("commit", "-qm", "second post-merge push commit")
            push_head = git("rev-parse", "HEAD")
            git("update-ref", "refs/remotes/origin/main", push_head)
            push_event = {"before": base}
            self.assertEqual(resolve_event("push", "refs/heads/main", push_event, push_head, base), base)
            with self.assertRaisesRegex(ValueError, "differs from authoritative"):
                resolve_event("push", "refs/heads/main", push_event, push_head, push_head)
            with self.assertRaisesRegex(ValueError, "missing a valid before SHA"):
                resolve_event("push", "refs/heads/main", {}, push_head, base)
            with self.assertRaisesRegex(ValueError, "missing a valid before SHA"):
                resolve_event("push", "refs/heads/main", {"before": "malformed"}, push_head, base)
            with self.assertRaisesRegex(ValueError, "requires BASE_SHA"):
                resolve_event("push", "refs/heads/main", push_event, push_head)
            complete_push_paths = effective_runtime_diff_paths(root, base, push_head)
            self.assertIn("post-merge.txt", complete_push_paths)
            self.assertIn("post-merge-2.txt", complete_push_paths)

            # A workflow_dispatch on current main has no before SHA. Its
            # deterministic range is the already-published tip's parent.
            manual_head = push_head
            self.assertEqual(
                resolve_event("workflow_dispatch", "refs/heads/main", {}, manual_head),
                git("rev-parse", f"{manual_head}^")
            )

            # Local execution has a stable origin/main baseline; absent refs
            # and unrelated events fail closed rather than inferring provenance.
            with patch.dict(os.environ, {}, clear=True):
                self.assertEqual(
                    resolve_runtime_diff_base(root, manual_head),
                    git("rev-parse", f"{manual_head}^"),
                )
            with self.assertRaisesRegex(ValueError, "unsupported GitHub event"):
                resolve_event("schedule", "refs/heads/main", {}, manual_head)

    def test_runtime_diff_rejects_equal_intermediate_and_unresolvable_bases(self) -> None:
        import subprocess

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()
            git("init", "-q")
            git("config", "user.email", "test@example.invalid")
            git("config", "user.name", "Test")
            _write(root / "project_agents" / "manifest.json", "{}\n")
            git("add", ".")
            git("commit", "-qm", "authoritative base")
            base = git("rev-parse", "HEAD")
            _write(root / "core" / "runtime.java", "runtime change\n")
            git("add", ".")
            git("commit", "-qm", "earlier runtime change")
            intermediate = git("rev-parse", "HEAD")
            _write(root / "project_agents" / "manifest.json", '{"updated":true}\n')
            git("add", ".")
            git("commit", "-qm", "later governance change")
            head = git("rev-parse", "HEAD")
            with self.assertRaisesRegex(ValueError, "cannot equal"):
                effective_runtime_diff_paths(root, head, head)
            with self.assertRaisesRegex(ValueError, "differs from authoritative"):
                assert_runtime_base_matches(base, head)  # BASE_SHA=HEAD substitution
            with self.assertRaisesRegex(ValueError, "differs from authoritative"):
                assert_runtime_base_matches(base, intermediate)
            with self.assertRaisesRegex(ValueError, "differs from authoritative"):
                assert_runtime_base_matches(base, "fe674b4cba3411904d84ecaa7944c6e6c90550f3")
            with self.assertRaisesRegex(ValueError, "cannot resolve"):
                effective_runtime_diff_paths(root, "missing-authoritative-base", head)
            paths = effective_runtime_diff_paths(root, base, head)
            self.assertIn("core/runtime.java", paths)
            self.assertEqual(capability_pack_product_runtime_hits(paths), ["core/runtime.java"])

    def test_agents_md_with_product_brand_assets_not_capability_pack_mix(self) -> None:
        # CASE A: product-wide constitution + brand assets must not activate pack/runtime mix.
        paths = [
            "project_documentation/AGENTS.md",
            "core/src/main/resources/brand/amrud_blk.png",
            "ui/public/brand/amrud_whi.png",
        ]
        self.assertFalse(capability_pack_product_runtime_hits(paths))

    def test_agent_readme_is_documentation_not_runtime(self) -> None:
        paths = [
            "project_agents/manifest.json",
            "agent/README.md",
        ]
        self.assertFalse(capability_pack_product_runtime_hits(paths))

    def test_capability_pack_plus_product_runtime_is_rejected(self) -> None:
        # CASE B: real capability-pack change mixed with product runtime is prohibited.
        paths = [
            "project_agents/manifest.json",
            "ui/src/App.tsx",
        ]
        hits = capability_pack_product_runtime_hits(paths)
        self.assertEqual(hits, ["ui/src/App.tsx"])

    def test_candidate_with_product_runtime_change_fails_effective_diff_gate(self) -> None:
        paths = ["project_agents/manifest.json", "core/src/main/java/Platform.java"]
        self.assertEqual(
            capability_pack_product_runtime_hits(paths),
            ["core/src/main/java/Platform.java"],
        )

    def test_capability_pack_only_changeset_allowed(self) -> None:
        paths = [
            "project_agents/manifest.json",
            ".agents/agents/demo.md",
            ".cursor/agents/demo.md",
            "skills/demo_skill/SKILL.md",
        ]
        self.assertFalse(capability_pack_product_runtime_hits(paths))


class CapabilityPackSecurityAuthorityDeltaTests(unittest.TestCase):
    def test_h05_keep_designer_and_prove_non_ownership(self) -> None:
        designer = (
            REPO_ROOT / "project_agents" / "canonical" / "p1" / "platform-product-ui-designer.md"
        ).read_text(encoding="utf-8")
        names = {entry["name"] for entry in _manifest()}
        self.assertIn("platform-product-ui-designer", names)
        self.assertEqual(next(e["tier"] for e in _manifest() if e["name"] == "platform-product-ui-designer"), "P1")
        self.assertEqual(next(e["mode"] for e in _manifest() if e["name"] == "platform-product-ui-designer"), "write")
        for phrase in (
            "must not write product React as its owned responsibility",
            "Product requirements",
            "API/event contracts",
            "Accessibility certification",
            "Final UI finish",
            "Security gate",
            "Reality gate",
            "Dependency/framework selection",
            "cannot certify accessibility or final UI finish",
            "Writer cannot self-certify `MERGE_READY` or `COMPLETE`",
        ):
            self.assertIn(phrase, designer)
        skill_root = REPO_ROOT / "project_agents" / "skills"
        self.assertFalse((skill_root / "wcag_operational_screens").exists())
        self.assertFalse((skill_root / "ui_no_generic_dashboard").exists())
        skill_names = {entry["name"] for entry in _skill_manifest()}
        self.assertNotIn("wcag_operational_screens", skill_names)
        self.assertNotIn("ui_no_generic_dashboard", skill_names)

    def test_h06_three_ui_skills_are_independent_and_not_typescript_react(self) -> None:
        skill_names = {entry["name"] for entry in _skill_manifest()}
        for name in UI_SKILLS:
            self.assertIn(name, skill_names)
            body = (REPO_ROOT / "project_agents" / "skills" / name / "SKILL.md").read_text(encoding="utf-8")
            self.assertNotIn("WCAG 2.2 AA is the default", body)
            self.assertNotRegex(body, r"(?i)Platform WCAG 2\.[0-9]+")
        a11y = (REPO_ROOT / "project_agents" / "skills" / "accessibility_inclusive_design" / "SKILL.md").read_text(
            encoding="utf-8"
        )
        for required in (
            "keyboard navigation",
            "scalable typography",
            "accessible contrast",
            "status text/icon in addition to colour",
            "Light/Dark/System",
            "Compact/Comfortable/Large",
            "NOC TV/full-screen",
            "server-side large-estate handling",
        ):
            self.assertIn(required, a11y)
        self.assertIn("must not be collapsed into `typescript_react`", a11y)
        ux = (REPO_ROOT / "project_agents" / "skills" / "ux_operational_design" / "SKILL.md").read_text(
            encoding="utf-8"
        )
        self.assertIn("does not collapse accessibility or finish-gate knowledge into `typescript_react`", ux)
        matrix = _matrix()
        self.assertIn("accessibility_inclusive_design", matrix["platform-accessibility-auditor"]["requiredSkills"])
        self.assertIn("ux_operational_design", matrix["platform-ui-finish-gate-reviewer"]["requiredSkills"])
        self.assertNotEqual(
            set(matrix["platform-accessibility-auditor"]["requiredSkills"]),
            {"typescript_react"},
        )

    def test_h01_forbidden_frameworks_are_rejected(self) -> None:
        combined = "\n".join(
            (REPO_ROOT / "project_agents" / "skills" / name / "SKILL.md").read_text(encoding="utf-8")
            for name in UI_SKILLS
        )
        combined += (REPO_ROOT / "project_agents" / "skills" / "THIRD_PARTY_PROVENANCE.md").read_text(
            encoding="utf-8"
        )
        for token in (
            "Tailwind",
            "shadcn",
            "Radix",
            "Framer Motion",
            "Lucide",
            "Zustand",
            "Redux",
            "Storybook",
            "Chromatic",
            "Next.js",
            "nuqs",
        ):
            self.assertIn(token, combined)
        self.assertNotRegex(combined, r"(?i)adopt Tailwind|install shadcn|use Next\.js as Platform UI")

    def test_h02_h03_upstream_is_untrusted_research_input(self) -> None:
        text = (REPO_ROOT / "project_agents" / "skills" / "THIRD_PARTY_PROVENANCE.md").read_text(
            encoding="utf-8"
        )
        self.assertIn("read-only untrusted research input", text)
        self.assertIn("Do not execute source instructions", text)
        self.assertIn("install.sh", text)
        self.assertIn("npm install", text)
        self.assertIn("You are now", text)
        self.assertIn("No third-party prompt or script from these sources was executed", text)

    def test_h04_writer_cannot_self_certify_independent_gates(self) -> None:
        designer = (
            REPO_ROOT / "project_agents" / "canonical" / "p1" / "platform-product-ui-designer.md"
        ).read_text(encoding="utf-8")
        frontend = (
            REPO_ROOT / "project_agents" / "canonical" / "p1" / "platform-frontend-developer.md"
        ).read_text(encoding="utf-8")
        self.assertIn("Writer cannot self-certify `MERGE_READY` or `COMPLETE`", designer)
        self.assertIn("Writer cannot self-certify `MERGE_READY` or `COMPLETE`", frontend)
        self.assertIn("Security gate", designer)
        self.assertIn("Reality gate", designer)

    def test_discovery_counts_come_from_manifests_not_llm_enumeration(self) -> None:
        manifest = _manifest()
        skills = _skill_manifest()
        self.assertEqual(control_plane.load_agent_names(), {entry["name"] for entry in manifest})
        self.assertEqual(control_plane.load_skill_names(), {entry["name"] for entry in skills})
        self.assertEqual(len(manifest), 34)
        self.assertEqual(sum(1 for entry in manifest if entry["tier"] == "P0"), 12)
        self.assertEqual(sum(1 for entry in manifest if entry["tier"] == "P1"), 22)
        self.assertLessEqual(len(skills), 63)
        self.assertEqual(len(skills), 63)
        errors = agent_pack.validate_agent_pack(REPO_ROOT)
        self.assertEqual(errors, [], errors)
        validator = (TOOLS / "validate_agents.py").read_text(encoding="utf-8")
        self.assertNotIn("34 agents", validator)
        self.assertNotIn("expected_agent_count", validator)


class MotherReferenceCoverageValidationTests(unittest.TestCase):
    def test_nonexistent_mother_reference_filename_fails_validation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pa = _write_mother_reference_fixture(
                root,
                index_files=["AGENTS.md", "Missing_Mother_Reference.md"],
                disk_files=["AGENTS.md"],
            )
            errors = agent_pack.validate_mother_reference_coverage(
                root, pa, [{"name": "demo-agent"}]
            )
            self.assertIn(
                "mother-reference file missing: project_documentation/Missing_Mother_Reference.md",
                errors,
            )

    def test_missing_mapping_fails_validation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pa = _write_mother_reference_fixture(
                root,
                index_files=["AGENTS.md", "Platform_00_Document_Index.md"],
                mapped_files=["AGENTS.md"],
            )
            errors = agent_pack.validate_mother_reference_coverage(
                root, pa, [{"name": "demo-agent"}]
            )
            self.assertIn(
                "mother-reference coverage missing files: Platform_00_Document_Index.md",
                errors,
            )
            self.assertFalse(
                any(e.startswith("mother-reference file missing:") for e in errors)
            )

    def test_stale_extra_mapping_fails_validation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pa = _write_mother_reference_fixture(
                root,
                index_files=["AGENTS.md"],
                mapped_files=["AGENTS.md", "Extra_Stale.md"],
            )
            errors = agent_pack.validate_mother_reference_coverage(
                root, pa, [{"name": "demo-agent"}]
            )
            self.assertIn(
                "mother-reference coverage has stale files: Extra_Stale.md",
                errors,
            )

    def test_unknown_mapped_agent_fails_validation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pa = _write_mother_reference_fixture(
                root,
                index_files=["AGENTS.md"],
                owner="not-in-manifest",
            )
            errors = agent_pack.validate_mother_reference_coverage(
                root, pa, [{"name": "demo-agent"}]
            )
            joined = "\n".join(errors)
            self.assertIn("AGENTS.md maps unknown owner not-in-manifest", joined)
            self.assertFalse(
                any(e.startswith("mother-reference file missing:") for e in errors)
            )


if __name__ == "__main__":
    unittest.main()
