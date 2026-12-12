"""Pure helpers for metric-selector scrape regression (no browser runtime)."""
from __future__ import annotations

import re
from typing import Optional


ENTITY_MONITORING_FIXTURE = """
<div class="entity-monitoring" data-phase="ready">
  <select id="entity-lifecycle-filter" name="lifecycleState">
    <option value="" selected>Any lifecycle</option>
    <option value="ACTIVE">ACTIVE</option>
  </select>
  <select id="entity-metric-selector">
    <option value="system.cpu.utilization" selected>CPU utilization (%)</option>
    <option value="ifHCInOctets">ifHCInOctets instance 1 (Counter64)</option>
  </select>
  <table><tbody>
    <tr><td>2026-12-04T08:00:00.000Z</td><td>42.5</td><td>sensor</td><td>seq-fresh-001</td><td>AGENT</td></tr>
  </tbody></table>
  <p>Observation state OK; freshness FRESH (fresh).</p>
</div>
"""


def parse_selects(html: str) -> list[dict]:
    selects: list[dict] = []
    for m in re.finditer(r"<select\b([^>]*)>(.*?)</select>", html, flags=re.I | re.S):
        attrs = m.group(1)
        body = m.group(2)
        sid = None
        id_m = re.search(r'\bid=["\']([^"\']+)["\']', attrs, flags=re.I)
        if id_m:
            sid = id_m.group(1)
        options = []
        selected_value = None
        selected_label = None
        for om in re.finditer(r"<option\b([^>]*)>(.*?)</option>", body, flags=re.I | re.S):
            oattrs = om.group(1)
            label = re.sub(r"\s+", " ", om.group(2)).strip()
            vm = re.search(r'\bvalue=["\']([^"\']*)["\']', oattrs, flags=re.I)
            value = vm.group(1) if vm else ""
            options.append({"value": value, "label": label})
            if re.search(r"\bselected\b", oattrs, flags=re.I):
                selected_value = value
                selected_label = label
        if selected_value is None and options:
            selected_value = options[0]["value"]
            selected_label = options[0]["label"]
        selects.append(
            {
                "id": sid,
                "options": options,
                "selected_value": selected_value,
                "selected_label": selected_label,
            }
        )
    return selects


def broken_scrape_first_select(html: str) -> Optional[dict]:
    selects = parse_selects(html)
    return selects[0] if selects else None


def correct_scrape_metric_selector(html: str, selector_id: str = "entity-metric-selector") -> Optional[dict]:
    for sel in parse_selects(html):
        if sel.get("id") == selector_id:
            return sel
    return None


def observation_row_from_fixture(html: str) -> dict:
    m = re.search(
        r"<tr>\s*<td>(.*?)</td>\s*<td>(.*?)</td>\s*<td>(.*?)</td>\s*<td>(.*?)</td>\s*<td>(.*?)</td>",
        html,
        flags=re.I | re.S,
    )
    assert m, "observation row missing"
    return {
        "timestamp": m.group(1).strip(),
        "value": m.group(2).strip(),
        "source": m.group(3).strip(),
        "sequence": m.group(4).strip(),
        "protocol": m.group(5).strip(),
    }


def assert_metric_identity(sel: dict, row: dict, *, metric_id: str, label_re: str, expected_value: str, expected_seq: str) -> None:
    assert sel is not None
    assert sel["id"] == "entity-metric-selector"
    assert sel["selected_value"] == metric_id, sel
    assert re.search(label_re, sel["selected_label"] or ""), sel
    # Required: rendered observation matches; no text-fallback substitution for metric identity.
    assert row["sequence"] == expected_seq
    assert row["value"] == expected_value
