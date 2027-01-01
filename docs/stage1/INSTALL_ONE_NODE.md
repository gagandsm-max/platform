# One-node install

POC / NOT_CERTIFIED. This is the first install slice for one clean Linux machine with Docker. It is not a certified production installer.

## What the script does

`scripts/install-one-node.sh`:

1. Checks for Linux, OpenSSL and Python. Starting services also requires Docker Compose and root.
2. Creates an install root, default `/var/lib/platform-install`, with random database, cache and keystore passwords.
3. Creates certificates once.
4. Creates the sealing key once, outside the containers, and mounts that same file read-only into `core` and `core-standby`.
5. Writes the UI proxy so the operator UI is served over HTTPS on `https://127.0.0.1:443/`.
6. Creates the first administrator, username `administrator`. The password is stored in the install root and is not printed.
7. Starts the standalone services. It does not start the HA standby.

Development passwords and development defaults are rejected. The installed Core runs with `PLATFORM_ENV=production` and development Sensor bootstrap enrollment turned off.

## Run it again

A second run keeps the existing data volumes, passwords, certificates and sealing key. It does not rotate them. If the install root is only partly written, the script stops instead of replacing those files.

If an install data volume already exists and the install root is missing or incomplete, the script stops before it creates new passwords, certificates or a sealing key. A different install root is refused for the same reason.

The administrator password is read from its file when the realm is written. Cache, trust-store and database passwords are not placed on process command lines. Keycloak stores the administrator account in its own PostgreSQL database and user, so a container restart does not restore the installed password after the administrator has changed it.

## Not covered yet

- Backup and restore.
- Upgrade.
- Native `.deb` and `.rpm` packages.
- Core HA and standby failover.
- Production Sensor enrollment. This slice turns development bootstrap enrollment off, so Sensors are not auto-enrolled.
- Browser sign-in from a host other than loopback. The current UI accepts only a loopback HTTPS redirect.
- A public certificate authority. The install CA is local.
- Keycloak transitive licence and CVE review before any release claim.
- Listening on a non-loopback address.

This slice was not executed on a live machine as part of its authoring checks. Those checks prepare configuration only and do not start containers. A Keycloak restart after an administrator password change was not run.
