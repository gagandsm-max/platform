import importlib.util, sys
from pathlib import Path
ROOT = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("harness_metric_selector", ROOT / "harness_metric_selector.py")
mod = importlib.util.module_from_spec(spec); sys.modules[spec.name]=mod; spec.loader.exec_module(mod)
html = mod.ENTITY_MONITORING_FIXTURE
sel = mod.correct_scrape_metric_selector(html)
row = mod.observation_row_from_fixture(html)
mod.assert_metric_identity(sel, row, metric_id="system.cpu.utilization", label_re=r"CPU utilization\s*\(%\)", expected_value="42.5", expected_seq="seq-fresh-001")
# Prove first-select still wrong
broken = mod.broken_scrape_first_select(html)
assert broken["id"] == "entity-lifecycle-filter"
# Prove patched source no longer uses first-select scrape
mjs = (ROOT / "authenticated_ui_readback.executable.mjs").read_text()
assert "querySelector('#entity-metric-selector')" in mjs
assert "querySelector('select')" not in mjs
assert "metricSelectedValue" in mjs
assert "|| /CPU utilization" not in mjs  # no permissive text fallback for unitPresented
print("CORRECTED_OK DEF-016-003")
