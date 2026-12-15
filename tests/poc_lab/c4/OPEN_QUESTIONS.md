# WO-C4 OPEN questions — POC / NOT_CERTIFIED

Rules from issue comments `7732057053` and `7732067281` that are ambiguous or missing for a byte-identical reference implementation. **No guess was coded**; each item is fail-closed as noted in `canonical.py` / vectors.

1. **MonitorTemplate wire shape (clarification 7732067281).** Quote: `monitor_templates MUST retain the existing MonitorTemplate contract's numeric JSON INTEGER tokens and null optional protocol branches.` and `Existing template integer ranges/validators and canonical planSha256 remain authoritative`. The C4 text does not enumerate the MonitorTemplate fields, optional-null branches, or integer ranges. **OPEN:** exact field list, optionality, integer bounds, and planSha256 algorithm. This reference accepts only an opaque JSON array under `monitor_templates` whose elements are objects whose values are recursively limited to: objects, arrays, UTF-8 strings, JSON integers, and JSON null — and still rejects floats/exponents/unknown top-level plan fields. It does **not** claim MonitorTemplate semantic validity or planSha256 recomputation.

2. **Closed enums for assumption/coefficient `conservative_direction` and `sensitivity`.** Quote: `unknown direction/sensitivity denies`. Allowed literals are not listed. **OPEN:** closed string sets. This reference requires nonempty printable-ASCII strings in length 1..2048 and rejects empty/unknown-by-absence only; it does not invent enum members.

3. **Scope ID validators.** Quote: `IDs use existing canonical validators`. Exact patterns for `run_id`, `deployment_uuid`, `tenant_uuid`, `sensor_id` are not in the C4 text. **OPEN.** This reference enforces: `deployment_uuid`/`tenant_uuid`/each `entity_ids[]` as lowercase UUID hex-with-hyphens; `sensor_id` and `run_id` as printable ASCII length 1..128 matching `[A-Za-z0-9._:-]+` as a **provisional** shape pending the authoritative validators — flagged provisional in code comments, not claimed as product authority.

4. **JSON depth counting.** Quote: `depth16`. Whether the root object counts as depth 1 is not explicit. **OPEN.** This reference counts the root artifact object as depth 1 and rejects when any node would exceed 16.

5. **Decimal trailing zeros.** The proposal forbids exponents and leading zeros, but does not explicitly ban fractional trailing zeros (e.g. `1.10`). The WO-C4 adversarial brief requires REJECT vectors for trailing zeros. **OPEN vs proposal text;** vectors treat trailing fractional zeros as REJECT under rule `decimal_trailing_fraction_zeros` until Lead/Codex clarifies.

6. **`resources.*.storage_resource_id` format.** Not specified beyond presence among exact keys. **OPEN.** Treated as nonempty printable ASCII 1..256 pending catalogue.

7. **Envelope vs artifact size bound.** Quote: `Maximum encoded artifact262144bytes`. Whether the bound applies to the artifact object alone (as hashed) or the full envelope is slightly ambiguous given envelope wrapper fields. **OPEN.** This reference applies 262144 to the canonical **artifact** bytes (the hashed object), matching `artifact_sha256 is SHA256 of the canonical artifact object only`.
