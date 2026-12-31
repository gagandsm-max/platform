# NCM v1 design (Stage 1)

POC / NOT_CERTIFIED. Scope: SSH configuration backup, versions, diff and change detection, read through Core REST. No push, approval, rollback or compliance (Stage 2).

## What `main` does not have

| Assumed | On `main` | Choice made here |
|---|---|---|
| A credential profile service | None. Discovery stores only a reference string; the Sensor resolver returns "not implemented" | Build the minimum of `Platform_05` section 11: a `credential_profile` table with an encrypted secret, used only by NCM |
| A recurring-assignment path to the Sensor | None. No operator route publishes schedules | Copy the discovery seam: the Sensor pulls a task over mTLS and runs it in its scheduler with class `NCM` |
| An alert or incident seam | No alert or incident table or API | A changed version is flagged and listed by `GET .../ncm/changes`. No alert is raised |

## Data (migration V023)

Names follow `Platform_17` section 15.2.

- `credential_profile`: tenant, id, type `SSH`, name, username, auth kind (`PASSWORD` or `PRIVATE_KEY`), sealed secret.
- `ncm_device`: one per entity. Vendor, SSH port, credential profile, Sensor, interval, host key policy and fingerprint, enabled, next run.
- `ncm_job`, `ncm_job_target`: one open target per entity; a lease generation rejects late results.
- `ncm_config_version` (immutable): content hash, size, captured time, previous version, Sensor.
- `ncm_config_content`: the configuration, gzip then AES-256-GCM.

**Deviation from `Platform_17`:** it asks for `UNIQUE (tenant, entity, scope, content_hash)`. That would make a revert (A, B, A) impossible to record. A capture is compared with the latest version only, and there is no such constraint. The Master needs a correction.

## Secrets

- Core reads a 32-byte key (raw 32 bytes or base64 encoding of 32 bytes) from the file named by `PLATFORM_SECRET_KEY_FILE`. Leave it empty by default when no key is installed: Core starts normally and refuses saving device credentials, configurations, and mail passwords (`HTTP 503`, `NCM_SECRET_KEY_UNAVAILABLE`). Never commit a key to Git or generate one ephemerally inside container `/tmp`.
- To enable sealed secrets in Compose (`core` and HA `core-standby`), create the key file **once** outside the container and outside Git, owned by the `platform` container user (`UID 100`, `GID 101`, mode `0400` in a `0700` directory):
  ```bash
  sudo install -d -m 0700 -o 100 -g 101 /etc/platform/secrets
  (umask 077 && openssl rand -base64 32 | tr -d '\r\n' | sudo tee /etc/platform/secrets/secret.key >/dev/null && printf '\n' | sudo tee -a /etc/platform/secrets/secret.key >/dev/null)
  sudo chown 100:101 /etc/platform/secrets/secret.key
  sudo chmod 0400 /etc/platform/secrets/secret.key
  ```
- Mount the **same** host file read-only (`:ro`) into both `core` and `core-standby` (for example via a gitignored local `compose.override.yaml` mounting `/etc/platform/secrets/secret.key:/run/platform/secret.key:ro`) and set `PLATFORM_SECRET_KEY_FILE=/run/platform/secret.key` so standby failover keeps stored credentials and mail logins readable.
- Secrets and configurations are sealed with AES-256-GCM. The associated data binds tenant and record id, so a sealed value cannot be moved.
- No API returns a secret. It leaves Core only in the task response to the assigned Sensor over mTLS, and is not written to job rows or logs. The Sensor keeps it in memory for that one job.
- Configurations contain secrets. Stored content is complete; API output and diffs replace secret lines with `<redacted:xxxxxxxx>`, a keyed digest, so a changed secret still shows as a change. The patterns are best effort, so `ncm.read` must be treated as sensitive.

## SSH on the Sensor

- `golang.org/x/crypto/ssh` (OSS-025), pinned to v0.55.0.
- Host key: `STRICT` by default (the SHA-256 fingerprint must be configured). `ACCEPT_NEW` records the first key seen and refuses a different one afterwards.
- The command comes from a table compiled into the Sensor. Core and users send a vendor id only, never a command, so there is nothing to inject.
- One `exec` request, no shell or PTY.

| Vendor id | Command |
|---|---|
| `cisco_ios`, `cisco_nxos`, `arista_eos` | `show running-config` |
| `juniper_junos` | `show configuration \| display set \| no-more` |
| `fortinet_fortios` | `show full-configuration` |
| `linux` | `cat` of a fixed list of files under `/etc` |

The account must already be allowed to show the configuration; there is no enable password step. Nothing here has been tried on a real device.

Change detection ignores vendor timestamp lines, which are removed before storing.

## REST

| Method and path under `/api/v1/tenants/{tenantId}` | Permission |
|---|---|
| `POST`, `GET /credential-profiles` | `credential.edit`, `credential.use` |
| `PUT`, `GET /entities/{entityId}/ncm` | `ncm.backup`, `ncm.read` |
| `POST /ncm/jobs`, `GET /ncm/jobs` | `ncm.backup`, `ncm.read` |
| `GET /entities/{entityId}/configs`, `.../configs/{versionId}` | `ncm.read` |
| `GET /ncm/diffs?from=&to=` | `ncm.read` |
| `GET /ncm/changes` | `ncm.read` |

Sensor (mTLS): `POST /api/v1/sensor/ncm/tasks`, `POST /api/v1/sensor/ncm/results`.

The device address is the entity's primary management endpoint.

## Limits

| Limit | Value |
|---|---|
| Configuration size | 4 MiB, enforced by Sensor and Core |
| SSH connect / whole job | 10 s / 60 s |
| Interval | default 24 h, minimum 5 min |
| Versions kept per device | 100 |
| Diff | 40,000 lines per side |

## Known limits of v1

- No key rotation: stored values are sealed with one key, and replacing the key file makes them unreadable. A re-encryption step is needed before rotation.
- The key file's permissions are not checked (mounted secrets are often broadly readable inside a container). Whoever can read it can open a database backup's sealed values.
- NCM audit events go through the platform's audit emitter, which writes structured logs only; there is no durable audit store on `main`.
- Stored configuration is bounded per tenant (`platform.ncm.max-stored-bytes`, default 5 GiB, compressed and sealed). At the limit a changed configuration is not stored and the job fails with `NCM_STORAGE_LIMIT`. This is not the 80% volume watermark, which Core does not implement yet.
- Change detection compares a keyed digest, which is never returned by the API.
