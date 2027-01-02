package com.platform.core.domain.polling;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.ncm.SecretSealer;
import com.platform.core.id.UuidV7;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.http.PlatformSecurityContext;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Tenant-scoped SNMP credential profile store sealed with AES-256-GCM at rest.
 * Secrets are write-only on operator endpoints and only unsealed in memory
 * for authenticated mTLS Sensor poll assignment responses.
 */
@Service
public class SnmpCredentialProfileService {

    private static final int MAX_NAME_LEN = 128;
    private static final int MAX_SECRET_BYTES = 1024;
    private static final int LIST_LIMIT = 200;
    private static final Set<String> AUTH_PROTOCOLS = Set.of("SHA256", "SHA512", "SHA1", "MD5");
    private static final Set<String> PRIV_PROTOCOLS = Set.of("AES128", "AES256", "DES");

    public record SnmpCredentialMetadata(
            UUID profileId,
            UUID tenantId,
            String displayName,
            String profileType,
            String authKind,
            String username,
            String authProtocol,
            String privProtocol,
            boolean secretConfigured,
            String createdBy,
            Instant createdAt
    ) {
    }

    public record UnsealedSnmpCredential(
            UUID profileId,
            String version,
            String community,
            String username,
            String securityLevel,
            String authProtocol,
            String authPassword,
            String privProtocol,
            String privPassword
    ) {
        @Override
        public String toString() {
            return "UnsealedSnmpCredential{profileId=" + profileId + ", version=" + version + ", secret=[REDACTED]}";
        }
    }

    private static final RowMapper<SnmpCredentialMetadata> METADATA_MAPPER = (rs, n) ->
            new SnmpCredentialMetadata(
                    rs.getObject("profile_id", UUID.class),
                    rs.getObject("tenant_id", UUID.class),
                    rs.getString("display_name"),
                    rs.getString("profile_type"),
                    rs.getString("auth_kind"),
                    isCommunityProfile(rs.getString("profile_type")) ? "" : rs.getString("username"),
                    rs.getString("auth_protocol"),
                    rs.getString("priv_protocol"),
                    rs.getBytes("secret_ciphertext") != null,
                    rs.getString("created_by"),
                    rs.getTimestamp("created_at").toInstant()
            );

    private final NamedParameterJdbcTemplate jdbc;
    private final SecretSealer sealer;
    private final SecurityAuditEmitter audit;

    public SnmpCredentialProfileService(
            NamedParameterJdbcTemplate jdbc,
            SecretSealer sealer,
            SecurityAuditEmitter audit
    ) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.sealer = Objects.requireNonNull(sealer, "sealer");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public static String secretAssociatedData(UUID tenantId, UUID profileId) {
        return "credential_profile|" + tenantId + "|" + profileId;
    }

