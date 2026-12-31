# Isolated lab operator login

POC / NOT_CERTIFIED. This configuration is only for the isolated `poc-lab` Compose project.

## Choice

The lab uses Keycloak 26.8.2 (OSS-010, Apache-2.0), pinned by digest. Keycloak adds 1024 MiB, bringing the sum of memory limits from 6144 MiB to 7168 MiB, within the 20 GiB lab budget. It receives 1 CPU: 0.25 CPU was unused, and 0.5 CPU from ClickHouse and 0.25 CPU from Kafka were reassigned. The total CPU limit is 7.5 CPU, the existing maximum.

Core keeps its normal OpenID Connect validation: RS256 signature, issuer, audience, and server-side tenant permissions. No custom token profile or authentication bypass is added. The existing pinned Core image supports this configuration.

## Security boundaries

- Keycloak serves HTTPS only and publishes no host port. Core, Keycloak, and the smoke runner communicate on `poc-lab-net`.
- Core trusts the per-run lab CA. The truststore password is passed directly to the Java process because `JAVA_TOOL_OPTIONS` prints its contents to the container log.
- Keycloak has its own server certificate. It does not receive the CA private key or another service's private key.
- Each smoke run generates a client secret and two user passwords. The committed realm template contains placeholders only.
- Keycloak's database is ephemeral. The named volume stores only Keycloak build artifacts and preserves the read-only root filesystem.
- No Keycloak administrator account is created.
- The confidential client enables the password grant only for automated lab login. A separate public client, `poc-lab-ui`, uses authorization code with PKCE for browser sign-in. Its only redirect is `https://127.0.0.1:41300/oidc/callback`.
- Browser sign-in stays on that loopback UI origin. The UI proxy forwards `/idp/` to Keycloak and keeps the issuer and audience Core already expects. Keycloak still publishes no host port.
- The public client has no secret. Access tokens stay in browser memory. The login transaction uses session storage only until the callback finishes.
- Access tokens expire after 300 seconds.
- `poc-lab-operator` can read the default tenant, create, read and update its entities, and read and create entity identifiers. It has no credential, tenant-administration, or other-tenant permissions.
- `poc-lab-denied` is authenticated but has no permissions.
- The directory seed does not restore disabled identities or revoked grants. Production deployments do not apply this seed.

## Smoke execution

`tests/stage1_smoke/run_smoke.sh` prepares the realm and certificate after generating the lab PKI. After the stack starts, it applies `operator-directory.sql` to the `poc-lab` PostgreSQL service, obtains tokens, and checks:

| Request | Expected HTTP status |
| --- | --- |
| Operator reads default-tenant entities | 200 |
| User without permissions reads default-tenant entities | 404 |
| Anonymous request | 401 |
| Operator reads another tenant's entities | 404 |

Core returns 404 for authorization denials to conceal tenant and resource existence. The smoke runner then sends the operator token with tenant API requests. Credentials and tokens are passed to curl through private files.

## Manual preparation

For an authorized manual lab run, after generating the per-run PKI:

```bash
bash tests/poc_lab_isolated/prepare_operator_login.sh /tmp/my-lab/certs /tmp/my-lab/keycloak /tmp/my-lab/lab.env
```

`prepare_operator_login.sh` also creates `keycloak/core/secret.key` once in the output directory and reuses it on re-runs so restarting or recreating containers keeps sealed credentials, configurations, and mail passwords readable. Make the files in `keycloak/server` readable by Keycloak (UID 1000) and `keycloak/core/secret.key` readable only by Core (UID 100, GID 101, mode `0400`), keeping private files mode `0600` or `0400`. Add a private Compose override mounting:

- `keycloak/server/poc-lab-realm.json` to `/opt/keycloak/data/import/poc-lab-realm.json`
- `keycloak/server/keycloak.crt` to `/run/poc-keycloak/keycloak.crt`
- `keycloak/server/keycloak.key` to `/run/poc-keycloak/keycloak.key`
- `keycloak/core/secret.key` to `/run/poc-ncm/secret.key`

All mounts must be read-only. If you run the isolated lab without mounting a secret key (and leave `PLATFORM_SECRET_KEY_FILE` empty), Core still starts and refuses saving mail logins or device credentials. After Core is healthy, apply the directory seed only to `poc-lab`:

```bash
docker compose -p poc-lab --env-file /tmp/my-lab/lab.env \
  -f tests/poc_lab_isolated/compose.poc-lab.yaml -f /tmp/my-lab/override.yaml \
  exec -T postgres sh -c 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
  < tests/poc_lab_isolated/operator-directory.sql
```
