# POC build-compare delta list format (proposal)

POC / NOT_CERTIFIED. Stage A tooling contract only. Not a product API.

## Purpose

When comparing an expanded **release** Spring Boot fat JAR against a **lab** fat JAR,
byte-identical same-flavour pairs are required, but cross-flavour archives are expected
to differ. Those differences must be enumerated in an **explicit reviewed delta list**.
Any expanded path, class, resource, Boot index row, manifest attribute, layer entry or
nested dependency digest that is not explained by the list is a FAIL.

## Schema: `POC_BUILD_COMPARE_DELTA_V1`

JSON file, UTF-8, no comments. Required top-level keys:

| Field | Type | Meaning |
|---|---|---|
| `schema` | string | Exactly `POC_BUILD_COMPARE_DELTA_V1` |
| `label` | string | `POC / NOT_CERTIFIED` |
| `release_artifact_role` | string | Human role name, e.g. `core-release` |
| `lab_artifact_role` | string | Human role name, e.g. `core-lab` |
| `allowed` | array | Reviewed allowed differences (see below) |
| `forbidden_in_release` | array of strings | Paths/class names that must be absent from release (in addition to hard-coded seam rules) |
| `notes` | string | Optional reviewer notes (no secrets) |

### `allowed[]` entries

Each object:

| Field | Type | Meaning |
|---|---|---|
| `path` | string | Exact archive entry path (forward slashes), or `NESTED:<jar-name>` for nested dependency identity |
| `kind` | string | One of: `lab_only`, `release_only`, `content_diff`, `manifest_attr`, `boot_index`, `layer`, `nested_digest` |
| `reason` | string | Non-empty reviewed rationale (engineering source root / factory / provisional class / etc.) |
| `sha256_release` | string\|null | Optional 64-hex when kind needs content identity |
| `sha256_lab` | string\|null | Optional 64-hex |

Rules enforced by the tool:

1. Every observed release↔lab difference must match exactly one `allowed` entry (`path` + `kind`).
2. Duplicate `path`+`kind` rows FAIL.
3. An `allowed` row that does not correspond to an observed difference is reported as unused (FAIL unless `strict_unused=false` is set — default **strict**: unused rows FAIL to keep the list honest).
4. `lab_only` paths must not appear in release; `release_only` must not appear in lab.
5. Unexplained shared-byte drift of the outer archives (same flavour pair) is always FAIL and cannot be waived by this file.
6. Schema/types are validated: `kind` must be one of the listed values; `reason` non-empty; unsupported kinds **fail closed**.
7. When `sha256_release` and/or `sha256_lab` are supplied (non-null), they must be 64-hex and **must equal** the real archive entry bytes. Wrong pins FAIL (BC477-04). Omitting the fields leaves pin enforcement inactive for that row.

## Example (illustrative only)

```json
{
  "schema": "POC_BUILD_COMPARE_DELTA_V1",
  "label": "POC / NOT_CERTIFIED",
  "release_artifact_role": "core-release",
  "lab_artifact_role": "core-lab",
  "forbidden_in_release": [
    "BOOT-INF/classes/com/platform/core/licensing/EngineeringGrantParser.class"
  ],
  "allowed": [
    {
      "path": "BOOT-INF/classes/com/platform/core/licensing/EngineeringGrantParser.class",
      "kind": "lab_only",
      "reason": "Engineering-only parser compiled into lab flavour source root"
    }
  ],
  "notes": "Spike example; not an approved product delta."
}
```

## Non-goals

- Does not authorize product code, signers, keys, grants or trust rows.
- Does not replace SBOM / licence review.
- Does not claim Stage B or parent workbook credit.
