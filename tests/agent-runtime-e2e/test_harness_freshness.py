import importlib.util, sys
from datetime import datetime, timedelta, timezone
from pathlib import Path
ROOT = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("harness_freshness", ROOT / "harness_freshness.py")
mod = importlib.util.module_from_spec(spec); sys.modules[spec.name]=mod; spec.loader.exec_module(mod)

now = datetime(2026, 12, 4, 12, 0, 0, tzinfo=timezone.utc)
aged = mod.Row("seq-aged-001", now - timedelta(minutes=45), 11.125)
fresh = mod.Row("seq-fresh-001", now - timedelta(minutes=2), 42.5)
rows = [aged, fresh]

assert mod.contradictory_stale_count(rows, now) == 0
assert mod.aged_count(rows, now) == 1
selected = mod.fresh_selection(rows, now)
assert selected.sequence_id == "seq-fresh-001"
assert selected.sequence_id != aged.sequence_id

# Core: live window with newest fresh → FRESH even if aged row present
state, freshness = mod.classify_core(
    rows, evaluated_at=now, to_exclusive=now + timedelta(minutes=1), freshness_threshold_seconds=300
)
assert (state, freshness) == ("OK", "FRESH"), (state, freshness)

# Core: live window with only aged newest → STALE (not disappearance)
state2, freshness2 = mod.classify_core(
    [aged], evaluated_at=now, to_exclusive=now + timedelta(minutes=1), freshness_threshold_seconds=300
)
assert (state2, freshness2) == ("STALE", "STALE"), (state2, freshness2)

# Core: historical window containing aged → HISTORICAL (not current STALE)
hist_to = now - timedelta(hours=2)
state3, freshness3 = mod.classify_core(
    [aged], evaluated_at=now, to_exclusive=hist_to, freshness_threshold_seconds=300
)
assert (state3, freshness3) == ("OK", "HISTORICAL"), (state3, freshness3)

script = (ROOT / "authenticated_readback.sh").read_text()
assert "AGED_SEQ" in script
assert "fresh_window_contains_aged" in script or "FRESH_HAS_AGED" in script
assert "AND t.ts <= now64(3, 'UTC') - INTERVAL 15 MINUTE\n     AND t.ts > now64(3, 'UTC') - INTERVAL 15 MINUTE" not in script
print("CORRECTED_OK DEF-016-004")
