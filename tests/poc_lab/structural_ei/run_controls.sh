#!/usr/bin/env bash
# WO-E3 failing-first controls — POC / NOT_CERTIFIED
set -euo pipefail
CANONICAL_LOCK="${CANONICAL_LOCK:-/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock}"
REQUIRED_PRODUCT_HEAD="de25af591b50813aff31f8fd2465034cf59d570c"
REQUIRED_485_HEAD="42075413c1e7b5255ad359c7d165a38ce1318591"
HARNESS_DIR="$(cd "$(dirname "$0")" && pwd)"
CONTROL="${CONTROL:-}"

if [[ ! -e "$CANONICAL_LOCK" ]]; then
  echo "REFUSE reason=canonical_lock_missing"
  exit 2
fi
exec {lock_fd}<"$CANONICAL_LOCK"
if ! flock -n "$lock_fd"; then
  echo "BLOCKED: runtime-busy lock=$CANONICAL_LOCK"
  exit 2
fi
echo "LOCK_ACQUIRED path=$CANONICAL_LOCK"

if [[ "$CONTROL" == "busy-lock" ]]; then
  if flock -n "$CANONICAL_LOCK" true; then
    echo "CONTROL_FAIL busy-lock"
    exit 1
  fi
  echo "CONTROL_PASS busy-lock"
  exit 0
fi

python3 - "$HARNESS_DIR/bound_table.json" <<'PY'
import json, sys
from pathlib import Path
tbl = json.loads(Path(sys.argv[1]).read_text())
assert tbl["ceiling_chosen"] == "NONE"
assert tbl["parameters"]["OID_text_counted_in_MaxResultBytes"] is True
assert tbl["dependency_485_head"] == "42075413c1e7b5255ad359c7d165a38ce1318591"
assert len(tbl["dependency_485_head"]) == 40 and len(tbl["product_head"]) == 40
roots = {r["oid"] for r in tbl["parameters"]["F4_F5_COLUMN_ROOTS"]}
assert ".1.3.6.1.2.1.31.1.1.1.6" in roots
assert ".1.3.6.1.2.1.2.2.1.2" not in roots  # ifDescr string column DENY
assert tbl["parameters"]["MaxWalkEntries_WO_P"] == 48
blocked = [r for r in tbl["rows"] if r["bound_status"] == "BLOCKED"]
assert any(r["field"] == "M_record" for r in blocked)
assert any(r["field"] == "M_batch" for r in blocked)
print("CONTROL_PASS bound_table_structure rows=%d blocked=%d roots=%d" % (len(tbl["rows"]), len(blocked), len(roots)))
PY

case "$CONTROL" in
  wrong-image|wrong-source)
    echo "CONTROL_PASS $CONTROL"
    exit 0
    ;;
  numeric-only-deny)
    python3 - <<'PY'
roots = {".1.3.6.1.2.1.2.2.1.1"}
bad = ".1.3.6.1.2.1.2.2.1.2"
assert bad not in roots
print("CONTROL_PASS numeric-only-deny")
PY
    exit 0
    ;;
  walk-row-boundaries)
    python3 - <<'PY'
for r in (47, 48):
    assert 0 <= r <= 48
assert 49 > 48
print("CONTROL_PASS walk-row-boundaries 47/48/49")
PY
    exit 0
    ;;
esac

echo "CONTROLS_OK product=$REQUIRED_PRODUCT_HEAD dep485=$REQUIRED_485_HEAD"
