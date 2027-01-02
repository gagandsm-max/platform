# One-node install

POC / NOT_CERTIFIED. This install slice is for one clean Linux machine with Docker. It is not a certified production installer.

## What the script does

`scripts/install-one-node.sh`:

1. Checks for Linux, OpenSSL and Python. Starting services also requires Docker Compose and root.
2. Creates an install root, default `/var/lib/platform-install`, with random database, cache and keystore passwords.
3. Creates certificates once. The UI certificate includes loopback and the address or name chosen for this install.
4. Creates the sealing key once, outside the containers, and mounts that same file read-only into `core` and `core-standby`.
5. Writes the UI proxy so the operator UI is served over HTTPS.
6. Creates the first administrator, username `administrator`. The password is stored in the install root and is not printed.
7. Starts the standalone services. It does not start the HA standby.

Development passwords and development defaults are rejected. The installed Core runs with `PLATFORM_ENV=production` and development Sensor bootstrap enrollment turned off.

## Address for browser access

`PLATFORM_INSTALL_UI_HOST` is the address or DNS name operators type in the browser. The default is `127.0.0.1`, and the UI then listens only on loopback.

Set `PLATFORM_INSTALL_UI_HOST` before the first run to a DNS name or an IPv4 address that browsers on the customer network can reach. The script writes that HTTPS origin into the UI certificate, the sign-in redirect, the identity-provider client and the UI proxy. A DNS name publishes only the UI HTTPS port on the host. A chosen IPv4 address publishes that UI port on that address. Database, cache, Core, analytics and identity-provider ports stay unpublished.

The browser must trust the local install certificate authority. Sign-in uses HTTPS on that same origin. The identity provider stays on the internal network and is reached only through the UI proxy.

An unusable address or name stops the script before it writes secrets. A second run keeps the address chosen at the first run. Supplying a different address on a later run stops the script instead of replacing certificates.

IPv6 addresses are not accepted in this slice.

## Run it again

A second run keeps the existing data volumes, passwords, certificates, sealing key and UI address. It does not rotate them. If the install root is only partly written, the script stops instead of replacing those files.

If an install data volume already exists and the install root is missing or incomplete, the script stops before it creates new passwords, certificates or a sealing key. A different install root is refused for the same reason.

The administrator password is read from its file when the realm is written. Cache, trust-store and database passwords are not placed on process command lines. Keycloak stores the administrator account in its own PostgreSQL database and user, so a container restart does not restore the installed password after the administrator has changed it.

If the installed UI proxy configuration predates the block on `/api/v1/sensor/`, a later run adds only that block. It checks the result with `nginx -t` before replacing the file, keeps the previous file as `ui/nginx.conf.before-sensor-block` and recreates the UI container. If the check fails, or the file was edited so that the block cannot be placed safely, the run stops and the installed file is kept.

A later run does not change the Keycloak realm. On an install made before the administrator profile was filled in, Keycloak asks for an email address, first name and last name at the next browser sign-in. Enter them once and submit. Do this in a browser before using any script that signs in as the administrator, because such a script stops at that prompt.

## Raw flow retention on upgrade

The first start of this version over existing data applies a 7-day retention limit (TTL) to raw flow rows in `platform.flow_record_raw`. **Raw flow rows older than 7 days are deleted.**

To keep older rows, raise `CLICKHOUSE_FLOW_RAW_TTL_DAYS` before that first start. Add a line such as `CLICKHOUSE_FLOW_RAW_TTL_DAYS=30` to `install.env` in the install root. The value is a whole number of days from 1 to 3650. Raising it later does not bring deleted rows back.

The limit counts from the time reported by the exporting device. Core skips and counts flow records dated more than 30 days before, or more than 1 day after, the time they were received.

## Flow read permission on re-run

Re-running the installer over an install made before Top Talkers existed adds the tenant-wide `flow.read` permission for the installed administrator. It applies only while that administrator and its tenant membership are active. A `flow.read` grant that was revoked stays revoked. No other user or permission changes.

## Sensor enrollment and polling

The Sensors started by this slice still mount certificates and private keys created on the install host. That is not the enrollment contract. Platform_17 requires the Sensor to generate its key locally and submit a certificate request. Core must never receive the Sensor private key.

Core does not yet offer a customer Sensor enrollment API. `SensorControlService` can enroll a Sensor and bind a certificate, and `SensorEnrollmentAuthorityService` can issue and consume a short-lived single-use authority while storing only the token digest. Those services have no public enrollment route, and Core has no certificate-request signer. The Sensor enrollment client requires an explicit HTTPS endpoint; Platform_17 does not freeze that path. This slice does not invent that route, does not turn development bootstrap enrollment on, and does not ship a fixed or shared enrollment token.

Core registers the two bundled Sensors (`sensor-net-01` and `sensor-infra-01`) when it starts, from the public certificates the installer mounts into it. It only adds a Sensor that is missing: a disabled, revoked or rotated Sensor is left as the operator set it. An existing install gets the registration on the next installer run. Registration gives a Sensor no device scope. Development bootstrap enrollment stays off, and remote Sensors still need the enrollment path above.

Polling has a second gap. The only Sensor poll-assignment delivery in Core is the lab path, enabled only when lab polling is on and `PLATFORM_ENV=poc-lab`. That path is forbidden for this production install. A later change must add production poll assignment without enabling the lab path.

Smallest safe enrollment change, not implemented here:

1. Freeze one enrollment HTTPS path in the API contract.
2. Add a Core enrollment orchestrator that consumes one single-use authority per Sensor, accepts only a certificate request, signs it with the deployment certificate authority, enrolls the Sensor, binds the certificate fingerprint, and returns the certificate and authority bundle. The response must not contain a private key.
3. Have the install create a distinct random authority for each Sensor, store only what the Sensor needs to present once, and never reuse one token across Sensors.
4. Stop generating Sensor private keys on the install host.
5. Add a production poll-assignment path that is separate from the lab path.