    public static String privAssociatedData(UUID tenantId, UUID profileId) {
        return "credential_profile_priv|" + tenantId + "|" + profileId;
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public List<SnmpCredentialMetadata> list(UUID tenantId) {
        return jdbc.query("""
                SELECT profile_id, tenant_id, display_name, profile_type, auth_kind, username,
                       auth_protocol, priv_protocol, secret_ciphertext, created_by, created_at
                  FROM platform.credential_profile
                 WHERE tenant_id = :tenantId
                   AND profile_type IN ('SNMP_V1', 'SNMP_V2C', 'SNMP_V3')
                 ORDER BY display_name, created_at DESC
                 LIMIT :limit
                """,
                new MapSqlParameterSource("tenantId", tenantId).addValue("limit", LIST_LIMIT),
                METADATA_MAPPER);
    }

    @Transactional("transactionManager")
    public SnmpCredentialMetadata create(
            UUID tenantId,
            String displayName,
            String profileType,
            String authKind,
            String username,
            String authProtocol,
            String privProtocol,
            String secret,
            String privSecret
    ) {
        String name = requiredText(displayName, "displayName", MAX_NAME_LEN);
        if (!"SNMP_V1".equals(profileType) && !"SNMP_V2C".equals(profileType) && !"SNMP_V3".equals(profileType)) {
            throw new DomainException("VALIDATION_FAILED", "profileType must be SNMP_V1, SNMP_V2C, or SNMP_V3");
        }

        UUID profileId = UuidV7.generate();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String actor = currentActor();

        String dbUsername;
        String resolvedAuthKind;
        String resolvedAuthAlg = null;
        String resolvedPrivAlg = null;
        SecretSealer.Sealed sealedPrimary;
        SecretSealer.Sealed sealedPriv = null;

        if (isCommunityProfile(profileType)) {
            resolvedAuthKind = "COMMUNITY";
            if (authKind != null && !authKind.isBlank() && !"COMMUNITY".equals(authKind)) {
                throw new DomainException("VALIDATION_FAILED", profileType + " requires authKind COMMUNITY");
            }
            String community = requireSecret(secret, "secret");
            dbUsername = "SNMP_V1".equals(profileType) ? "snmpv1" : "snmpv2c";
            sealedPrimary = sealer.seal(
                    community.getBytes(StandardCharsets.UTF_8),
                    secretAssociatedData(tenantId, profileId));
        } else {
            dbUsername = requiredText(username, "username", MAX_NAME_LEN);
            resolvedAuthKind = authKind == null || authKind.isBlank() ? "V3_AUTH_PRIV" : authKind.trim();
            switch (resolvedAuthKind) {
                case "V3_NO_AUTH_NO_PRIV" -> sealedPrimary = sealer.seal(new byte[0], secretAssociatedData(tenantId, profileId));
                case "V3_AUTH_NO_PRIV" -> {
                    resolvedAuthAlg = requireProtocol(authProtocol, AUTH_PROTOCOLS, "authProtocol");
                    String authPass = requirePassphrase(secret, "secret");
                    sealedPrimary = sealer.seal(
                            authPass.getBytes(StandardCharsets.UTF_8),
                            secretAssociatedData(tenantId, profileId));
                }
                case "V3_AUTH_PRIV" -> {
                    resolvedAuthAlg = requireProtocol(authProtocol, AUTH_PROTOCOLS, "authProtocol");
                    resolvedPrivAlg = requireProtocol(privProtocol, PRIV_PROTOCOLS, "privProtocol");
                    String authPass = requirePassphrase(secret, "secret");
                    String privPass = requirePassphrase(privSecret, "privSecret");
                    sealedPrimary = sealer.seal(
                            authPass.getBytes(StandardCharsets.UTF_8),
                            secretAssociatedData(tenantId, profileId));
                    sealedPriv = sealer.seal(
                            privPass.getBytes(StandardCharsets.UTF_8),
                            privAssociatedData(tenantId, profileId));
                }
                default -> throw new DomainException("VALIDATION_FAILED",
                        "authKind must be V3_NO_AUTH_NO_PRIV, V3_AUTH_NO_PRIV, or V3_AUTH_PRIV");
            }
        }

        try {
            jdbc.update("""
                    INSERT INTO platform.credential_profile (
                        profile_id, tenant_id, profile_type, display_name, username, auth_kind,
                        secret_nonce, secret_ciphertext, key_id,
                        auth_protocol, priv_protocol, priv_nonce, priv_ciphertext, priv_key_id,
                        created_by, created_at
                    ) VALUES (
                        :profileId, :tenantId, :profileType, :displayName, :username, :authKind,
                        :secretNonce, :secretCiphertext, :keyId,
                        :authProtocol, :privProtocol, :privNonce, :privCiphertext, :privKeyId,
                        :createdBy, :createdAt
                    )
                    """,
                    new MapSqlParameterSource()
                            .addValue("profileId", profileId)
                            .addValue("tenantId", tenantId)
                            .addValue("profileType", profileType)
                            .addValue("displayName", name)
                            .addValue("username", dbUsername)
                            .addValue("authKind", resolvedAuthKind)
                            .addValue("secretNonce", sealedPrimary.nonce())
                            .addValue("secretCiphertext", sealedPrimary.ciphertext())
                            .addValue("keyId", sealedPrimary.keyId())
                            .addValue("authProtocol", resolvedAuthAlg)
                            .addValue("privProtocol", resolvedPrivAlg)
                            .addValue("privNonce", sealedPriv == null ? null : sealedPriv.nonce())
                            .addValue("privCiphertext", sealedPriv == null ? null : sealedPriv.ciphertext())
                            .addValue("privKeyId", sealedPriv == null ? null : sealedPriv.keyId())
                            .addValue("createdBy", actor)
                            .addValue("createdAt", Timestamp.from(now)));
        } catch (DuplicateKeyException ex) {
            throw new DomainException("RESOURCE_CONFLICT", "An SNMP credential profile with that name already exists");
        }

        DevicePollingService.auditAs(audit, currentActor(),
                AuditActions.CREDENTIAL_EDIT,
                AuditOutcome.SUCCESS,
                tenantId,
                "SNMP_CREDENTIAL_PROFILE_CREATED",
                Map.of("credential_profile_id", profileId.toString(), "profile_type", profileType));

        return new SnmpCredentialMetadata(
                profileId,
                tenantId,
                name,
                profileType,
                resolvedAuthKind,
                isCommunityProfile(profileType) ? "" : dbUsername,
                resolvedAuthAlg,
                resolvedPrivAlg,
                true,
                actor,
                now);
    }

    @Transactional("transactionManager")
    public void delete(UUID tenantId, UUID profileId) {
        try {
            int deleted = jdbc.update("""
                    DELETE FROM platform.credential_profile
                     WHERE tenant_id = :tenantId
                       AND profile_id = :profileId
                       AND profile_type IN ('SNMP_V1', 'SNMP_V2C', 'SNMP_V3')
                    """,
                    new MapSqlParameterSource("tenantId", tenantId).addValue("profileId", profileId));
            if (deleted == 0) {
                throw new DomainException("CREDENTIAL_PROFILE_NOT_FOUND", "SNMP credential profile not found");
            }
        } catch (DataIntegrityViolationException ex) {
            throw new DomainException("RESOURCE_CONFLICT",
                    "SNMP credential profile is currently assigned to one or more polling devices");
        }
        DevicePollingService.auditAs(audit, currentActor(),
                AuditActions.CREDENTIAL_EDIT,
                AuditOutcome.SUCCESS,
                tenantId,
                "SNMP_CREDENTIAL_PROFILE_DELETED",
                Map.of("credential_profile_id", profileId.toString()));
    }

    @Transactional(value = "transactionManager", readOnly = true)
    public boolean existsSnmpProfile(UUID tenantId, UUID profileId) {
        List<Integer> found = jdbc.queryForList("""
                SELECT 1 FROM platform.credential_profile
                 WHERE tenant_id = :tenantId
                   AND profile_id = :profileId
                   AND profile_type IN ('SNMP_V1', 'SNMP_V2C', 'SNMP_V3')
                """,
                new MapSqlParameterSource("tenantId", tenantId).addValue("profileId", profileId),
                Integer.class);
        return !found.isEmpty();
    }

    /**
     * Unseal SNMP secrets in memory exclusively for an mTLS-authenticated Sensor poll assignment payload.
     */
    @Transactional(value = "transactionManager", readOnly = true)
    public Optional<UnsealedSnmpCredential> unsealForSensor(UUID tenantId, UUID profileId) {
        return jdbc.query("""
                SELECT profile_id, profile_type, auth_kind, username,
                       secret_nonce, secret_ciphertext, key_id,
                       auth_protocol, priv_protocol, priv_nonce, priv_ciphertext, priv_key_id
                  FROM platform.credential_profile
                 WHERE tenant_id = :tenantId
                   AND profile_id = :profileId
                   AND profile_type IN ('SNMP_V1', 'SNMP_V2C', 'SNMP_V3')
                """,
                new MapSqlParameterSource("tenantId", tenantId).addValue("profileId", profileId),
                (rs, n) -> {
                    String type = rs.getString("profile_type");
                    String authKind = rs.getString("auth_kind");
                    byte[] primaryPlain = sealer.open(
                            new SecretSealer.Sealed(
                                    rs.getBytes("secret_nonce"),
                                    rs.getBytes("secret_ciphertext"),
                                    rs.getString("key_id")),
                            secretAssociatedData(tenantId, profileId));
                    if (isCommunityProfile(type)) {
                        return new UnsealedSnmpCredential(
                                profileId,
                                "SNMP_V1".equals(type) ? "v1" : "v2c",
                                new String(primaryPlain, StandardCharsets.UTF_8),
                                null,
                                null,
                                null,
                                null,
                                null,
                                null);
                    }
                    String secLevel = switch (authKind) {
                        case "V3_NO_AUTH_NO_PRIV" -> "noAuthNoPriv";
                        case "V3_AUTH_NO_PRIV" -> "authNoPriv";
                        case "V3_AUTH_PRIV" -> "authPriv";
                        default -> throw new DomainException("DATA_INTEGRITY_ERROR", "Unsupported SNMPv3 auth kind");
                    };
                    String authPass = "noAuthNoPriv".equals(secLevel)
                            ? null
                            : new String(primaryPlain, StandardCharsets.UTF_8);
                    String privPass = null;
                    if ("authPriv".equals(secLevel)) {
                        byte[] privPlain = sealer.open(
                                new SecretSealer.Sealed(
                                        rs.getBytes("priv_nonce"),
                                        rs.getBytes("priv_ciphertext"),
                                        rs.getString("priv_key_id")),
                                privAssociatedData(tenantId, profileId));
                        privPass = new String(privPlain, StandardCharsets.UTF_8);
                    }
                    return new UnsealedSnmpCredential(
                            profileId,
                            "v3",
                            null,
                            rs.getString("username"),
                            secLevel,
                            rs.getString("auth_protocol"),
                            authPass,
                            rs.getString("priv_protocol"),
                            privPass);
                }).stream().findFirst();
    }

    private static boolean isCommunityProfile(String profileType) {
        return "SNMP_V1".equals(profileType) || "SNMP_V2C".equals(profileType);
    }

    private static String requiredText(String value, String field, int max) {
        if (value == null || value.isBlank() || value.trim().length() > max) {
            throw new DomainException("VALIDATION_FAILED", field + " is required and must be at most " + max + " characters");
        }
        return value.trim();
    }

    /** RFC 3414 section 11.2: SNMPv3 passphrases are at least 8 characters. */
    private static String requirePassphrase(String value, String field) {
        String checked = requireSecret(value, field);
        if (checked.length() < 8) {
            throw new DomainException("VALIDATION_FAILED", field + " must be at least 8 characters for SNMPv3");
        }
        return checked;
    }

    private static String requireSecret(String value, String field) {
        if (value == null || value.isEmpty() || value.getBytes(StandardCharsets.UTF_8).length > MAX_SECRET_BYTES) {
            throw new DomainException("VALIDATION_FAILED", field + " is required and must be at most 1 KiB");
        }
        return value;
    }

    private static String requireProtocol(String value, Set<String> allowed, String field) {
        if (value == null || value.isBlank() || !allowed.contains(value.trim().toUpperCase())) {
            throw new DomainException("VALIDATION_FAILED", field + " must be one of " + allowed);
        }
        return value.trim().toUpperCase();
    }

    private static String currentActor() {
        try {
            return PlatformSecurityContext.requirePrincipal().subjectId();
        } catch (RuntimeException ex) {
            return "system";
        }
    }
}
