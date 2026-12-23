---
name: device_pack_authoring
description: Device Pack schema, identification, mappings, versioning, certification/provenance and test-lab semantics.
---

<!-- generated from project_agents/skills/device_pack_authoring/SKILL.md sha256:712ecc0ce4c6dbcff0033f0bded2f2ea416176683d4342a55aef33fbab253335 -->

POC authority overlay v1 (source `project_agents/POC_AUTHORITY_OVERLAY.md`, injected by `project_agents/tools/sync_agents.py`; rules `project_documentation/poc/POC_20_Operating_Rules.md` sha256:d88b2c9968dff34ae01ca9ab2b4dea98cc6885c8304f353ffc96339b322e9d07). For POC work on issue #391 that rules file is read on top of this text, as its section 1 says, and this text gives no tool authority. No tool, agent or skill has merge, certification, approval or gatekeeper authority: the Founder decides acceptance, the POC Lead coordinates, and a review is APPROVE or CHANGES_REQUESTED at one exact head and is never a certification. Where this text names ChatGPT, ChatGPT + GitHub or a control plane as CTO, orchestrator, gatekeeper, certifier or merge authority, read it as the POC Lead coordinating and the Founder deciding; ChatGPT and Duet are stood down for the POC. Outside the POC, `project_documentation/AGENTS.md` governs unchanged.

# device_pack_authoring

## Purpose

Author Device Packs with correct identity/version, capability maps and fixture-proven parsers—so packs do not false-classify devices or ship unvalidated OID/API/CLI mappings.

## Use when

Creating/updating Device Packs, identification rules, SNMP/API/CLI maps, derived metrics, pack versioning/provenance or certification lab evidence. Required for `platform-device-pack-engineer`.

## Authoritative inputs

Always read:

1. Device Pack schema and SDK docs in-repo on the exact head
2. `Platform_23` Capability Pack / certification dimensional notes when present
3. `snmp_mib` / `device_control_protocols` Skills for protocol constraints
4. Existing golden fixtures and pack provenance fields
5. OSS catalogue constraints for pack tooling dependencies
6. `references/dimensional-certification.md` and fixtures/evals for Discovery/L1–L3/Topology/NCM dimensions and listed≠certified

If a certification harness dimension is not built, mark `UNVERIFIED`—specification ≠ certification.

## Invariants

- Pack identity/version is explicit; upgrades are compatibility-reviewed.
- Vendor/model/OS matching rules are deterministic and tested; ambiguous matches stay unresolved—not guessed.
- Capabilities declare what is supported (L1/L2/… dimensions when applicable)—no scalar “full support” lie.
- OID/API/CLI definitions live in the pack—not hard-coded ad-hoc in Core.
- Parser validation uses fixtures/golden data; negative tests for malformed payloads.
- Derived metrics state formulas and counter semantics (wrap, gauge vs counter).
- Firmware variance: pack documents tested trains; unknown firmware ⇒ safe fallback/`UNSUPPORTED`.
- Safe fallbacks never invent values; unsupported fields are explicit.
- Pack provenance (author, source, checksum/signature as implemented) is retained.
- **No false device classification** to force a pack match.

## Required procedure

1. Define pack id/version and compatibility window with prior versions.
2. Write identification rules; add positive and near-miss negative fixtures.
3. Map capabilities and protocol definitions; mark gaps `UNSUPPORTED`.
4. Validate parsers against golden + malformed fixtures.
5. Document derived metric math and counter types.
6. Record firmware/OS coverage; define fallback behaviour.
7. Run pack tests in the available lab/harness; do not claim dimensional certification without evidence.
8. Publish provenance metadata required by schema.

## Negative / failure cases

- Matching “Cisco-like” sysObjectID to the wrong pack.
- Shipping OID tables without fixtures.
- Treating missing OID as zero traffic.
- Breaking older Agents/Sensors by incompatible pack major bump without migration notes.

## Security / tenant implications

Packs must not embed credentials. Pack install/update is signed/provenance-checked as implemented. Malicious pack content is a supply-chain risk—follow `sbom_provenance` / AppSec review for new tooling.

## Required evidence

- Fixtures and test results
- Identification positive/negative cases
- Version/compatibility notes
- Provenance fields
- Certification status honest (`UNVERIFIED` vs evidenced)
- Exact SHA

## Stop conditions

Stop when:

- Classification ambiguity would silently pick a pack
- Fixtures/negative tests absent
- Counter semantics undefined for rates
- Provenance requirements unmet

## Anti-patterns

- Copying vendor MIB dumps without validation
- “Works on my lab device” as estate certification
- Writer self-certifying pack GA

## Handoff / output

Return: pack version; test evidence; coverage caveats; nextOwner (pack verifier / network). Not MERGE_READY alone.

## Non-ownership

Does not own Sensor scheduler, invent Core forks for vendors, or declare dimensional certification without harness evidence. Owns pack authoring discipline.
