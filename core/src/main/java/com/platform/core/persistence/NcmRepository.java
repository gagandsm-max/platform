package com.platform.core.persistence;

import com.platform.core.domain.ncm.NcmModels.DeviceStatus;
import com.platform.core.domain.ncm.NcmModels.ConfigVersion;
import com.platform.core.domain.ncm.NcmModels.CredentialProfile;
import com.platform.core.domain.ncm.NcmModels.Device;
import com.platform.core.domain.ncm.NcmModels.Job;
import com.platform.core.sensorcontrol.SensorCapability;
import com.platform.core.sensorcontrol.SensorRole;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Every statement is bound to a tenant id. */
@Repository
public class NcmRepository {

    private static final RowMapper<CredentialProfile> PROFILE = (rs, n) -> new CredentialProfile(
            rs.getObject("profile_id", UUID.class), rs.getObject("tenant_id", UUID.class),
            rs.getString("profile_type"), rs.getString("display_name"), rs.getString("username"),
            rs.getString("auth_kind"), rs.getString("created_by"), JdbcTime.instant(rs.getTimestamp("created_at")));

    private static final RowMapper<Device> DEVICE = (rs, n) -> new Device(
            rs.getObject("tenant_id", UUID.class), rs.getObject("entity_id", UUID.class), rs.getString("vendor"),
            rs.getInt("ssh_port"), rs.getObject("credential_profile_id", UUID.class), rs.getString("sensor_id"),
            rs.getInt("interval_seconds"), rs.getString("host_key_policy"), rs.getString("host_key_sha256"),
            rs.getBoolean("enabled"), JdbcTime.instant(rs.getTimestamp("next_run_at")));

    private static final RowMapper<Job> JOB = (rs, n) -> new Job(
            rs.getObject("job_id", UUID.class), rs.getObject("tenant_id", UUID.class),
            rs.getObject("entity_id", UUID.class), rs.getString("mode"), rs.getString("state"),
            rs.getString("target_state"), rs.getString("error_code"),
            rs.getObject("result_config_version_id", UUID.class), rs.getString("requested_by"),
            JdbcTime.instant(rs.getTimestamp("created_at")), JdbcTime.instant(rs.getTimestamp("updated_at")));

    private static final RowMapper<ConfigVersion> VERSION = (rs, n) -> new ConfigVersion(
            rs.getObject("config_version_id", UUID.class), rs.getObject("tenant_id", UUID.class),
            rs.getObject("entity_id", UUID.class), rs.getString("scope"),
            HexFormat.of().formatHex(rs.getBytes("content_hash")), rs.getLong("size_bytes"),
            rs.getObject("diff_base_id", UUID.class), JdbcTime.instant(rs.getTimestamp("captured_at")),
            rs.getObject("capture_job_id", UUID.class), rs.getString("sensor_id"));

    private final NamedParameterJdbcTemplate jdbc;

    public NcmRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static MapSqlParameterSource tenant(UUID tenantId) {
        return new MapSqlParameterSource("tenantId", tenantId);
    }

    private static Timestamp time(Instant instant) {
        return Timestamp.from(instant);
    }

    public void insertProfile(CredentialProfile profile, byte[] nonce, byte[] ciphertext, String keyId) {
        jdbc.update("""
                INSERT INTO platform.credential_profile
                    (profile_id, tenant_id, profile_type, display_name, username, auth_kind,
                     secret_nonce, secret_ciphertext, key_id, created_by, created_at)
                VALUES (:profileId, :tenantId, :type, :displayName, :username, :authKind,
                        :nonce, :ciphertext, :keyId, :createdBy, :createdAt)
                """, tenant(profile.tenantId())
                .addValue("profileId", profile.profileId()).addValue("type", profile.type())
                .addValue("displayName", profile.displayName()).addValue("username", profile.username())
                .addValue("authKind", profile.authKind()).addValue("nonce", nonce)
                .addValue("ciphertext", ciphertext).addValue("keyId", keyId)
                .addValue("createdBy", profile.createdBy()).addValue("createdAt", time(profile.createdAt())));
    }

    public List<CredentialProfile> listProfiles(UUID tenantId, int limit) {
        return jdbc.query("""
                SELECT profile_id, tenant_id, profile_type, display_name, username, auth_kind, created_by, created_at
                  FROM platform.credential_profile WHERE tenant_id = :tenantId AND profile_type = 'SSH'
                 ORDER BY display_name LIMIT :limit
                """, tenant(tenantId).addValue("limit", limit), PROFILE);
    }

