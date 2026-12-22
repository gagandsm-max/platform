# Synthetic fixture preparation for VERT-023

Writer-safe preparation only. Fixture execution does not satisfy VERT-023.

## Required identities

| Role | Keycloak username | Keycloak user id | Platform subject |
| --- | --- | --- | --- |
| Authorized operator | `synthetic-operator` | `a1000000-0000-4000-8000-000000000001` | `018f0e11-0000-7000-8000-0000000000aa` |
| Mapped, no grants | `synthetic-denied` | `a1000000-0000-4000-8000-000000000002` | `018f0e11-0000-7000-8000-0000000000ab` |

## Required inventory

| Object | Id |
| --- | --- |
| Tenant A (authorized) | `018f0e11-0000-7000-8000-0000000000a1` |
| Tenant B (unauthorized) | `018f0e11-0000-7000-8000-0000000000b1` |
| Entity in Tenant A | `018f0e11-0000-7000-8000-0000000000e1` |

## Required telemetry

| Kind | metric_id | Expected rendering |
| --- | --- | --- |
| Ordinary numeric | `system.cpu.utilization` | `42.5` with timestamp, quality, provenance |
| Counter64 | `.1.3.6.1.2.1.31.1.1.1.6.1` | exact `18446744073709551614` |

## Apply order once the runtime lease is free

1. `make certs` so `auth.platform.test` is in the platform-dev SAN.
2. Ensure host DNS maps `auth.platform.test` → `127.0.0.1` for the browser.
3. Start `compose.yaml` + `compose.keycloak.yaml` with profiles `dev` and `identity`.
4. Apply `sql/03-synthetic-inventory-and-metrics.sql` to Core PostgreSQL (tenants/entities first).
5. Apply `sql/02-core-directory-seed.sql` to Core PostgreSQL (directory grants reference tenants).
6. Apply `sql/04-synthetic-metric-observations.sql` to ClickHouse.
7. Execute the live Chromium workflow against `https://127.0.0.1:23010/`.

## Antigravity coordination

Use Antigravity writer-safe authentication/UI packets when published for this campaign.
Do not open restricted owner catalogues.
Preserve the original VERT-023 passing criteria. A mocked IdP or injected browser transport cannot PASS.
