#!/usr/bin/env python3
"""PACK-2 authority-drift checks: failing-first negative controls.

[claude-cli-authored][POC] POC / NOT_CERTIFIED.

Every check is shown to FAIL on a seeded bad copy of the real pack and to PASS
on the real pack. Copies live in a temporary directory; the repository is never
modified by these tests.
"""

from __future__ import annotations

import importlib.util
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
TOOLS = REPO_ROOT / "project_agents" / "tools"
COPY_DIRS = ("project_agents", ".agents", ".codex", ".cursor", "skills", "project_documentation")


def _load(name: str, path: Path):
    if str(TOOLS) not in sys.path:
        sys.path.insert(0, str(TOOLS))
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


class Pack2AuthorityDriftTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.drift = _load("authority_drift", TOOLS / "authority_drift.py")
        cls.agent_pack = _load("agent_pack", TOOLS / "agent_pack.py")

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(prefix="pack2-test-")
        self.repo = Path(self._tmp.name) / "repo"
        self.repo.mkdir()
        for name in COPY_DIRS:
            shutil.copytree(REPO_ROOT / name, self.repo / name, symlinks=True)
        agents_md = REPO_ROOT / "AGENTS.md"
        if agents_md.is_symlink():
            (self.repo / "AGENTS.md").symlink_to(agents_md.readlink())

    def tearDown(self) -> None:
        self._tmp.cleanup()

    # helpers -----------------------------------------------------------
    def _registry_path(self) -> Path:
        return self.repo / "project_agents" / "tool_authority.json"

    def _edit_registry(self, mutate) -> None:
        data = json.loads(self._registry_path().read_text(encoding="utf-8"))
        mutate(data)
        self._registry_path().write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")

    def _append(self, rel: str, text: str) -> None:
        path = self.repo / rel
        path.write_text(path.read_text(encoding="utf-8") + text, encoding="utf-8")

    def _assert_fails(self, errors: list[str], needle: str) -> None:
        self.assertTrue(errors, "seeded bad input must fail")
        self.assertTrue(any(needle in e for e in errors), f"expected {needle!r} in {errors}")

    # positive controls -------------------------------------------------
    def test_real_pack_passes_every_drift_check(self) -> None:
        self.assertEqual(self.drift.check_grant_wording(REPO_ROOT), [])
        self.assertEqual(self.drift.check_prose_tool_names(REPO_ROOT), [])
        self.assertEqual(self.drift.check_rules_consistency(REPO_ROOT), [])
        self.assertEqual(self.drift.check_generated_trees(REPO_ROOT), [])

    def test_real_pack_validates_in_full(self) -> None:
        self.assertEqual(self.agent_pack.validate_agent_pack(self.repo), [])

    def test_registry_records_claude_cli_without_authority(self) -> None:
        tools = json.loads((REPO_ROOT / "project_agents" / "tool_authority.json").read_text())["tools"]
        entry = tools["claude-cli-poc-builder"]
        self.assertEqual(entry["status"], "authorized_poc_scope")
        self.assertEqual(sorted(entry["roles"]), ["poc_builder", "reviewer"])
        for flag in ("mayWriteProductCode", "mayVerify", "mayMerge", "mayCertify", "defaultWriter"):
            self.assertIs(entry[flag], False, flag)
        self.assertEqual(tools["duet"]["status"], "stood_down")

    # check 1: grant wording --------------------------------------------
    def test_check1_fails_on_seeded_grant_sentence(self) -> None:
        self._append(
            "project_agents/skills/kafka/SKILL.md",
            "\nCursor CLI retains final certification and merge authority for Kafka changes.\n",
        )
        self._assert_fails(self.drift.check_grant_wording(self.repo), "skills/kafka/SKILL.md")

    def test_check1_negation_in_neighbour_sentence_does_not_hide_grant(self) -> None:
        self._append(
            "project_agents/USAGE_PLAYBOOK.md",
            "\nCodex cannot merge. Antigravity may merge reviewed work to main.\n",
        )
        self._assert_fails(self.drift.check_grant_wording(self.repo), "Antigravity may merge")

    def test_check1_fails_on_seeded_table_row_grant(self) -> None:
        self._append(
            "project_agents/AGENT_MATRIX.md",
            "\n| Claude CLI | Gatekeeper for POC merges |\n",
        )
        self._assert_fails(self.drift.check_grant_wording(self.repo), "AGENT_MATRIX.md")

    def test_check1_fails_on_stale_allowlist_entry(self) -> None:
        path = self.repo / "project_agents" / "START_HERE.md"
        lines = path.read_text(encoding="utf-8").splitlines(keepends=True)
        lines = [line for line in lines if "ChatGPT remains CTO/orchestrator" not in line]
        path.write_text("".join(lines), encoding="utf-8")
        self._assert_fails(self.drift.check_grant_wording(self.repo), "stale allow-list entry")

    def test_check1_fails_on_tampered_allowlist_text(self) -> None:
        path = self.repo / "project_agents" / "authority_drift_allowlist.json"
        data = json.loads(path.read_text(encoding="utf-8"))
        data["entries"][0]["text"] += " Cursor CLI may merge."
        path.write_text(json.dumps(data, indent=2), encoding="utf-8")
        self._assert_fails(self.drift.check_grant_wording(self.repo), "text/hash mismatch")

    # check 2: prose tool names -----------------------------------------
    def test_check2_fails_when_named_tool_has_no_registry_entry(self) -> None:
        self._edit_registry(lambda d: d["tools"].pop("duet"))
        self._assert_fails(self.drift.check_prose_tool_names(self.repo), "'Duet'")

    def test_check2_fails_when_claude_is_named_without_any_claude_entry(self) -> None:
        def drop(d):
            d["tools"].pop("claude-poc-lead")
            d["tools"].pop("claude-cli-poc-builder")
        self._edit_registry(drop)
        self._append("project_agents/AGENT_MATRIX.md", "\nClaude reviews this lane.\n")
        self._assert_fails(self.drift.check_prose_tool_names(self.repo), "'Claude'")

    def test_check2_ignores_path_like_tool_directories(self) -> None:
        def drop(d):
            d["tools"].pop("claude-poc-lead")
            d["tools"].pop("claude-cli-poc-builder")
        self._edit_registry(drop)
        self._append("project_agents/AGENT_MATRIX.md", "\nSee `.Claude/skills/x/SKILL.md` and `Claude/notes.md`.\n")
        self.assertEqual(self.drift.check_prose_tool_names(self.repo), [])

    # check 3 and registry rule -----------------------------------------
    def test_check3_fails_when_rules_file_changes(self) -> None:
        self._append("project_documentation/poc/POC_20_Operating_Rules.md", " ")
        self._assert_fails(self.drift.check_rules_consistency(self.repo), "differs from overlay pin")

    def test_check3_fails_when_override_line_changes(self) -> None:
        path = self.repo / "project_agents" / "USAGE_PLAYBOOK.md"
        text = path.read_text(encoding="utf-8").replace("section 1.", "section 2.", 1)
        path.write_text(text, encoding="utf-8")
        self._assert_fails(self.drift.check_rules_consistency(self.repo), "USAGE_PLAYBOOK.md line 1")

    def test_check3_fails_when_poc_scope_entry_missing(self) -> None:
        self._edit_registry(lambda d: d["tools"].pop("claude-cli-poc-builder"))
        self._assert_fails(self.drift.check_rules_consistency(self.repo), "claude-cli-poc-builder")

    def test_registry_rule_fails_on_poc_scope_authority_flag(self) -> None:
        self._edit_registry(lambda d: d["tools"]["claude-cli-poc-builder"].update({"mayMerge": True}))
        self._assert_fails(self.drift.check_rules_consistency(self.repo), "mayMerge")
        self._assert_fails(self.agent_pack.validate_agent_pack(self.repo), "mayMerge")

    def test_registry_rule_fails_on_poc_scope_gatekeeper_role(self) -> None:
        self._edit_registry(lambda d: d["tools"]["claude-poc-lead"]["roles"].append("gatekeeper"))
        self._assert_fails(self.drift.check_rules_consistency(self.repo), "gatekeeper")

    def test_registry_rule_fails_on_stood_down_tool_in_legal_lists(self) -> None:
        self._edit_registry(lambda d: d["legalCombinations"]["verifierTools"].append("duet"))
        self._assert_fails(self.drift.check_rules_consistency(self.repo), "legalCombinations")

    # check 4 and overlay presence --------------------------------------
    def test_check4_fails_on_hand_edited_generated_adapter(self) -> None:
        self._append(".cursor/agents/platform-code-reviewer.md", "\nYou are the final gatekeeper.\n")
        self._assert_fails(self.drift.check_generated_trees(self.repo), ".cursor/")

    def test_check4_fails_on_stray_generated_file(self) -> None:
        (self.repo / ".codex" / "agents" / "rogue.toml").write_text('name = "rogue"\n', encoding="utf-8")
        self._assert_fails(self.drift.check_generated_trees(self.repo), "rogue.toml")

    def test_overlay_removed_from_generated_skill_fails_validation(self) -> None:
        overlay = self.drift.load_overlay(self.repo)
        path = self.repo / ".agents" / "skills" / "kafka" / "SKILL.md"
        path.write_text(path.read_text(encoding="utf-8").replace(overlay, ""), encoding="utf-8")
        errors = self.agent_pack.validate_agent_pack(self.repo)
        self._assert_fails(errors, "POC authority overlay exactly once")
        self._assert_fails(errors, "authority drift (4)")

    def test_missing_overlay_fails_full_pack_validation(self) -> None:
        (self.repo / "project_agents" / "POC_AUTHORITY_OVERLAY.md").unlink()
        self._assert_fails(self.agent_pack.validate_agent_pack(self.repo), "missing PACK-2 POC authority overlay")

    def test_overlay_presence_counts_exactly_once(self) -> None:
        self.assertEqual(self.drift.overlay_presence_errors("x", "A", "A"), [])
        self.assertTrue(self.drift.overlay_presence_errors("x", "", "A"))
        self.assertTrue(self.drift.overlay_presence_errors("x", "A A", "A"))


if __name__ == "__main__":
    unittest.main()
