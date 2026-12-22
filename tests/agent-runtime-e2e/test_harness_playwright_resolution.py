import json, re, sys
from pathlib import Path
ROOT = Path(__file__).resolve().parent
script = (ROOT / "authenticated_readback.sh").read_text()
pkg = json.loads((ROOT / "browser/package.json").read_text())
assert pkg["dependencies"]["playwright"] == "1.55.0"
assert not re.findall(r"/home/gagan/amrudai-evidence/cur-\d+", script)
assert "PLATFORM_E2E_PLAYWRIGHT_NODE_MODULES" in script
assert 'PW_DECLARED_VERSION="1.55.0"' in script
assert "fail closed" in script.lower() or "FAIL: Playwright" in script
# must not skip browser verification
assert "authenticated_ui_readback.executable.mjs" in script
assert "AUTHENTICATED-READBACK-SUMMARY.json" in script
print("CORRECTED_OK DEF-016-005")