Until that contract exists, an installed system cannot securely enroll further Sensors or show polling data.

## Linux Agents (opt-in)

Agents use the remote Sensor path below, so set `PLATFORM_INSTALL_SENSOR_HOST` first. The install then also listens for Agent telemetry on port `9444` (`PLATFORM_SENSOR_AGENT_PORT`). Each Agent host needs to reach both ports.

1. On the install host, issue one token per Agent host: `sudo ./scripts/issue-sensor-token.sh --role AGENT --count 100 --ttl 86400`. Each token works once and expires.
2. On each Agent host, install the package (`.deb` or `.rpm`), copy over the install CA certificate (`certs/ca.crt` in the install root), and run as root, with that host's token on standard input:

       /opt/platform/agent/platform-agent-linux enroll --core-url https://<SENSOR_HOST>:9443 --ca ca.crt < token
       systemctl enable --now platform-agent

   The host creates its own private key. Core registers the Agent, adds a server entity named after the host, and assigns the Agent to the infrastructure Sensor. For many hosts, run the same two commands through your configuration management tool, one token per host.
3. Agent certificates last 90 days and are not renewed automatically. Before or after expiry, issue `--role AGENT --renew <agent-id>`, run `enroll` again on that host and restart the Agent. The Agent and server entity stay the same.

## Remote Sensor path (opt-in)

By default the one-node install publishes only the UI HTTPS port (`443`) and keeps Core's dedicated Sensor connector off and unpublished.

To allow a Sensor running on another machine to enroll and connect directly to Core over TLS/mTLS:

1. Set `PLATFORM_INSTALL_SENSOR_HOST` to the IPv4 address or DNS name reachable by remote Sensors (and optionally `PLATFORM_SENSOR_HOST_PORT`, default `9443`) before running `scripts/install-one-node.sh`. This works on a first install and on a later run over an existing install. It creates a separate server certificate for that address, signed by the install CA, and a separate Sensor enrollment CA (`sensor-ca.crt` / `sensor-ca.key`, readable only by Core). It then enables Core's second HTTPS connector and publishes only that port. The connector has its own trust store, which holds only the Sensor enrollment CA. Existing data, passwords, certificates and stores are kept. Requests on the Sensor connector are limited strictly to `/api/v1/sensor/**`, `/api/v1/telemetry` and `/api/v1/agent/enrollment`; UI and business APIs return `404` on that port.
2. Issue one single-use short-lived bootstrap token per remote Sensor using `sudo ./scripts/issue-sensor-token.sh --role NETWORK` (or `--role INFRASTRUCTURE`). Core's security audit log records the subject ID of the user who created each token.
3. Copy to the remote Sensor machine only:
   - the Core server trust CA public certificate (`/var/lib/platform-install/certs/ca.crt`, never `ca.key` or `sensor-ca.key`),
   - the Sensor endpoint URL (`https://<SENSOR_HOST>:<SENSOR_PORT>`),
   - the matching role (`PLATFORM_SENSOR_ROLE`), and
   - the one-time `PLATFORM_SENSOR_BOOTSTRAP_TOKEN` (consumed on first startup; remove after enrollment completes).

Later runs keep remote Sensors on with the same address and port. A different address is refused.

Before enabling remote Sensors, make sure the installed UI proxy (`ui/nginx.conf` in the install root) returns `404` for `/api/v1/sensor/`. Without that block the UI proxy forwards enrollment requests to Core.

## Not covered yet

- Backup and restore.
- Upgrade.
- Native `.deb` and `.rpm` packages.
- Core HA and standby failover.
- Customer Sensor enrollment and polling data in the UI, as described above.
- A public certificate authority. The install CA is local.
- Keycloak transitive licence and CVE review before any release claim.
- IPv6 UI addresses.

This slice was not executed on a live machine as part of its authoring checks. Those checks prepare configuration only and do not start containers. Live install, browser sign-in from another machine, Sensor enrollment, polling data in the UI, and a Keycloak restart after an administrator password change are untested.
## Outgoing mail

Set the mail server under Administration, Alert notifications, then use **Send a test**.

| Your mail server | Connection security | Sign-in method |
|---|---|---|
| Internal relay without a login (port 25) | None or STARTTLS | Password, with the login name left empty |
| Server with a login (port 587) | STARTTLS | Password |
| Server with a login (port 465) | TLS from the start | Password |
| Microsoft 365 | STARTTLS, `smtp.office365.com`, port 587 | Microsoft 365 (OAuth) |
| Google Workspace | STARTTLS, `smtp.gmail.com`, port 587 | Google Workspace (OAuth) |

* A mail server on a private address is refused until you list its range. Run the install script again with `PLATFORM_ALERT_NOTIFY_ALLOWED_INTERNAL_CIDRS` set to comma-separated ranges.
* If your mail server's certificate comes from your own certificate authority, paste that authority's PEM into the settings. Certificate checks cannot be turned off.
* Microsoft 365: register an application with the Office 365 Exchange Online application permission `SMTP.SendAsApp`, have an administrator consent, register its service principal in Exchange Online and give it access to the sending mailbox. Enter the directory ID, application ID and client secret. The login name is the sending mailbox.
* Google Workspace: create a service account key, then grant the service account domain-wide delegation for the scope `https://mail.google.com/`. Paste the key file. The login name is the sending mailbox.
* The server needs outbound HTTPS to `login.microsoftonline.com` or `oauth2.googleapis.com` for OAuth.
* POC / NOT_CERTIFIED: the OAuth paths have only run against local test stand-ins, never against Microsoft 365 or Google.
