package com.platform.core.sensorcontrol.enrollment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.agentcontrol.AgentControlException;
import com.platform.core.agentcontrol.AgentControlRepository;
import com.platform.core.agentcontrol.AgentControlService;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityIdentifier;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.inventory.LifecycleState;
import com.platform.core.id.UuidV7;
import com.platform.core.ingestion.agentingress.AgentIngestionValidator;
import com.platform.core.security.audit.AuditActions;
import com.platform.core.security.audit.AuditCategory;
import com.platform.core.security.audit.AuditOutcome;
import com.platform.core.security.http.SecurityAuditEmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Linux Agent enrollment. An administrator issues one-time authorities; an Agent host presents one with a
 * certificate request for a key it generated itself. Core never sees the private key or stores the token.
 */
@Service
public class AgentEnrollmentService {

    public static final Duration MAX_TTL = Duration.ofHours(24);
    public static final int MAX_BATCH = 500;

    private static final Logger log = LoggerFactory.getLogger(AgentEnrollmentService.class);
    private static final Pattern HOST_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,252}");
    /** The form the Agent derives from its machine ID; Core accepts telemetry only for a registered one. */
    private static final Pattern HOST_ID = Pattern.compile("host-[0-9a-f]{16}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final NamedParameterJdbcTemplate jdbc;
    private final AgentControlService agents;
    private final AgentControlRepository agentRepository;
    private final EntityService entities;
    private final SensorCertificateSigner signer;
    private final SecurityAuditEmitter audit;
    private final String sensorUrl;
    private final String sensorId;
    private final SecureRandom random = new SecureRandom();

    public AgentEnrollmentService(
            NamedParameterJdbcTemplate jdbc,
            AgentControlService agents,
            AgentControlRepository agentRepository,
            EntityService entities,
            SensorCertificateSigner signer,
            SecurityAuditEmitter audit,
            @Value("${platform.agent-enrollment.sensor-url:}") String sensorUrl,
            @Value("${platform.agent-enrollment.sensor-id:sensor-infra-01}") String sensorId
    ) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.agents = Objects.requireNonNull(agents, "agents");
        this.agentRepository = Objects.requireNonNull(agentRepository, "agentRepository");
        this.entities = Objects.requireNonNull(entities, "entities");
        this.signer = Objects.requireNonNull(signer, "signer");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.sensorUrl = sensorUrl == null ? "" : sensorUrl.trim();
        this.sensorId = sensorId;
    }

    public record IssuedAuthority(UUID authorityId, String token, Instant expiresAt) {
    }

    public record Enrollment(String agentId, UUID tenantId, UUID entityId, String sensorUrl,
                             String certificatePem, String caBundlePem) {
    }

    public static final class Refused extends RuntimeException {
        private final int httpStatus;
        private final String code;

        private Refused(int httpStatus, String code, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.code = code;
        }

        public int httpStatus() {
            return httpStatus;
        }

        public String code() {
            return code;
        }
    }

    @Transactional("transactionManager")
    public List<IssuedAuthority> issue(UUID actor, UUID tenantId, UUID siteId, String renewAgentId,
                                       int count, Duration ttl) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(tenantId, "tenantId");
        if (!available()) {
            throw new Refused(409, "AGENT_ENROLLMENT_NOT_ENABLED",
                    "Agent enrollment is not switched on for this installation");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative() || ttl.compareTo(MAX_TTL) > 0) {
            throw invalid("ttlSeconds must be between 1 and " + MAX_TTL.toSeconds());
        }
        if (count < 1 || count > MAX_BATCH) {
            throw invalid("count must be between 1 and " + MAX_BATCH);
        }
        if (!agentRepository.tenantExists(tenantId)) {
            throw invalid("Unknown tenant");
        }
        if (siteId != null && !agentRepository.siteExists(tenantId, siteId)) {
            throw invalid("Site does not exist for tenant");
        }
        String renew = renewAgentId == null || renewAgentId.isBlank() ? null : renewAgentId.trim();
        if (renew != null) {
            if (count != 1 || siteId != null) {
                throw invalid("A renewal authority takes neither count nor siteId");
            }
            agentRepository.findPrincipalById(renew)
                    .filter(agent -> tenantId.equals(agent.tenantId()))
                    .orElseThrow(() -> invalid("Unknown Agent"));
        }
        Instant now = Instant.now();
        Instant expiresAt = now.plus(ttl);
        List<IssuedAuthority> issued = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            byte[] entropy = new byte[32];
            random.nextBytes(entropy);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
            UUID authorityId = UuidV7.generate();
            jdbc.update("""
                    INSERT INTO platform.agent_enrollment_authority
                        (authority_id, token_sha256, tenant_id, site_id, renew_agent_id,
                         created_by, created_at, expires_at)
                    VALUES (:id, :digest, :tenant, :site, :renew, :actor, :now, :expires)
                    """, new MapSqlParameterSource()
                    .addValue("id", authorityId)
                    .addValue("digest", sha256(token))
                    .addValue("tenant", tenantId)
                    .addValue("site", siteId)
                    .addValue("renew", renew)
                    .addValue("actor", actor)
                    .addValue("now", Timestamp.from(now))
                    .addValue("expires", Timestamp.from(expiresAt)));
            Map<String, String> metadata = new LinkedHashMap<>();
            metadata.put("authority_id", authorityId.toString());
            metadata.put("actor_subject_id", actor.toString());
            metadata.put("expires_at", expiresAt.toString());
            if (renew != null) {
                metadata.put("renew_agent_id", renew);
            }
            audit.emitControlEvent(AuditCategory.SECURITY_ADMINISTRATION,
                    AuditActions.AGENT_ENROLLMENT_AUTHORITY_ISSUE, AuditOutcome.SUCCESS, tenantId,
                    "AGENT_ENROLLMENT_AUTHORITY_ISSUED", metadata);
            issued.add(new IssuedAuthority(authorityId, token, expiresAt));
        }
        return issued;
    }

    /** Consumes the authority and does all registration in one transaction: a failure leaves it unused. */
    @Transactional("transactionManager")
    public Enrollment enroll(String token, String csrPem, String hostId, String hostName, String osName,
                             String osVersion) {
        if (hostName == null || !HOST_NAME.matcher(hostName).matches()) {
            throw invalid("hostName is required and may contain letters, digits, '.', '_' and '-'");
        }
        if (hostId == null || !HOST_ID.matcher(hostId).matches()) {
            throw invalid("hostId is required, in the form host- followed by 16 hex characters");
        }
        SensorCsrVerifier.VerifiedCsr csr;
        try {
            csr = SensorCsrVerifier.verify(csrPem);
        } catch (SensorEnrollmentException e) {
            throw invalid("csrPem is not an acceptable certificate request");
        }
        if (!available() || token == null || token.length() > 512) {
            throw rejected();
        }
        Instant now = Instant.now();
        var rows = jdbc.queryForList("""
                UPDATE platform.agent_enrollment_authority
                   SET consumed_at = :now
                 WHERE token_sha256 = :digest AND consumed_at IS NULL AND expires_at > :now
                RETURNING authority_id, tenant_id, site_id, renew_agent_id
                """, new MapSqlParameterSource()
                .addValue("digest", sha256(token))
                .addValue("now", Timestamp.from(now)));
        if (rows.size() != 1) {
            throw rejected();
        }
        Map<String, Object> authority = rows.get(0);
        UUID authorityId = (UUID) authority.get("authority_id");
        UUID tenantId = (UUID) authority.get("tenant_id");
        String renew = (String) authority.get("renew_agent_id");
        String agentId = renew != null ? renew : "agent-" + UuidV7.generate().toString().replace("-", "");
        SensorCertificateSigner.IssuedSensorCertificate issued =
                signer.issue(agentId, csr.subjectPublicKeyInfo());
        UUID entityId;
        try {
            entityId = renew != null
                    ? renewCertificate(tenantId, agentId, issued, hostId)
                    : register(tenantId, (UUID) authority.get("site_id"), agentId, issued,
                            hostId, hostName, osName, osVersion);
        } catch (DomainException e) {
            // IDENTIFIER_CONFLICT here means this host ID is already registered: a reinstalled or cloned
            // host, which needs a renewal authority or a deliberate reconciliation, never a silent merge.
            log.warn("Agent enrollment failed authorityId={} code={}", authorityId, e.getCode());
            throw rejected();
        }
        jdbc.update("UPDATE platform.agent_enrollment_authority SET consumed_agent_id = :agent "
                        + "WHERE authority_id = :id",
                new MapSqlParameterSource().addValue("agent", agentId).addValue("id", authorityId));
        log.info("Agent enrollment accepted agentId={} authorityId={} renewal={}", agentId, authorityId,
                renew != null);
        return new Enrollment(agentId, tenantId, entityId, sensorUrl, issued.certificatePem(),
                issued.caBundlePem());
    }

    private UUID register(UUID tenantId, UUID siteId, String agentId,
                          SensorCertificateSigner.IssuedSensorCertificate issued,
                          String hostId, String hostName, String osName, String osVersion) {
        agents.enrollAgent(agentId, tenantId, siteId);
        var credential = agents.bindCertificate(agentId, issued.certificate());
        Entity server = entities.create(tenantId, "server", hostName, null, hostName, LifecycleState.ACTIVE,
                siteId, null, null, null, null, "agent-enrollment", null);
        entities.addIdentifier(tenantId, server.entityId(), new EntityService.IdentifierInput(
                AgentIngestionValidator.AGENT_HOST_ID_TYPE, AgentIngestionValidator.AGENT_ENTITY_NAMESPACE,
                hostId, BigDecimal.ONE, null, null));
        agents.establishEntityBinding(tenantId, agentId, server.entityId(), credential.fingerprintSha256(),
                hostName, osIdentity(osName, osVersion), true);
        agents.assignToSensor(tenantId, agentId, sensorId);
        return server.entityId();
    }

    private UUID renewCertificate(UUID tenantId, String agentId,
                                  SensorCertificateSigner.IssuedSensorCertificate issued, String hostId) {
        agents.rotateCertificate(agentId, issued.certificate());
        UUID entityId = agentRepository.findActiveEntityBinding(tenantId, agentId)
                .orElseThrow(() -> new AgentControlException("ERR_AGENT_BINDING_INVALID",
                        "Agent has no active server binding"))
                .entityId();
        EntityIdentifier registered = entities.resolveIdentifier(tenantId,
                AgentIngestionValidator.AGENT_ENTITY_NAMESPACE, AgentIngestionValidator.AGENT_HOST_ID_TYPE, hostId);
        if (!entityId.equals(registered.entityId())) {
            throw new AgentControlException("ERR_AGENT_BINDING_INVALID", "Host ID belongs to another server");
        }
        return entityId;
    }

    private static String osIdentity(String osName, String osVersion) {
        Map<String, String> identity = new LinkedHashMap<>();
        identity.put("name", bounded(osName, "linux"));
        identity.put("version", bounded(osVersion, "unknown"));
        try {
            return JSON.writeValueAsString(identity);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String bounded(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String trimmed = value.trim();
        return trimmed.length() > 64 ? trimmed.substring(0, 64) : trimmed;
    }

    private boolean available() {
        return signer.configured() && !sensorUrl.isEmpty();
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Refused invalid(String message) {
        return new Refused(400, "VALIDATION_FAILED", message);
    }

    private static Refused rejected() {
        return new Refused(403, "AGENT_ENROLLMENT_REJECTED", "Enrollment was rejected");
    }
}
