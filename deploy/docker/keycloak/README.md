# Isolated Keycloak deployment (OSS-010)

Campaign `CUR-LIVE-IDENTITY-CLOSURE-11`.

## Selected distribution

| Field | Value |
| --- | --- |
| Product | Keycloak |
| Catalogue | OSS-010 |
| Version | 26.8.2 |
| Official source | https://www.keycloak.org/downloads and https://quay.io/repository/keycloak/keycloak |
| Image | `quay.io/keycloak/keycloak:26.8.2@sha256:7e66a96e4739239070aeaf72e4c5decf0f7f682cfc725b9f7ea2b336eaba38b3` |
| linux/amd64 manifest | `sha256:75b5c435a83b530caba5923922f93d47b2e3f8b4ad9e79200581122996653e55` |
| Licence | Apache-2.0 top-level; transitive dependency scan required before distribution |
| Support status | Current supported minor line as of selection. Keycloak supports only the latest minor for security patches. |
| Known fixed CVEs in 26.8.2 | Includes CVE-2026-117691 and the November 2026 security set published with 26.8.2. Earlier 26.8.x builds are not selected. |

Do not use `:latest`. Do not use third-party image mirrors.

## Architecture boundary

- Keycloak authenticates identity.
- Platform directory grants authorize tenants and resources.
- Keycloak realm roles are never Platform permissions.
- Core PostgreSQL and Keycloak PostgreSQL are separate databases and credentials.
- Browser session tokens stay server-side on Core.
- Stateless bearer `/api/**` behaviour is preserved.

## Synthetic qualification bring-up

Requires the canonical runtime lease. Do not interrupt foreign workloads.

```bash
docker compose -f compose.yaml -f compose.keycloak.yaml \
  --profile dev --profile identity up -d
```

Issuer used by Core and discovery:

`https://auth.platform.test:28445/realms/platform`

`auth.platform.test` must resolve to `127.0.0.1` on the browser host. Core receives `extra_hosts: auth.platform.test:host-gateway` from the overlay (avoid `*.localhost`, which Java 21 forces to loopback inside containers).

After Core migrations, seed the Core directory only:

```bash
docker exec -i platform-postgres \
  psql -U platform_app -d platform \
  < deploy/docker/keycloak/sql/02-core-directory-seed.sql
```

Synthetic accounts (qualification only):

| Username | Password | Platform mapping |
| --- | --- | --- |
| `synthetic-operator` | `synthetic-operator-password-change-in-prod` | authorized subject `018f0e11-0000-7000-8000-0000000000aa` |
| `synthetic-denied` | `synthetic-denied-password-change-in-prod` | mapped subject with no grants |

Client:

- id `platform-ui`
- secret `synthetic-platform-ui-client-secret`
- redirect `https://127.0.0.1:23000/login/oauth2/code/platform`
- PKCE S256
- audience mapper `platform-core-api`

Never publish these synthetic values as production secrets.

## Production requirements

1. Replace every synthetic password and client secret with a secret reference.
2. Terminate TLS with a managed certificate; keep UI and IdP HTTPS-only (no port 80).
3. Persist `platform_keycloak_pg_data` and include it in backup/restore runbooks.
4. Pin the exact image digest above or a later Master-approved digest after SBOM/CVE review.
5. Set `PLATFORM_OIDC_ISSUER_URI`, `PLATFORM_OIDC_AUDIENCE`, and browser client settings from deployment configuration, not source defaults.
6. Keep Keycloak DB credentials distinct from Core `platform_app`.
7. Plan upgrades per Keycloak minor release notes; only the current minor receives security patches.
8. Re-run transitive SBOM/CVE review before redistributing a Keycloak package.

## Resource planning (local synthetic)

| Service | CPU limit | Memory limit |
| --- | --- | --- |
| keycloak-postgres | 0.5 | 512 MiB |
| keycloak | 1.0 | 1024 MiB |
| keycloak-proxy | 0.25 | 128 MiB |

Production sizing is capacity-plan owned and is not certified by this synthetic profile.

## Failure behaviour expectations

- IdP down: browser login and session refresh fail closed; UI must not fabricate authentication success.
- Bearer machine APIs continue to validate JWTs against the configured issuer/JWKS when reachable, and reject when not.
- Restoring Keycloak and JWKS reachability restores login without changing Platform directory grants.