    public boolean profileExists(UUID tenantId, UUID profileId) {
        return !jdbc.queryForList("""
                SELECT 1 FROM platform.credential_profile
                 WHERE tenant_id = :tenantId AND profile_id = :profileId AND profile_type = 'SSH'
                """, tenant(tenantId).addValue("profileId", profileId)).isEmpty();
    }

    public void upsertDevice(Device device, String actor, Instant now) {
        jdbc.update("""
                INSERT INTO platform.ncm_device
                    (tenant_id, entity_id, vendor, ssh_port, credential_profile_id, sensor_id, interval_seconds,
                     host_key_policy, host_key_sha256, enabled, next_run_at, updated_by, updated_at)
                VALUES (:tenantId, :entityId, :vendor, :port, :profileId, :sensorId, :interval,
                        :policy, :hostKey, :enabled, :nextRunAt, :actor, :now)
                ON CONFLICT (tenant_id, entity_id) DO UPDATE SET
                    vendor = EXCLUDED.vendor, ssh_port = EXCLUDED.ssh_port,
                    credential_profile_id = EXCLUDED.credential_profile_id, sensor_id = EXCLUDED.sensor_id,
                    interval_seconds = EXCLUDED.interval_seconds, host_key_policy = EXCLUDED.host_key_policy,
                    host_key_sha256 = EXCLUDED.host_key_sha256, enabled = EXCLUDED.enabled,
                    next_run_at = EXCLUDED.next_run_at, updated_by = EXCLUDED.updated_by,
                    updated_at = EXCLUDED.updated_at
                """, tenant(device.tenantId())
                .addValue("entityId", device.entityId()).addValue("vendor", device.vendor())
                .addValue("port", device.sshPort()).addValue("profileId", device.credentialProfileId())
                .addValue("sensorId", device.sensorId()).addValue("interval", device.intervalSeconds())
                .addValue("policy", device.hostKeyPolicy()).addValue("hostKey", device.hostKeySha256())
                .addValue("enabled", device.enabled()).addValue("nextRunAt", time(device.nextRunAt()))
                .addValue("actor", actor).addValue("now", time(now)));
    }

    public Optional<Device> findDevice(UUID tenantId, UUID entityId) {
        return jdbc.query("SELECT * FROM platform.ncm_device WHERE tenant_id = :tenantId AND entity_id = :entityId",
                tenant(tenantId).addValue("entityId", entityId), DEVICE).stream().findFirst();
    }

    private static final List<String> SSH_ROLES = Arrays.stream(SensorRole.values())
            .filter(role -> SensorCapability.roleAllows(role, SensorCapability.SSH))
            .map(Enum::name)
            .toList();

    /** Active Sensor of this tenant whose role permits SSH and that is allowed to serve the entity. */
    public boolean sensorMayServe(UUID tenantId, String sensorId, UUID entityId) {
        return !jdbc.queryForList("""
                SELECT 1 FROM platform.sensor s
                 WHERE s.tenant_id = :tenantId AND s.sensor_id = :sensorId AND s.status = 'ACTIVE'
                   AND s.role IN (:sshRoles)
                   AND (s.allow_all_tenant_entities OR EXISTS (
                        SELECT 1 FROM platform.sensor_allowed_entity a
                         WHERE a.tenant_id = s.tenant_id AND a.sensor_id = s.sensor_id AND a.entity_id = :entityId))
                """, tenant(tenantId).addValue("sensorId", sensorId).addValue("entityId", entityId)
                        .addValue("sshRoles", SSH_ROLES)).isEmpty();
    }

    /** Serialises captures of one device. */
    public void lockDevice(UUID tenantId, UUID entityId) {
        jdbc.queryForList("""
                SELECT 1 FROM platform.ncm_device WHERE tenant_id = :tenantId AND entity_id = :entityId FOR UPDATE
                """, tenant(tenantId).addValue("entityId", entityId));
    }

    public boolean deviceConfiguredSince(UUID tenantId, UUID entityId, Instant since) {
        return !jdbc.queryForList("""
                SELECT 1 FROM platform.ncm_device
                 WHERE tenant_id = :tenantId AND entity_id = :entityId AND updated_at > :since
                """, tenant(tenantId).addValue("entityId", entityId).addValue("since", time(since))).isEmpty();
    }

