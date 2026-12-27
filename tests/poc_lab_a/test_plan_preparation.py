"""Plan-only contract coverage through the existing CLI; no lab calls."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


class PlanPreparationTest(unittest.TestCase):
    def test_plan_lists_full37_and_explicit_partial_components_without_credit(self):
        root = Path(__file__).resolve().parents[2]
        with tempfile.TemporaryDirectory() as temp:
            result = subprocess.run([sys.executable, str(root / "tests/poc_lab_a/run_a.py"),
                                     "--workbook", str(root / "project_documentation/poc/AmrudAi NMS POC Test Cases v2.2.xlsx"),
                                     "--evidence-root", temp, "--plan"], capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            plan = json.loads(result.stdout)
            self.assertEqual("PLAN_ONLY", plan["mode"])
            self.assertEqual(37, len(plan["cases"]))
            self.assertTrue(all(r["live_adapter"] is False and r["product_outcome"] == "NOT_RUN" for r in plan["cases"]))
            sec = next(r for r in plan["cases"] if r["id"] == "POC-SEC-03")["partial_preparation"]
            self.assertEqual("HTTP403_ONLY", sec["strict_denial_oracle"])
            self.assertEqual("BLOCKED", sec["literal_delete"])
            self.assertEqual("PROPOSAL_ONLY", sec["retire_variant"])
            self.assertEqual([], list(Path(temp).iterdir()))
