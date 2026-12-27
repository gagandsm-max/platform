package com.platform.core.persistence;

import com.platform.core.domain.ncm.NcmModels.ConfigVersion;
import com.platform.core.domain.ncm.NcmModels.CredentialProfile;
import com.platform.core.domain.ncm.NcmModels.Device;
import com.platform.core.domain.ncm.NcmModels.Job;
import com.platform.core.sensorcontrol.SensorCapability;
import com.platform.core.sensorcontrol.SensorRole;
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
                  FROM platform.credential_profile WHERE tenant_id = :tenantId
                 ORDER BY display_name LIMIT :limit
                """, tenant(tenantId).addValue("limit", limit), PROFILE);
    }

    public boolean profileExists(UUID tenantId, UUID profileId) {
        return !jdbc.queryForList("""
                SELECT 1 FROM platform.credential_profile WHERE tenant_id = :tenantId AND profile_id = :profileId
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
