# Keycloak identity-provider operations

Owner campaign: `CUR-LIVE-IDENTITY-CLOSURE-11`.
Catalogue: OSS-010.

## Selected artifact

- Version: **26.8.2**
- Image: `quay.io/keycloak/keycloak:26.8.2@sha256:7e66a96e4739239070aeaf72e4c5decf0f7f682cfc725b9f7ea2b336eaba38b3`
- linux/amd64 manifest: `sha256:75b5c435a83b530caba5923922f93d47b2e3f8b4ad9e79200581122996653e55`
- Source: official Quay.io Keycloak organization
- Licence: Apache-2.0 top-level; transitive SBOM/CVE scan required before redistribution
- Support: current supported minor at selection time; upgrade when Keycloak publishes the next minor

## Local synthetic installation

1. Acquire the canonical runtime lease. Do not interrupt foreign workloads.
2. From the repository root:
   ```bash
   make certs
   docker compose -f compose.yaml -f compose.keycloak.yaml \
     --profile dev --profile identity up -d
   ```
3. Confirm Keycloak realm import:
   ```bash
   curl -fk https://auth.platform.test:28445/realms/platform/.well-known/openid-configuration
   ```
4. Seed Core directory grants after migrations:
   ```bash
   docker exec -i platform-postgres psql -U platform_app -d platform \
     < deploy/docker/keycloak/sql/02-core-directory-seed.sql
   ```
5. Open `https://127.0.0.1:23000/`, choose Sign in, authenticate as `synthetic-operator`.

Detailed compose notes: `deploy/docker/keycloak/README.md`.

## Production installation checklist

1. Pin the exact digest above or a later Master-approved digest after CVE/SBOM review.
2. Provision a dedicated PostgreSQL database and least-privilege role for Keycloak only.
3. Supply admin, DB and OIDC client secrets from the approved secret store. No source defaults.
4. Terminate TLS for the public hostname; keep HTTPS-only and HSTS.
5. Configure Core:
   - `PLATFORM_OIDC_ISSUER_URI`
   - `PLATFORM_OIDC_AUDIENCE`
   - `PLATFORM_OIDC_PROVIDER_INSTANCE_ID`
   - `PLATFORM_BROWSER_SESSION_ENABLED=true`
   - `PLATFORM_BROWSER_OIDC_CLIENT_ID`
   - `PLATFORM_BROWSER_OIDC_CLIENT_SECRET`
6. Import or recreate the confidential `platform-ui` client with PKCE S256 and exact redirect URIs.
7. Map IdP subjects into `platform.identity_mapping`. Never authorize from Keycloak roles.
8. Include Keycloak DB volume in backup/restore and rehearse recovery.
9. Verify IdP outage behaviour: browser login fails closed; bearer APIs keep their documented JWT validation behaviour.

## Upgrade and persistence

- Persist the Keycloak PostgreSQL volume.
- Apply Keycloak minor upgrades after reading the official upgrading guide.
- Re-pin the image digest and re-run SBOM/CVE review on each selected upgrade.
- Do not share unrestricted database authority with Core.
