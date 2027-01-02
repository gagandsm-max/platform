# One-node install: backup, restore and upgrade

POC / NOT_CERTIFIED. `scripts/install-one-node-lifecycle.py` backs up, restores, upgrades and rolls back an install made by `scripts/install-one-node.sh`. It needs root, Docker Compose, Python 3, OpenSSL and gzip, and adds no other dependency. It makes no RPO or RTO claim.

Run every command with `sudo`. Set `PLATFORM_INSTALL_ROOT` if the install is not in `/var/lib/platform-install`.

## What a backup holds

The tool stops the services, copies everything, and starts them again. Monitoring and the UI are unavailable for that time. Copying while stopped keeps the stores consistent with each other.

| Data | How it is covered |
| --- | --- |
| PostgreSQL | Cold copy of the data volume |
| Keycloak users, passwords and realm | The `keycloak` database in that same volume |
| ClickHouse | Cold copy of the data volume |
| Kafka, including unconsumed messages and offsets | Cold copy of the data volume and of `/tmp/kafka-logs` inside the broker container |
| Valkey | Cold copy of the data volume |
| Bundled Sensor spools | Cold copy of both spool volumes |
| Passwords, sealing key, CA and private keys, certificates, keystores, configuration | The whole install root, with file owners and modes |

`compose.yaml` sets no Kafka log directory, so the broker keeps its data in `/tmp/kafka-logs` inside its container and the named volume stays empty. The tool copies that directory and puts it back at the same path in the new container before the broker starts, on restore, upgrade and rollback. It does not move Kafka onto the named volume; that is the separate procedure in `deploy/docker/kafka/STORAGE_MIGRATION.md`. If a later source changes where Kafka stores data, the tool refuses with `INCOMPATIBLE_KAFKA`.

The Keycloak build cache is left out and is rebuilt. Container images and the source tree are not in the backup, so keep the source revision recorded in `manifest.json`. Data on remote Sensors or Agents is not covered.

## How backups are protected

- Every part is encrypted with AES-256-CBC through OpenSSL. Each backup and each part gets its own derived key. Plaintext is not written to disk while a backup is taken or checked.
- `manifest.json` lists the SHA-256 of every encrypted part and is authenticated with HMAC-SHA256. A wrong key, an edited manifest, or a damaged or missing part is refused before anything on the host changes.
- The backup directory and each backup are mode 0700, owned by root. Files are 0600. The tool refuses a backup directory that others can open.
- The key is 256 random bits in a root-owned 0400 file, by default `/etc/platform-backup/backup.key`. It must be outside the install root and the backup directory, and it is never put on a command line or in a log.
- `manifest.json` is readable. It holds the date, source revision and path, schema versions, image names, volume names and sizes. It holds no secrets and no identities.

Store a copy of the key apart from the backups and away from the host. Without the key a backup cannot be restored. Anyone holding both can read every secret of the install. Only restore backups you made: a restored `install.env` is run by the installer as root.

## Back up

```
sudo scripts/install-one-node-lifecycle.py keygen
sudo scripts/install-one-node-lifecycle.py backup
sudo scripts/install-one-node-lifecycle.py verify /var/backups/platform-install/platform-backup-...
```

`backup` needs a running install. It refuses to start if the copy could take the disk past 80% use, and it takes no backup if a store had to be killed. It reads the finished backup back before keeping it, then prints its path. Use `--backup-dir` and `--key-file` to change the locations. Copy finished backups off the host. The tool does not schedule or expire backups.

## Restore onto a clean host

1. Install Docker, Python 3 and OpenSSL, and check out the same or a newer source revision.
2. Copy the backup and the key file to the host. Make the key root-owned with mode 0400.
3. Run `sudo scripts/install-one-node-lifecycle.py restore <backup>`.
4. Point the original UI name or address at this host.

The tool checks the backup and its compatibility and builds the images before it writes data. It then starts the services and confirms that the recorded tenants, users, identity mappings, Sensors and Keycloak accounts are present. The install root may be at a different path.

Restore only runs on a clean host. It refuses if the install root holds files or if any container or data volume of the install exists. If the restore fails, it removes what it created and leaves the backup alone, so it can be run again. If the host loses power during a restore, remove the partial install root and that project's containers and volumes before retrying.

The UI address and port stay as they were, because they are written into the certificates and the realm. Stop the old host first so that two copies of one install do not run together. Data written after the backup is lost.

## Upgrade

Put the new version in a separate checkout and run its copy of the tool:

```
sudo /path/to/new/scripts/install-one-node-lifecycle.py upgrade
```

1. Preflight, with no downtime. The tool refuses a downgrade, a changed PostgreSQL migration, another major version of a data store, an older Keycloak, a missing or renamed volume, and too little disk space. It saves the current images and source, then builds the new images.
2. It takes a full backup.
3. It runs the new installer over the existing data. The installer keeps passwords, certificates and keys, and Core applies its migrations.
4. It waits for every service to be healthy and checks that all migrations ran, that existing identities are unchanged, and that existing secrets, certificates and settings were not altered.

Installs made before Core registered the bundled Sensors run with those Sensors unhealthy. A service other than the stores, Keycloak, Core and the UI that was already unhealthy before the backup only has to be running afterwards, and `STILL_UNHEALTHY` is logged if it has not recovered. The same applies to restore and rollback.

If step 3 or 4 fails, the tool rolls back by itself and exits with `UPGRADE_ROLLED_BACK`.

## Roll back

```
sudo scripts/install-one-node-lifecycle.py status
sudo scripts/install-one-node-lifecycle.py rollback --discard-changes
```

Rollback replaces the current data with the backup taken before the last upgrade and starts the saved images. Anything written since the upgrade is lost, which is why `--discard-changes` is required after a successful upgrade. If the old checkout was removed or changed, the saved copy is used. Only the most recent upgrade can be rolled back.

If an upgrade is interrupted or a rollback fails, `backup`, `restore`, `upgrade` and the installer refuse to run. Fix the cause and run `rollback`. An installer from before this tool existed does not check this.

## Records and errors

`<install root>-lifecycle/` (mode 0700) holds `lifecycle.log`, the upgrade record and the saved source. Each log line is JSON with a run ID and an event. Errors carry a stable `code`, such as `BACKUP_AUTH`, `BACKUP_CORRUPT`, `TARGET_NOT_CLEAN`, `DOWNGRADE_REFUSED`, `DISK_SPACE`, `UPGRADE_ROLLED_BACK` or `ROLLBACK_FAILED`.

## Limits

- Backup and upgrade need downtime. There is no online, incremental or point-in-time backup.
- No schedules, retention, UI, or alert on a failed backup.
- Source checkouts are not signature-checked.
- The same CPU architecture is required.
- A plain re-run of `install-one-node.sh` from newer source still upgrades without a backup.
