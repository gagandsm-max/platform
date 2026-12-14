package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.PageResult;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.AlertPolicyRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Ensures every tenant has an idempotent default DEVICE_DOWN availability policy
 * aligned with POC-01 §4 (P-04 = 3 consecutive failed cycles across distinct sources;
 * P-05 = 2 consecutive good cycles to recover).
 *
 * <p>Per Platform_22 PRD-MIA-004 / REQ-MIA-004, this creates the default policy in
 * {@code DRAFT} without literal backtest/shadow placeholders; promotion to {@code ACTIVE}
 * proceeds through {@link AlertPolicyService#advanceLifecycle} (DRAFT -> BACKTEST -> SHADOW -> ACTIVE).
 */
@Service
public class DefaultAvailabilityPolicyService {

    public static final String DEFAULT_POLICY_NAME = "default-device-availability";
    public static final String EVIDENCE_CONTRACT_REF = "contract-device-availability-v1";

    private final TenantService tenants;
    private final AlertPolicyRepository policies;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Autowired
    public DefaultAvailabilityPolicyService(
            TenantService tenants,
            AlertPolicyRepository policies,
            ObjectMapper mapper
    ) {
        this(tenants, policies, mapper, Clock.systemUTC());
    }

    public DefaultAvailabilityPolicyService(TenantService tenants, AlertPolicyRepository policies) {
        this(tenants, policies, defaultMapper(), Clock.systemUTC());
    }

    public DefaultAvailabilityPolicyService(TenantService tenants, AlertPolicyRepository policies, Clock clock) {
        this(tenants, policies, defaultMapper(), clock);
    }

    DefaultAvailabilityPolicyService(
            TenantService tenants,
            AlertPolicyRepository policies,
            ObjectMapper mapper,
            Clock clock
    ) {
        this.tenants = tenants;
        this.policies = policies;
        this.mapper = mapper == null ? defaultMapper() : mapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    private static ObjectMapper defaultMapper() {
        return new ObjectMapper().findAndRegisterModules();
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

        ThresholdExprV1 snmpGood = ThresholdExprV1.staticExpr(
                "snmp-reachability-good", "snmp.reachability",
                ComparisonV1.simple("EQ", 1.0, "state"),
                null);
        ThresholdExprV1 icmpGood = ThresholdExprV1.staticExpr(
                "icmp-reachability-good", "icmp.reachability",
                ComparisonV1.simple("EQ", 1.0, "state"),
                null);
        ThresholdExprV1 bothGood = ThresholdExprV1.composite(
                "availability-recovery-sources", "AND", List.of(snmpGood, icmpGood));
        ThresholdExprV1 recovery = ThresholdExprV1.consecutive(
                "availability-p05-recovery", bothGood, 2, "RESET");

        // LinkedHashMap preserves deterministic key order across JVMs for content_hash stability.
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("systemDefault", true);
        metadata.put("corroborationRequired", true);
        metadata.put("minCycles", 3);
        metadata.put("recoveryCycles", 2);

        return new AlertPolicyDefinitionV1(
                "1.0",
                new SubjectSelectorV1("TENANT", null, "icmp.reachability", "availability", false),
                "DEVICE_DOWN",
                consecutive,
                recovery,
                new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 30, 90),
                EVIDENCE_CONTRACT_REF,
                Collections.unmodifiableMap(metadata)
        );
    }

    @Transactional("transactionManager")
    public AlertPolicy ensureDefaultPolicy(UUID tenantId, String actorId) {
        tenants.requireExists(tenantId);
        Optional<AlertPolicy> existing = findExistingDefaultOrActiveDeviceDown(tenantId);
        if (existing.isPresent()) {
            return existing.get();
        }

        AlertPolicyDefinitionV1 def = defaultDefinition();
        AlertPolicyValidator.validateOrThrow(tenantId, def);

        Instant now = Instant.now(clock);
        UUID policyId = UuidV7.generate();
        String actor = (actorId == null || actorId.isBlank()) ? "system-bootstrap" : actorId;
        byte[] contentHash = AlertPolicyService.hashDefinition(mapper, def);

        AlertPolicy policy = new AlertPolicy(
                policyId,
                tenantId,
                DEFAULT_POLICY_NAME,
                "DEVICE_DOWN",
                Map.of("scopeKind", "TENANT"),
                "DRAFT",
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
                "DRAFT",
                null,
                null,
                null,
                null,
                now
        );

        // ON CONFLICT (tenant_id, name) DO NOTHING avoids aborting the PostgreSQL transaction (25P02).
        if (policies.insertPolicyIfAbsent(policy)) {
            policies.insertVersion(version);
            return policy;
        }
        return findExistingPolicy(tenantId, false)
                .orElseThrow(() -> new IllegalStateException(
                        "Concurrent default policy insert conflicted but existing row was not found for tenant " + tenantId));
    }

    private Optional<AlertPolicy> findExistingDefaultOrActiveDeviceDown(UUID tenantId) {
        return findExistingPolicy(tenantId, true);
    }

    private Optional<AlertPolicy> findExistingPolicy(UUID tenantId, boolean includeActiveDeviceDown) {
        Optional<AlertPolicy> byName = policies.findPolicyByName(tenantId, DEFAULT_POLICY_NAME);
        if (byName.isPresent()) {
            return byName;
        }
        AlertPolicy activeDeviceDown = null;
        long offset = 0L;
        while (true) {
            List<AlertPolicy> page = policies.listPolicies(tenantId, null, PageResult.MAX_LIMIT, offset);
            if (page == null || page.isEmpty()) {
                break;
            }
            for (AlertPolicy policy : page) {
                if (DEFAULT_POLICY_NAME.equals(policy.name())) {
                    return Optional.of(policy);
                }
                if (includeActiveDeviceDown
                        && activeDeviceDown == null
                        && "ACTIVE".equals(policy.lifecycleState())
                        && policy.evidenceClass() != null
                        && policy.evidenceClass().toUpperCase(Locale.ROOT).contains("DEVICE_DOWN")) {
                    activeDeviceDown = policy;
                }
            }
            if (page.size() < PageResult.MAX_LIMIT) {
                break;
            }
            offset += PageResult.MAX_LIMIT;
        }
        return Optional.ofNullable(activeDeviceDown);
    }
}
