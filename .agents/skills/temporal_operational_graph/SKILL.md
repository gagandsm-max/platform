---
name: temporal_operational_graph
description: Temporal operational graph, topology provenance/confidence and relationship history.
---

<!-- generated from project_agents/skills/temporal_operational_graph/SKILL.md sha256:b00bb959f4697a9dbcb166c4b06fd06cae3090cd2aa8ea943e07c1980bc1a216 -->

POC authority overlay v1 (source `project_agents/POC_AUTHORITY_OVERLAY.md`, injected by `project_agents/tools/sync_agents.py`; rules `project_documentation/poc/POC_20_Operating_Rules.md` sha256:d88b2c9968dff34ae01ca9ab2b4dea98cc6885c8304f353ffc96339b322e9d07). For POC work on issue #391 that rules file is read on top of this text, as its section 1 says, and this text gives no tool authority. No tool, agent or skill has merge, certification, approval or gatekeeper authority: the Founder decides acceptance, the POC Lead coordinates, and a review is APPROVE or CHANGES_REQUESTED at one exact head and is never a certification. Where this text names ChatGPT, ChatGPT + GitHub or a control plane as CTO, orchestrator, gatekeeper, certifier or merge authority, read it as the POC Lead coordinating and the Founder deciding; ChatGPT and Duet are stood down for the POC. Outside the POC, `project_documentation/AGENTS.md` governs unchanged.

# temporal_operational_graph

## Purpose

Maintain a tenant-scoped temporal operational graph of typed nodes/edges with provenance, valid-time semantics and contradiction handling—without unsupported causal inference.

## Use when

Graph schema changes, topology history, dependency edges, entity merge/split, graph query APIs, or RCA subgraphs. Required for `platform-knowledge-graph-engineer` work.

## Authoritative inputs

Always read:

1. Architecture / Mother sections on operational graph (not CMDB replacement semantics)
2. Existing graph schema and storage on the exact head—verify what is implemented
3. `topology_routing` and `Platform_20` identity/reconciliation rules
4. Tenant isolation requirements for graph APIs
5. Decision Register before inventing a new graph database

If bi-temporal store or GNN features are absent, mark `UNVERIFIED`.

## Invariants

- Nodes/edges are typed; unknown types fail closed or map explicitly.
- Tenant boundary on every read/write; no cross-tenant traversal.
- Provenance (source, method, actor) on edges.
- `first_seen` / `last_seen` (or equivalents) maintained.
- Confidence is stored and queryable.
- Valid-time vs ingest-time distinguished when both exist; otherwise document the single clock.
- Stale edges are labelled or expired—not presented as current without timestamps.
- Contradictory evidence co-exists under policy—not silent overwrite.
- Topology snapshots / dependency history support point-in-time questions as implemented.
- Entity merge/split follows reconciliation rules—never silent duplicate collapse.
- Late telemetry updates history honestly; does not fabricate earlier certainty.
- Graph churn must not flood notifications.
- Query safety: bounds, authz, no unbounded recursive walks without limits.
- **No unsupported causal inference** from edge presence alone.

## Required procedure

1. Confirm graph features on this SHA; list `UNVERIFIED` capabilities.
2. Define/extend types with provenance + confidence fields.
3. Implement valid-time/ingest-time handling as designed; test late updates.
4. Enforce tenant predicates; negative-test cross-tenant queries.
5. Handle stale and contradictory edges in API responses.
6. For merge/split: require explicit reconciliation evidence (`Platform_20`).
7. Bound queries (depth/limit); add abuse tests if API exposed.
8. Ensure RCA consumers treat graph edges as evidence with confidence—not proof.

## Negative / failure cases

- Overwriting LLDP edge with CDP without retaining contradiction.
- Cross-tenant edge via shared PE device ID mistake.
- Interpreting “depends_on” as proven root cause.
- Unbounded graph export to browser.
- Silent merge of two entities after hostname collision.

## Security / tenant implications

Graph reveals attack paths—RBAC on queries/exports. Mutations audited. No prompt/LLM privilege to rewrite edges. PII in node properties minimized.

## Required evidence

- Schema/type notes
- Tenant negative tests
- Stale/contradiction/late-data tests
- Query bounds
- Exact SHA; `UNVERIFIED` list

## Stop conditions

Stop when:

- Tenant isolation broken
- New graph DB implied without Decision Register
- Causal claims forced from weak edges
- Merge/split would silent-destroy provenance

## Anti-patterns

- Treating drawing-tool graphs as temporal truth
- Deleting history to “save storage” without policy
- Writer self-certifying graph completeness

## Handoff / output

Return: schema/temporal rules; test evidence; gaps; nextOwner (graph verifier). Not MERGE_READY alone.

## Non-ownership

Does not own GNN training authority, invent CMDB, or select graph DB tech casually. Owns temporal operational graph discipline.
