package com.platform.core.domain.alert;

import com.platform.core.api.PageResult;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.AlertPolicyRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Ensures every tenant has an idempotent default DEVICE_DOWN availability policy
 * aligned with POC-01 §4 (P-04 = 3 consecutive windows across distinct sources).
 */
@Service
public class DefaultAvailabilityPolicyService {

    public static final String DEFAULT_POLICY_NAME = "default-device-availability";
    public static final String EVIDENCE_CONTRACT_REF = "contract-device-availability-v1";

    private final TenantService tenants;
    private final AlertPolicyRepository policies;
    private final Clock clock;

    @Autowired
    public DefaultAvailabilityPolicyService(TenantService tenants, AlertPolicyRepository policies) {
        this(tenants, policies, Clock.systemUTC());
    }

    public DefaultAvailabilityPolicyService(TenantService tenants, AlertPolicyRepository policies, Clock clock) {
        this.tenants = tenants;
        this.policies = policies;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public static AlertPolicyDefinitionV1 defaultDefinition() {
        ThresholdExprV1 snmpFail = ThresholdExprV1.staticExpr(
                "snmp-reachability-fail", "snmp.reachability",
                ComparisonV1.simple("EQ", 0.0, "state"),
                ComparisonV1.simple("EQ", 1.0, "state"));
        ThresholdExprV1 icmpFail = ThresholdExprV1.staticExpr(
                "icmp-reachability-fail", "icmp.reachability",
                ComparisonV1.simple("EQ", 0.0, "state"),
                ComparisonV1.simple("EQ", 1.0, "state"));
        ThresholdExprV1 corroborated = ThresholdExprV1.composite(
                "availability-sources", "AND", List.of(snmpFail, icmpFail));
        ThresholdExprV1 consecutive = ThresholdExprV1.consecutive(
                "availability-p04", corroborated, 3, "RESET");

        return new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "icmp.reachability", "availability", false),
                "DEVICE_DOWN",
                consecutive,
                null,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 90),
                EVIDENCE_CONTRACT_REF,
                Map.of("systemDefault", true, "corroborationRequired", true, "minCycles", 3, "recoveryCycles", 2)
        );
    }

    @Transactional("transactionManager")
    public AlertPolicy ensureDefaultPolicy(UUID tenantId, String actorId) {
        tenants.requireExists(tenantId);
        List<AlertPolicy> existing = policies.listPolicies(tenantId, null, PageResult.MAX_LIMIT, 0L);
        for (AlertPolicy policy : existing) {
            if (DEFAULT_POLICY_NAME.equals(policy.name())
                    || (policy.evidenceClass() != null
                    && policy.evidenceClass().toUpperCase(Locale.ROOT).contains("DEVICE_DOWN"))) {
                return policy;
            }
        }

        AlertPolicyDefinitionV1 def = defaultDefinition();
        AlertPolicyValidator.validateOrThrow(tenantId, def);

        Instant now = Instant.now(clock);
        UUID policyId = UuidV7.generate();
        String actor = (actorId == null || actorId.isBlank()) ? "system-bootstrap" : actorId;
        byte[] contentHash = sha256(DEFAULT_POLICY_NAME + "|" + EVIDENCE_CONTRACT_REF);

        AlertPolicy policy = new AlertPolicy(
                policyId,
                tenantId,
                DEFAULT_POLICY_NAME,
                "DEVICE_DOWN",
                Map.of("scopeKind", "TENANT"),
                "ACTIVE",
                1,
                1L,
                now,
                now,
                actor
        );
        AlertPolicyVersion version = new AlertPolicyVersion(
                policyId,
                tenantId,
                1,
                def,
                EVIDENCE_CONTRACT_REF,
                contentHash,
                "ACTIVE",
                "system-default-availability-v1",
                "system-default-availability-v1",
                now,
                actor,
                now
        );
        try {
            policies.insertPolicy(policy);
            policies.insertVersion(version);
            return policy;
        } catch (DuplicateKeyException conflict) {
            return policies.listPolicies(tenantId, null, PageResult.MAX_LIMIT, 0L).stream()
                    .filter(p -> DEFAULT_POLICY_NAME.equals(p.name())
                            || (p.evidenceClass() != null
                            && p.evidenceClass().toUpperCase(Locale.ROOT).contains("DEVICE_DOWN")))
                    .findFirst()
                    .orElseThrow(() -> conflict);
        }
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