    /** Held to commit, so concurrent captures of one tenant cannot both pass the storage check. */
    public void lockTenantStorage(UUID tenantId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))",
                new MapSqlParameterSource("key", "ncm-storage|" + tenantId), (RowCallbackHandler) rs -> { });
    }

    public void insertJob(UUID tenantId, UUID jobId, UUID entityId, String mode, String reason, String actor,
                          Instant now) {
        MapSqlParameterSource params = tenant(tenantId).addValue("jobId", jobId).addValue("entityId", entityId)
                .addValue("mode", mode).addValue("reason", reason).addValue("actor", actor).addValue("now", time(now));
        jdbc.update("""
                INSERT INTO platform.ncm_job
                    (job_id, tenant_id, kind, mode, state, reason, requested_by, created_at, updated_at)
                VALUES (:jobId, :tenantId, 'BACKUP', :mode, 'QUEUED', :reason, :actor, :now, :now)
                """, params);
        jdbc.update("""
                INSERT INTO platform.ncm_job_target (job_id, tenant_id, entity_id, state, updated_at)
                VALUES (:jobId, :tenantId, :entityId, 'PENDING', :now)
                """, params);
    }

    public List<Job> listJobs(UUID tenantId, int limit) {
        return jdbc.query("""
                SELECT j.job_id, j.tenant_id, t.entity_id, j.mode, j.state, t.state AS target_state, t.error_code,
                       t.result_config_version_id, j.requested_by, j.created_at, j.updated_at
                  FROM platform.ncm_job j
                  JOIN platform.ncm_job_target t ON t.tenant_id = j.tenant_id AND t.job_id = j.job_id
                 WHERE j.tenant_id = :tenantId
                 ORDER BY j.created_at DESC, j.job_id DESC LIMIT :limit
                """, tenant(tenantId).addValue("limit", limit), JOB);
    }

    public record ClaimedTarget(UUID jobId, UUID entityId, long leaseGeneration) {
    }

    public record TargetState(String state, String sensorId, long leaseGeneration, Instant leaseExpiresAt,
                              String errorCode) {
    }

    /** Leases that were never answered end as failures, so the entity can be backed up again. */
    public void expireLeases(UUID tenantId, Instant now) {
        List<UUID> jobs = jdbc.queryForList("""
                UPDATE platform.ncm_job_target
                   SET state = 'FAILED', error_code = 'NCM_LEASE_EXPIRED', updated_at = :now
                 WHERE tenant_id = :tenantId AND state = 'CAPTURING' AND lease_expires_at < :now
                RETURNING job_id
                """, tenant(tenantId).addValue("now", time(now)), UUID.class);
        jobs.forEach(jobId -> setJobState(tenantId, jobId, "TIMED_OUT", now));
    }

    /** Pending work of a disabled device is dropped rather than left open for ever. */
    public void skipDisabled(UUID tenantId, Instant now) {
        List<UUID> jobs = jdbc.queryForList("""
                UPDATE platform.ncm_job_target t SET state = 'SKIPPED', updated_at = :now
                  FROM platform.ncm_device d
                 WHERE t.tenant_id = :tenantId AND t.state = 'PENDING'
                   AND d.tenant_id = t.tenant_id AND d.entity_id = t.entity_id AND NOT d.enabled
                RETURNING t.job_id
                """, tenant(tenantId).addValue("now", time(now)), UUID.class);
        jobs.forEach(jobId -> setJobState(tenantId, jobId, "CANCELLED", now));
    }

    /** Devices of this Sensor that are due and have no open job; their next run moves one interval on. */
    public List<UUID> takeDueDevices(UUID tenantId, String sensorId, Instant now, int limit) {
        return jdbc.queryForList("""
                UPDATE platform.ncm_device
                   SET next_run_at = CAST(:now AS TIMESTAMPTZ) + make_interval(secs => interval_seconds)
                 WHERE tenant_id = :tenantId AND entity_id IN (
                    SELECT d.entity_id FROM platform.ncm_device d
                     WHERE d.tenant_id = :tenantId AND d.sensor_id = :sensorId AND d.enabled
                       AND d.next_run_at <= :now
                       AND NOT EXISTS (SELECT 1 FROM platform.ncm_job_target t
                                        WHERE t.tenant_id = d.tenant_id AND t.entity_id = d.entity_id
                                          AND t.state IN ('PENDING', 'CAPTURING'))
                     ORDER BY d.next_run_at LIMIT :limit FOR UPDATE SKIP LOCKED)
                RETURNING entity_id
                """, tenant(tenantId).addValue("sensorId", sensorId).addValue("now", time(now))
                .addValue("limit", limit), UUID.class);
    }

    public Optional<ClaimedTarget> claimTarget(UUID tenantId, String sensorId, Instant now, Instant leaseExpires) {
        List<ClaimedTarget> claimed = jdbc.query("""
                WITH next AS (
                    SELECT t.job_id, t.entity_id FROM platform.ncm_job_target t
                      JOIN platform.ncm_device d ON d.tenant_id = t.tenant_id AND d.entity_id = t.entity_id
                     WHERE t.tenant_id = :tenantId AND t.state = 'PENDING' AND d.sensor_id = :sensorId AND d.enabled
                     ORDER BY t.updated_at, t.job_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED)
                UPDATE platform.ncm_job_target u
                   SET state = 'CAPTURING', sensor_id = :sensorId, lease_generation = u.lease_generation + 1,
                       lease_expires_at = :expires, updated_at = :now
                  FROM next
                 WHERE u.job_id = next.job_id AND u.entity_id = next.entity_id
                RETURNING u.job_id, u.entity_id, u.lease_generation
                """, tenant(tenantId).addValue("sensorId", sensorId).addValue("now", time(now))
                .addValue("expires", time(leaseExpires)),
                (rs, n) -> new ClaimedTarget(rs.getObject("job_id", UUID.class),
                        rs.getObject("entity_id", UUID.class), rs.getLong("lease_generation")));
        claimed.forEach(target -> setJobState(tenantId, target.jobId(), "RUNNING", now));
        return claimed.stream().findFirst();
    }

    public Optional<TargetState> lockTarget(UUID tenantId, UUID jobId, UUID entityId) {
        return jdbc.query("""
                SELECT state, sensor_id, lease_generation, lease_expires_at, error_code
                  FROM platform.ncm_job_target
                 WHERE tenant_id = :tenantId AND job_id = :jobId AND entity_id = :entityId FOR UPDATE
                """, tenant(tenantId).addValue("jobId", jobId).addValue("entityId", entityId),
                (rs, n) -> new TargetState(rs.getString("state"), rs.getString("sensor_id"),
                        rs.getLong("lease_generation"), JdbcTime.instant(rs.getTimestamp("lease_expires_at")),
                        rs.getString("error_code"))).stream().findFirst();
    }

    public void finishTarget(UUID tenantId, UUID jobId, UUID entityId, String targetState, String errorCode,
                             UUID versionId, Instant now) {
        jdbc.update("""
                UPDATE platform.ncm_job_target
                   SET state = :state, error_code = :error, result_config_version_id = :versionId, updated_at = :now
                 WHERE tenant_id = :tenantId AND job_id = :jobId AND entity_id = :entityId
                """, tenant(tenantId).addValue("jobId", jobId).addValue("entityId", entityId)
                .addValue("state", targetState).addValue("error", errorCode)
                .addValue("versionId", versionId, java.sql.Types.OTHER).addValue("now", time(now)));
        setJobState(tenantId, jobId, "FAILED".equals(targetState) ? "FAILED" : "SUCCEEDED", now);
    }

    /** Records the key seen on first contact; an already recorded fingerprint is never replaced. */
    public void rememberHostKey(UUID tenantId, UUID entityId, String fingerprint) {
        jdbc.update("""
                UPDATE platform.ncm_device SET host_key_sha256 = :fingerprint
                 WHERE tenant_id = :tenantId AND entity_id = :entityId
                   AND host_key_policy = 'ACCEPT_NEW' AND host_key_sha256 IS NULL
                """, tenant(tenantId).addValue("entityId", entityId).addValue("fingerprint", fingerprint));
    }

    public record SealedProfile(UUID profileId, String username, String authKind, byte[] nonce, byte[] ciphertext,
                                String keyId) {
    }

    public Optional<SealedProfile> findSealedProfile(UUID tenantId, UUID profileId) {
        return jdbc.query("""
                SELECT profile_id, username, auth_kind, secret_nonce, secret_ciphertext, key_id
                  FROM platform.credential_profile
                 WHERE tenant_id = :tenantId AND profile_id = :profileId AND profile_type = 'SSH'
                """, tenant(tenantId).addValue("profileId", profileId),
                (rs, n) -> new SealedProfile(rs.getObject("profile_id", UUID.class), rs.getString("username"),
                        rs.getString("auth_kind"), rs.getBytes("secret_nonce"), rs.getBytes("secret_ciphertext"),
                        rs.getString("key_id"))).stream().findFirst();
    }

    private void setJobState(UUID tenantId, UUID jobId, String state, Instant now) {
        jdbc.update("""
                UPDATE platform.ncm_job SET state = :state, updated_at = :now
                 WHERE tenant_id = :tenantId AND job_id = :jobId
                """, tenant(tenantId).addValue("jobId", jobId).addValue("state", state).addValue("now", time(now)));
    }

    private static final String VERSION_COLUMNS = """
            SELECT config_version_id, tenant_id, entity_id, scope, content_hash, size_bytes, diff_base_id,
                   captured_at, capture_job_id, sensor_id
              FROM platform.ncm_config_version
            """;

    public List<ConfigVersion> listVersions(UUID tenantId, UUID entityId, int limit) {
        return jdbc.query(VERSION_COLUMNS + """
                 WHERE tenant_id = :tenantId AND entity_id = :entityId
                 ORDER BY captured_at DESC, config_version_id DESC LIMIT :limit
                """, tenant(tenantId).addValue("entityId", entityId).addValue("limit", limit), VERSION);
    }

    /** Versions that differ from an earlier one, newest first. */
    public long storedContentBytes(UUID tenantId) {
        Long total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(OCTET_LENGTH(ciphertext)), 0) FROM platform.ncm_config_content
                 WHERE tenant_id = :tenantId
                """, tenant(tenantId), Long.class);
        return total == null ? 0 : total;
    }

    public long countDevices(UUID tenantId) {
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM platform.ncm_device WHERE tenant_id = :tenantId", tenant(tenantId), Long.class);
        return total == null ? 0 : total;
    }

    /** Ordered by entity id, which never changes, so pages stay stable while backups run. */
    public List<DeviceStatus> listDeviceStatus(UUID tenantId, Instant now, int limit, long offset) {
        return jdbc.query("""
                SELECT d.entity_id, e.display_name, d.vendor, d.enabled, d.sensor_id, d.interval_seconds,
                       d.next_run_at, d.host_key_policy, d.host_key_sha256 IS NOT NULL AS pinned,
                       last.state AS last_state, last.error_code AS last_error, last.updated_at AS last_at,
                       ok.updated_at AS success_at, v.versions, v.changed_at
                  FROM platform.ncm_device d
                  JOIN platform.entity e ON e.tenant_id = d.tenant_id AND e.entity_id = d.entity_id
                  LEFT JOIN LATERAL (
                        SELECT t.state, t.error_code, t.updated_at FROM platform.ncm_job_target t
                         WHERE t.tenant_id = d.tenant_id AND t.entity_id = d.entity_id
                           AND t.state IN ('STORED', 'UNCHANGED', 'FAILED')
                         ORDER BY t.updated_at DESC, t.job_id DESC LIMIT 1) last ON TRUE
                  LEFT JOIN LATERAL (
                        SELECT t.updated_at FROM platform.ncm_job_target t
                         WHERE t.tenant_id = d.tenant_id AND t.entity_id = d.entity_id
                           AND t.state IN ('STORED', 'UNCHANGED')
                         ORDER BY t.updated_at DESC, t.job_id DESC LIMIT 1) ok ON TRUE
                  LEFT JOIN LATERAL (
                        SELECT COUNT(*) AS versions,
                               MAX(c.captured_at) FILTER (WHERE c.diff_base_id IS NOT NULL) AS changed_at
                          FROM platform.ncm_config_version c
                         WHERE c.tenant_id = d.tenant_id AND c.entity_id = d.entity_id) v ON TRUE
                 WHERE d.tenant_id = :tenantId
                 ORDER BY d.entity_id LIMIT :limit OFFSET :offset
                """, tenant(tenantId).addValue("limit", limit).addValue("offset", offset), (rs, n) -> {
            boolean enabled = rs.getBoolean("enabled");
            int interval = rs.getInt("interval_seconds");
            String lastState = rs.getString("last_state");
            Instant success = JdbcTime.instant(rs.getTimestamp("success_at"));
            String status = !enabled ? "DISABLED"
                    : "FAILED".equals(lastState) ? "FAILING"
                    : success == null ? "NEVER_BACKED_UP"
                    : success.isBefore(now.minusSeconds(2L * interval)) ? "STALE" : "CURRENT";
            return new DeviceStatus(rs.getObject("entity_id", UUID.class), rs.getString("display_name"),
                    rs.getString("vendor"), enabled, rs.getString("sensor_id"), interval,
                    JdbcTime.instant(rs.getTimestamp("next_run_at")), rs.getString("host_key_policy"),
                    rs.getBoolean("pinned"), status, lastState, rs.getString("last_error"),
                    JdbcTime.instant(rs.getTimestamp("last_at")), success, rs.getInt("versions"),
                    JdbcTime.instant(rs.getTimestamp("changed_at")));
        });
    }

    public List<ConfigVersion> listChanges(UUID tenantId, int limit) {
        return jdbc.query(VERSION_COLUMNS + """
                 WHERE tenant_id = :tenantId AND diff_base_id IS NOT NULL
                 ORDER BY captured_at DESC, config_version_id DESC LIMIT :limit
                """, tenant(tenantId).addValue("limit", limit), VERSION);
    }

    public Optional<ConfigVersion> findVersion(UUID tenantId, UUID versionId) {
        return jdbc.query(VERSION_COLUMNS + " WHERE tenant_id = :tenantId AND config_version_id = :versionId",
                tenant(tenantId).addValue("versionId", versionId), VERSION).stream().findFirst();
    }

    public record SealedContent(UUID contentId, byte[] nonce, byte[] ciphertext, String keyId) {
    }

    public Optional<SealedContent> findContent(UUID tenantId, UUID versionId) {
        return jdbc.query("""
                SELECT c.content_id, c.secret_nonce, c.ciphertext, c.key_id
                  FROM platform.ncm_config_version v
                  JOIN platform.ncm_config_content c ON c.content_id = v.content_ref AND c.tenant_id = v.tenant_id
                 WHERE v.tenant_id = :tenantId AND v.config_version_id = :versionId
                """, tenant(tenantId).addValue("versionId", versionId),
                (rs, n) -> new SealedContent(rs.getObject("content_id", UUID.class), rs.getBytes("secret_nonce"),
                        rs.getBytes("ciphertext"), rs.getString("key_id"))).stream().findFirst();
    }

    public void insertVersion(ConfigVersion version, SealedContent content) {
        jdbc.update("""
                INSERT INTO platform.ncm_config_content (content_id, tenant_id, secret_nonce, ciphertext, key_id)
                VALUES (:contentId, :tenantId, :nonce, :ciphertext, :keyId)
                """, tenant(version.tenantId()).addValue("contentId", content.contentId())
                .addValue("nonce", content.nonce()).addValue("ciphertext", content.ciphertext())
                .addValue("keyId", content.keyId()));
        jdbc.update("""
                INSERT INTO platform.ncm_config_version
                    (config_version_id, tenant_id, entity_id, scope, content_hash, content_ref, size_bytes,
                     redaction_state, diff_base_id, captured_at, capture_job_id, sensor_id)
                VALUES (:versionId, :tenantId, :entityId, :scope, :hash, :contentId, :size,
                        'UNREDACTED_RESTRICTED', :baseId, :capturedAt, :jobId, :sensorId)
                """, tenant(version.tenantId()).addValue("versionId", version.configVersionId())
                .addValue("entityId", version.entityId()).addValue("scope", version.scope())
                .addValue("hash", HexFormat.of().parseHex(version.contentDigest()))
                .addValue("contentId", content.contentId()).addValue("size", version.sizeBytes())
                .addValue("baseId", version.previousVersionId()).addValue("capturedAt", time(version.capturedAt()))
                .addValue("jobId", version.captureJobId()).addValue("sensorId", version.sensorId()));
    }

    /** Keeps the newest {@code keep} versions of a device; golden versions are never removed. */
    public int pruneVersions(UUID tenantId, UUID entityId, int keep) {
        List<UUID> contents = jdbc.queryForList("""
                DELETE FROM platform.ncm_config_version
                 WHERE tenant_id = :tenantId AND config_version_id IN (
                    SELECT config_version_id FROM platform.ncm_config_version
                     WHERE tenant_id = :tenantId AND entity_id = :entityId AND NOT golden
                     ORDER BY captured_at DESC, config_version_id DESC OFFSET :keep)
                RETURNING content_ref
                """, tenant(tenantId).addValue("entityId", entityId).addValue("keep", keep), UUID.class);
        if (!contents.isEmpty()) {
            jdbc.update("DELETE FROM platform.ncm_config_content WHERE tenant_id = :tenantId AND content_id IN (:ids)",
                    tenant(tenantId).addValue("ids", contents));
        }
        return contents.size();
    }
}
