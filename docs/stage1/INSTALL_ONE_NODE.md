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
