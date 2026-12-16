package com.platform.core.domain.alert;

import com.platform.core.api.PageResult;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.health.CollectorHealthAssessment;
import com.platform.core.domain.health.CollectorHealthPort;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.domain.incident.EntityDependencyEdge;
import com.platform.core.domain.incident.ServiceMember;
import com.platform.core.domain.inventory.Entity;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertMuteRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.EvidenceRefRepository;
import com.platform.core.persistence.MaintenanceWindowRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.SuppressionRuleRepository;
import com.platform.core.persistence.TopologyDependencyRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Evaluates persisted alert policies against real telemetry (or bounded deterministic samples),
 * persists immutable evidence references, generates/deduplicates {@code alert_current} rows,
 * records immutable {@code alert_lifecycle_event} entries, and qualifies recovery transitions.
 */
@Service
public class AlertGenerationService {

    private static final Duration TELEMETRY_LOOKBACK = Duration.ofHours(1);

    private final TenantService tenants;
    private final EntityService entities;
    private final AlertPolicyRepository policies;
    private final AlertCurrentRepository alertRepo;
    private final AlertLifecycleEventRepository eventRepo;
    private final EvidenceRefRepository evidenceRepo;
    private final TelemetryHealthEvidencePort telemetryPort;
    private final CollectorHealthPort collectorPort;
    private final MembershipRepository memberships;
    private final MaintenanceWindowRepository maintenanceRepo;
    private final AlertMuteRepository muteRepo;
    private final SuppressionRuleRepository suppressionRepo;
    private final TopologyDependencyRepository topologyRepo;
    private final Clock clock;
    private final PlatformTransactionManager transactionManager;

    @Autowired
    public AlertGenerationService(
            TenantService tenants,
            EntityService entities,
            AlertPolicyRepository policies,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository eventRepo,
            EvidenceRefRepository evidenceRepo,
            TelemetryHealthEvidencePort telemetryPort,
            CollectorHealthPort collectorPort,
            MembershipRepository memberships,
            @Nullable MaintenanceWindowRepository maintenanceRepo,
            @Nullable AlertMuteRepository muteRepo,
            @Nullable SuppressionRuleRepository suppressionRepo,
            @Nullable TopologyDependencyRepository topologyRepo,
            PlatformTransactionManager transactionManager
    ) {
        this(tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships,
                maintenanceRepo, muteRepo, suppressionRepo, topologyRepo, Clock.systemUTC(), transactionManager);
    }

    AlertGenerationService(
            TenantService tenants,
            EntityService entities,
            AlertPolicyRepository policies,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository eventRepo,
            EvidenceRefRepository evidenceRepo,
            TelemetryHealthEvidencePort telemetryPort,
            CollectorHealthPort collectorPort,
            MembershipRepository memberships,
            Clock clock
    ) {
        this(tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships, null, null, null, null, clock, null);
    }

    AlertGenerationService(
            TenantService tenants,
            EntityService entities,
            AlertPolicyRepository policies,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository eventRepo,
            EvidenceRefRepository evidenceRepo,
            TelemetryHealthEvidencePort telemetryPort,
            CollectorHealthPort collectorPort,
            MembershipRepository memberships,
            @Nullable MaintenanceWindowRepository maintenanceRepo,
            @Nullable AlertMuteRepository muteRepo,
            @Nullable SuppressionRuleRepository suppressionRepo,
            @Nullable TopologyDependencyRepository topologyRepo,
            Clock clock
    ) {
        this(tenants, entities, policies, alertRepo, eventRepo, evidenceRepo,
                telemetryPort, collectorPort, memberships,
                maintenanceRepo, muteRepo, suppressionRepo, topologyRepo, clock, null);
    }

    AlertGenerationService(
            TenantService tenants,
            EntityService entities,
            AlertPolicyRepository policies,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository eventRepo,
            EvidenceRefRepository evidenceRepo,
            TelemetryHealthEvidencePort telemetryPort,
            CollectorHealthPort collectorPort,
            MembershipRepository memberships,
            @Nullable MaintenanceWindowRepository maintenanceRepo,
            @Nullable AlertMuteRepository muteRepo,
            @Nullable SuppressionRuleRepository suppressionRepo,
            @Nullable TopologyDependencyRepository topologyRepo,
            Clock clock,
            @Nullable PlatformTransactionManager transactionManager
    ) {
        this.tenants = tenants;
        this.entities = entities;
        this.policies = policies;
        this.alertRepo = alertRepo;
        this.eventRepo = eventRepo;
        this.evidenceRepo = evidenceRepo;
        this.telemetryPort = telemetryPort;
        this.collectorPort = collectorPort;
        this.memberships = memberships;
        this.maintenanceRepo = maintenanceRepo;
        this.muteRepo = muteRepo;
        this.suppressionRepo = suppressionRepo;
        this.topologyRepo = topologyRepo;
        this.clock = clock;
        this.transactionManager = transactionManager;
    }

    /**
     * Evaluates all ACTIVE policies in a tenant against real ClickHouse/Collector evidence.
     * Prefetch runs outside the policy-lock transaction (see {@link #evaluateTenantPolicies(UUID, Instant, String, int, boolean)}).
     */
    public TenantEvaluationSummary evaluateTenantPolicies(
            UUID tenantId,
            Instant evaluatedAtOverride,
            String actorId
    ) {
        return evaluateTenantPolicies(tenantId, evaluatedAtOverride, actorId, 50, false);
    }

    /**
     * Reads ClickHouse telemetry snapshots for due ACTIVE policies outside any PostgreSQL write lock
     * so fenced evaluation cycles do not hold {@code FOR UPDATE NOWAIT} across ClickHouse HTTP I/O.
     */
    public PrefetchedTenantTelemetry prefetchTenantTelemetry(
            UUID tenantId,
            Instant evaluatedAtOverride,
            int maxPoliciesPerCycle,
            boolean respectCadence
    ) {
        tenants.requireExists(tenantId);
        Instant now = evaluatedAtOverride == null ? Instant.now(clock) : evaluatedAtOverride;
        int limit = Math.max(1, Math.min(maxPoliciesPerCycle, PageResult.MAX_LIMIT));
        List<AlertPolicy> activePolicies = policies.listPolicies(tenantId, "ACTIVE", limit, 0);
        Map<UUID, PrefetchedPolicySnapshot> byPolicy = new HashMap<>();
        for (AlertPolicy policy : activePolicies) {
            if (respectCadence && !isPolicyDue(tenantId, policy, now)) {
                continue;
            }
            int verNo = policy.currentVersionNo() == null ? 1 : policy.currentVersionNo();
            AlertPolicyVersion version = policies.findVersion(tenantId, policy.policyId(), verNo).orElse(null);
            if (version == null || version.definition() == null) {
                continue;
            }
            List<Entity> targets = resolveScopedEntities(tenantId, version.definition().subjectSelector());
            if (targets.isEmpty()) {
                byPolicy.put(policy.policyId(), new PrefetchedPolicySnapshot(now, Set.of(), Map.of()));
                continue;
            }
            List<UUID> targetIds = targets.stream().map(Entity::entityId).toList();
            TelemetryEvidenceBatch batch = telemetryPort.readLatestForEntities(
                    tenantId, targetIds, now.minus(TELEMETRY_LOOKBACK), now);
            if (!batch.storeAvailable()) {
                throw new DomainException("ALERT_STORE_UNAVAILABLE", "Telemetry store unavailable for policy evaluation");
            }
            byPolicy.put(policy.policyId(), new PrefetchedPolicySnapshot(
                    now, Set.copyOf(targetIds), toSamplesMap(tenantId, batch.snapshotsByEntity())));
        }
        return new PrefetchedTenantTelemetry(Map.copyOf(byPolicy));
    }

    /**
     * Evaluates due ACTIVE policies inside an existing PostgreSQL transaction using pre-fetched
     * ClickHouse telemetry snapshots without ever invoking ClickHouse inside the transaction.
     * Policies missing from prefetch or whose scoped target set expanded are deferred cleanly.
     */
    @Transactional("transactionManager")
    public PrefetchedEvaluationResult evaluateTenantPoliciesWithPrefetched(
            UUID tenantId,
            Instant evaluatedAtOverride,
            String actorId,
            int maxPoliciesPerCycle,
            boolean respectCadence,
            PrefetchedTenantTelemetry prefetched
    ) {
        return evaluateTenantPoliciesWithPrefetched(
                tenantId, evaluatedAtOverride, actorId, maxPoliciesPerCycle, respectCadence, prefetched, null);
    }

    @Transactional("transactionManager")
    public PrefetchedEvaluationResult evaluateTenantPoliciesWithPrefetched(
            UUID tenantId,
            Instant evaluatedAtOverride,
            String actorId,
            int maxPoliciesPerCycle,
            boolean respectCadence,
            PrefetchedTenantTelemetry prefetched,
            @Nullable Set<UUID> policyFilter
    ) {
        tenants.requireExists(tenantId);
        Instant now = evaluatedAtOverride == null ? Instant.now(clock) : evaluatedAtOverride;
        int limit = Math.max(1, Math.min(maxPoliciesPerCycle, PageResult.MAX_LIMIT));
        List<AlertPolicy> activePolicies = policies.listPolicies(tenantId, "ACTIVE", limit, 0);
        int created = 0;
        int updated = 0;
        int resolved = 0;
        List<PolicyEvaluationSummary> summaries = new ArrayList<>();
        List<UUID> deferredPolicyIds = new ArrayList<>();
        for (AlertPolicy policy : activePolicies) {
            if (policyFilter != null && !policyFilter.contains(policy.policyId())) {
                continue;
            }
            if (respectCadence && !isPolicyDue(tenantId, policy, now)) {
                continue;
            }
            PrefetchedPolicySnapshot snap = prefetched == null ? null : prefetched.byPolicy().get(policy.policyId());
            if (snap == null) {
                deferredPolicyIds.add(policy.policyId());
                continue;
            }
            int verNo = policy.currentVersionNo() == null ? 1 : policy.currentVersionNo();
            AlertPolicyVersion version = policies.findVersion(tenantId, policy.policyId(), verNo).orElse(null);
            if (version == null || version.definition() == null) {
                continue;
            }
            List<Entity> currentTargets = resolveScopedEntities(tenantId, version.definition().subjectSelector());
            boolean targetExpanded = currentTargets.stream()
                    .anyMatch(e -> !snap.targetEntityIds().contains(e.entityId()));
            if (targetExpanded) {
                deferredPolicyIds.add(policy.policyId());
                continue;
            }
            PolicyEvaluationSummary summary = evaluatePolicyInternal(
                    tenantId, policy.policyId(), now, snap.samplesByEntity(),
                    null, null, actorId, false);
            summaries.add(summary);
            created += summary.alertsCreated();
            updated += summary.alertsUpdated();
            resolved += summary.alertsResolved();
        }
        return new PrefetchedEvaluationResult(
                new TenantEvaluationSummary(tenantId, summaries.size(), created, updated, resolved, summaries),
                List.copyOf(deferredPolicyIds));
    }

    /**
     * Bounded evaluation of ACTIVE policies for a tenant.
     * When {@code respectCadence} is true, policies whose latest evaluation timestamp is newer than
     * their configured {@link EvaluationCadenceV1#intervalSeconds()} are skipped cleanly.
     * <p>
     * Multi-policy cycles prefetch all due telemetry before any policy {@code FOR UPDATE} lock so
     * outbound evidence I/O never runs while earlier policy locks remain held in the same transaction.
     * Single-policy {@link #evaluatePolicy} still fetches then locks within its own transaction.
     */
    public TenantEvaluationSummary evaluateTenantPolicies(
            UUID tenantId,
            Instant evaluatedAtOverride,
            String actorId,
            int maxPoliciesPerCycle,
            boolean respectCadence
    ) {
        // Prefetch ClickHouse/collector evidence outside any policy lock / write transaction.
        PrefetchedTenantTelemetry prefetched = prefetchTenantTelemetry(
                tenantId, evaluatedAtOverride, maxPoliciesPerCycle, respectCadence);
        // Enter an explicit transaction for lock + DB writes. Self-invocation cannot rely on
        // Spring @Transactional proxy interception of evaluateTenantPoliciesWithPrefetched.
        if (transactionManager == null) {
            return evaluateTenantPoliciesWithPrefetched(
                    tenantId, evaluatedAtOverride, actorId, maxPoliciesPerCycle, respectCadence, prefetched)
                    .summary();
        }
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        return tx.execute(status -> evaluateTenantPoliciesWithPrefetched(
                tenantId, evaluatedAtOverride, actorId, maxPoliciesPerCycle, respectCadence, prefetched)
                .summary());
    }

    private boolean isPolicyDue(UUID tenantId, AlertPolicy policy, Instant now) {
        int intervalSec = 60;
        if (policy.currentVersionNo() != null) {
            Optional<AlertPolicyVersion> ver = policies.findVersion(tenantId, policy.policyId(), policy.currentVersionNo());
            if (ver.isPresent() && ver.get().definition() != null
                    && ver.get().definition().evaluationCadence() != null
                    && ver.get().definition().evaluationCadence().intervalSeconds() != null) {
                intervalSec = Math.max(1, ver.get().definition().evaluationCadence().intervalSeconds());
            }
        }
        Optional<Instant> lastEval = policies.latestEvalUpdatedAtForPolicy(tenantId, policy.policyId());
        if (lastEval.isEmpty()) {
            return true;
        }
        return !now.isBefore(lastEval.get().plusSeconds(intervalSec));
    }

    /**
     * Evaluates an ACTIVE policy across matching tenant entities using live ClickHouse/Collector evidence
     * (or caller-supplied deterministic samples when testing/replaying bounded ticks).
     */
    @Transactional("transactionManager")
    public PolicyEvaluationSummary evaluatePolicy(
            UUID tenantId,
            UUID policyId,
            Instant evaluatedAtOverride,
            Map<UUID, Map<String, MetricSample>> suppliedSamplesByEntity,
            Set<UUID> expectedMaintenanceEntities,
            Set<UUID> suppressedMaintenanceEntities,
            String actorId
    ) {
        return evaluatePolicyInternal(
                tenantId, policyId, evaluatedAtOverride, suppliedSamplesByEntity,
                expectedMaintenanceEntities, suppressedMaintenanceEntities, actorId, true);
    }

    private PolicyEvaluationSummary evaluatePolicyInternal(
            UUID tenantId,
            UUID policyId,
            Instant evaluatedAtOverride,
            Map<UUID, Map<String, MetricSample>> suppliedSamplesByEntity,
            Set<UUID> expectedMaintenanceEntities,
            Set<UUID> suppressedMaintenanceEntities,
            String actorId,
            boolean allowLiveTelemetryFetch
    ) {
        tenants.requireExists(tenantId);
        AlertPolicy policy = policies.findPolicy(tenantId, policyId)
                .orElseThrow(() -> new DomainException("POLICY_NOT_FOUND", "Alert policy not found"));
        if (!"ACTIVE".equals(policy.lifecycleState())) {
            throw new DomainException("INVALID_TRANSITION",
                    "Only ACTIVE policies may generate customer alerts (current=" + policy.lifecycleState() + ")");
        }
        int verNo = policy.currentVersionNo() == null ? 1 : policy.currentVersionNo();
        AlertPolicyVersion version = policies.findVersion(tenantId, policyId, verNo)
                .orElseThrow(() -> new DomainException("VERSION_NOT_FOUND", "Policy version not found"));

        Instant now = evaluatedAtOverride == null ? Instant.now(clock) : evaluatedAtOverride;
        AlertPolicyDefinitionV1 def = version.definition();
        List<Entity> targets = resolveScopedEntities(tenantId, def.subjectSelector());
        if (targets.isEmpty()) {
            return new PolicyEvaluationSummary(policyId, verNo, 0, 0, 0, 0, List.of());
        }

        List<UUID> targetIds = targets.stream().map(Entity::entityId).toList();
        Map<UUID, CollectorHealthAssessment> collectorMap = collectorPort.assessEntities(tenantId, targetIds, now);

        Map<UUID, Map<String, MetricSample>> samplesMap;
        boolean storeAvailable = true;
        final Map<UUID, EntityTelemetrySnapshot> snapshotsByEntity;
        if (suppliedSamplesByEntity != null) {
            samplesMap = suppliedSamplesByEntity;
            snapshotsByEntity = Map.of();
        } else {
            if (!allowLiveTelemetryFetch) {
                throw new DomainException("ALERT_STORE_UNAVAILABLE", "Telemetry prefetch missing for fenced evaluation");
            }
            TelemetryEvidenceBatch batch = telemetryPort.readLatestForEntities(
                    tenantId, targetIds, now.minus(TELEMETRY_LOOKBACK), now);
            storeAvailable = batch.storeAvailable();
            snapshotsByEntity = batch.snapshotsByEntity();
            samplesMap = toSamplesMap(tenantId, snapshotsByEntity);
        }
        if (!storeAvailable) {
            throw new DomainException("ALERT_STORE_UNAVAILABLE", "Telemetry store unavailable for policy evaluation");
        }

        // Remote evidence acquisition above must finish before taking the policy authority lock.
        // A concurrent activation either waits for this evaluation or invalidates its source version.
        policies.lockPolicy(tenantId, policyId);
        AlertPolicy lockedPolicy = policies.findPolicy(tenantId, policyId)
                .orElseThrow(() -> new DomainException("POLICY_NOT_FOUND", "Alert policy not found"));
        if (lockedPolicy.version() != policy.version()
                || !"ACTIVE".equals(lockedPolicy.lifecycleState())
                || !java.util.Objects.equals(lockedPolicy.currentVersionNo(), policy.currentVersionNo())) {
            throw new DomainException("STALE_VERSION", "Policy changed during evidence acquisition");
        }

        int fired = 0;
        int updated = 0;
        int resolved = 0;
        List<AlertCurrent> touchedAlerts = new ArrayList<>();

        MaintenanceResolution maintenance = resolveMaintenance(
                tenantId, targets, now, expectedMaintenanceEntities, suppressedMaintenanceEntities);
        Set<UUID> mutedEntities = resolveMutedEntities(tenantId, now);
        Set<UUID> dependencySuppressedEntities = resolveDependencySuppressedEntities(tenantId, targetIds, now);

        for (Entity entity : targets) {
            UUID eid = entity.entityId();
            String alertKey = canonicalAlertKey(policyId, eid);
            Optional<AlertCurrent> existingOpen = alertRepo.findOpenByTenantAndKeyForUpdate(tenantId, alertKey);
            EvalStateSnapshot evalState = policies.loadEvalState(tenantId, policyId, eid);
            CollectorHealthAssessment collector = collectorMap.getOrDefault(
                    eid, CollectorHealthAssessment.unknown("NO_COLLECTOR_RECORD"));

            boolean maintExpected = maintenance.expectedEntities().contains(eid);
            boolean maintSuppress = maintenance.suppressedEntities().contains(eid);
            boolean depSuppress = dependencySuppressedEntities.contains(eid);

            long maxEvidenceAge = def.evaluationCadence() != null && def.evaluationCadence().maxStalenessSeconds() != null
                    ? Math.max(1L, def.evaluationCadence().maxStalenessSeconds())
                    : EvaluationContext.DEFAULT_MAX_EVIDENCE_AGE_SECONDS;
            ReferenceAssessment refAssessment = assessReferenceContext(
                    eid, collector, snapshotsByEntity, samplesMap, now, maxEvidenceAge);
            EvaluationContext ctx = new EvaluationContext(
                    tenantId,
                    eid,
                    now,
                    samplesMap.getOrDefault(eid, Map.of()),
                    collector,
                    existingOpen.orElse(null),
                    evalState,
                    Map.of(),
                    depSuppress,
                    false,
                    maintExpected,
                    maintSuppress,
                    maxEvidenceAge,
                    refAssessment.referenceTargetHealthy(),
                    refAssessment.referenceConfidence(),
                    refAssessment.sharedFailureDomainSuspect()
            );

            EvaluationDecision decision = ThresholdEvaluator.evaluatePolicy(
                    def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(), ctx);
            if (mutedEntities.contains(eid) && !decision.overlayFlags().contains("MUTED")) {
                List<String> withMuted = new ArrayList<>(decision.overlayFlags());
                withMuted.add("MUTED");
                decision = new EvaluationDecision(
                        decision.outcome(), decision.semanticState(), decision.severity(),
                        decision.confidence(), decision.measuredValue(), decision.reason(),
                        decision.nextState(), List.copyOf(withMuted), decision.recoveryQualified(),
                        decision.qualificationDetail());
            }

            policies.saveEvalState(tenantId, policyId, eid, decision.nextState(), now);

            AlertCurrent persisted = persistDecision(
                    tenantId, policy, version, entity, alertKey, existingOpen.orElse(null), decision, now, actorId);
            if (persisted != null) {
                touchedAlerts.add(persisted);
                if (existingOpen.isEmpty()) {
                    fired++;
                } else if ("RESOLVED".equals(persisted.lifecycleState())) {
                    resolved++;
                } else {
                    updated++;
                }
            }
        }

        return new PolicyEvaluationSummary(policyId, verNo, targets.size(), fired, updated, resolved, touchedAlerts);
    }

    private AlertCurrent persistDecision(
            UUID tenantId,
            AlertPolicy policy,
            AlertPolicyVersion version,
            Entity entity,
            String alertKey,
            AlertCurrent existingOpen,
            EvaluationDecision decision,
            Instant now,
            String actorId
    ) {
        UUID entityId = entity.entityId();
        boolean openDownInvalidated = existingOpen != null
                && "DOWN".equalsIgnoreCase(existingOpen.semanticState())
                && !"DOWN".equalsIgnoreCase(decision.semanticState())
                && !decision.recoveryQualified();
        boolean isFiring = decision.outcome() == TriState.TRUE
                || "MONITORING_DEGRADED".equals(decision.semanticState())
                || openDownInvalidated;

        if (isFiring) {
            String targetLifecycle = existingOpen != null
                    && ("RESOLVED".equals(existingOpen.lifecycleState())
                    || "MONITORING_RECOVERY".equals(existingOpen.lifecycleState()))
                    ? "NEW"
                    : (existingOpen == null ? "NEW" : existingOpen.lifecycleState());
            boolean reuseExistingEvidence = existingOpen != null
                    && existingOpen.evidenceRef() != null
                    && targetLifecycle.equals(existingOpen.lifecycleState())
                    && Objects.equals(decision.semanticState(), existingOpen.semanticState())
                    && Objects.equals(decision.severity(), existingOpen.severity())
                    && Objects.equals(decision.confidence(), existingOpen.confidence());
            String evidenceRef = reuseExistingEvidence
                    ? existingOpen.evidenceRef()
                    : "evidence:" + createEvidence(tenantId, policy, entityId, decision, now);
            if (existingOpen == null) {
                UUID alertId = UuidV7.generate();
                AlertCurrent created = new AlertCurrent(
                        alertId,
                        tenantId,
                        alertKey,
                        entityId,
                        policy.policyId(),
                        version.versionNo(),
                        decision.semanticState(),
                        decision.severity(),
                        decision.confidence(),
                        "NEW",
                        null,
                        null,
                        null,
                        decision.overlayFlags(),
                        1,
                        now,
                        now,
                        evidenceRef,
                        null,
                        1L,
                        now,
                        now
                );
                boolean inserted = alertRepo.insertIfNoOpenConflict(created);
                if (inserted) {
                    appendEvent(tenantId, alertId, "NONE", "NEW", actorId, decision.reason(), now,
                            Map.of("semanticState", decision.semanticState(), "severity", decision.severity(),
                                    "confidence", decision.confidence(), "evidenceRef", evidenceRef));
                    return created;
                }
                // Concurrent evaluator won the initial open-key race without aborting the PostgreSQL transaction; lock winner and deduplicate.
                Optional<AlertCurrent> winner = alertRepo.findOpenByTenantAndKeyForUpdate(tenantId, alertKey);
                if (winner.isPresent()) {
                    return applyFiringDeduplication(
                            tenantId, policy, version, winner.get(), decision, evidenceRef, now, actorId);
                }
                throw new DomainException("RESOURCE_CONFLICT", "Concurrent open alert race unresolved for key " + alertKey);
            } else {
                return applyFiringDeduplication(
                        tenantId, policy, version, existingOpen, decision, evidenceRef, now, actorId);
            }
        }

        // Clear / recovery path (only when existing open alert exists and clear rule is enabled).
        if (existingOpen != null
                && "CLEAR".equals(version.definition().severityMapping().onFalse())
                && decision.outcome() == TriState.FALSE
                && decision.recoveryQualified()
                && !"RESOLVED".equals(existingOpen.lifecycleState())) {

            UUID evidenceId = createEvidence(tenantId, policy, entityId, decision, now);
            String evidenceRef = "evidence:" + evidenceId;
            String nextLifecycle = "EXPECTED_STATE".equals(decision.semanticState())
                    ? existingOpen.lifecycleState()
                    : "RESOLVED";
            AlertCurrent recovered = new AlertCurrent(
                    existingOpen.alertId(),
                    tenantId,
                    existingOpen.alertKey(),
                    entityId,
                    policy.policyId(),
                    version.versionNo(),
                    decision.semanticState(),
                    existingOpen.severity(),
                    decision.confidence(),
                    nextLifecycle,
                    existingOpen.assigneeRef(),
                    existingOpen.ackedBy(),
                    existingOpen.ackedAt(),
                    recomputeOverlays(existingOpen.overlayFlags(), decision.overlayFlags()),
                    existingOpen.occurrenceCount(),
                    existingOpen.firstFiredAt(),
                    now,
                    evidenceRef,
                    existingOpen.incidentId(),
                    existingOpen.version() + 1L,
                    existingOpen.createdAt(),
                    now
            );
            int rows = alertRepo.updateAlertWithExpectedVersion(recovered, existingOpen.version());
            if (rows == 0) {
                Optional<AlertCurrent> refreshed = alertRepo.findOpenByTenantAndKeyForUpdate(tenantId, existingOpen.alertKey());
                if (refreshed.isPresent() && !"RESOLVED".equals(refreshed.get().lifecycleState())) {
                    AlertCurrent current = refreshed.get();
                    AlertCurrent retryRecovered = new AlertCurrent(
                            current.alertId(), tenantId, current.alertKey(), entityId, policy.policyId(), version.versionNo(),
                            decision.semanticState(), current.severity(), decision.confidence(), nextLifecycle,
                            current.assigneeRef(), current.ackedBy(), current.ackedAt(),
                            recomputeOverlays(current.overlayFlags(), decision.overlayFlags()),
                            current.occurrenceCount(), current.firstFiredAt(), now, evidenceRef,
                            current.incidentId(), current.version() + 1L, current.createdAt(), now);
                    int retried = alertRepo.updateAlertWithExpectedVersion(retryRecovered, current.version());
                    if (retried == 0) {
                        throw new DomainException("STALE_VERSION", "Concurrent alert update conflict during recovery");
                    }
                    appendEvent(tenantId, current.alertId(), current.lifecycleState(), nextLifecycle,
                            actorId, "Recovery qualified: " + decision.reason(), now,
                            Map.of("evidenceRef", evidenceRef, "semanticState", decision.semanticState()));
                    return retryRecovered;
                }
                throw new DomainException("STALE_VERSION", "Concurrent alert update conflict during recovery");
            }
            appendEvent(tenantId, existingOpen.alertId(), existingOpen.lifecycleState(), nextLifecycle,
                    actorId, "Recovery qualified: " + decision.reason(), now,
                    Map.of("evidenceRef", evidenceRef, "semanticState", decision.semanticState()));
            return recovered;
        }
        return null;
    }

    private AlertCurrent applyFiringDeduplication(
            UUID tenantId,
            AlertPolicy policy,
            AlertPolicyVersion version,
            AlertCurrent existingOpen,
            EvaluationDecision decision,
            String evidenceRef,
            Instant now,
            String actorId
    ) {
        return applyFiringDeduplicationAttempt(tenantId, policy, version, existingOpen, decision, evidenceRef, now, actorId, true);
    }

    private AlertCurrent applyFiringDeduplicationAttempt(
            UUID tenantId,
            AlertPolicy policy,
            AlertPolicyVersion version,
            AlertCurrent existingOpen,
            EvaluationDecision decision,
            String evidenceRef,
            Instant now,
            String actorId,
            boolean allowRetry
    ) {
        String targetLifecycle = "RESOLVED".equals(existingOpen.lifecycleState())
                || "MONITORING_RECOVERY".equals(existingOpen.lifecycleState())
                ? "NEW"
                : existingOpen.lifecycleState();
        AlertCurrent updatedRow = new AlertCurrent(
                existingOpen.alertId(),
                tenantId,
                existingOpen.alertKey(),
                existingOpen.entityId(),
                policy.policyId(),
                version.versionNo(),
                decision.semanticState(),
                decision.severity(),
                decision.confidence(),
                targetLifecycle,
                existingOpen.assigneeRef(),
                existingOpen.ackedBy(),
                existingOpen.ackedAt(),
                recomputeOverlays(existingOpen.overlayFlags(), decision.overlayFlags()),
                existingOpen.occurrenceCount() + 1,
                existingOpen.firstFiredAt(),
                now,
                evidenceRef,
                existingOpen.incidentId(),
                existingOpen.version() + 1L,
                existingOpen.createdAt(),
                now
        );
        int updated = alertRepo.updateAlertWithExpectedVersion(updatedRow, existingOpen.version());
        if (updated == 0) {
            if (allowRetry) {
                Optional<AlertCurrent> refreshed = alertRepo.findOpenByTenantAndKeyForUpdate(tenantId, existingOpen.alertKey());
                if (refreshed.isPresent()) {
                    return applyFiringDeduplicationAttempt(
                            tenantId, policy, version, refreshed.get(), decision, evidenceRef, now, actorId, false);
                }
            }
            throw new DomainException("STALE_VERSION", "Concurrent alert update conflict during evaluation");
        }
        if (!targetLifecycle.equals(existingOpen.lifecycleState())
                || !decision.semanticState().equals(existingOpen.semanticState())) {
            appendEvent(tenantId, existingOpen.alertId(), existingOpen.lifecycleState(), targetLifecycle,
                    actorId, decision.reason(), now,
                    Map.of("occurrenceCount", updatedRow.occurrenceCount(), "evidenceRef", evidenceRef));
        }
        return updatedRow;
    }

    private UUID createEvidence(
            UUID tenantId,
            AlertPolicy policy,
            UUID entityId,
            EvaluationDecision decision,
            Instant now
    ) {
        UUID evidenceId = UuidV7.generate();
        String quality = "HIGH".equals(decision.confidence()) || "MEDIUM".equals(decision.confidence())
                ? decision.confidence()
                : ("LOW".equals(decision.confidence()) ? "DEGRADED" : "UNKNOWN");
        String sourceRef = policy.policyId() + "/" + entityId + "/" + now.toEpochMilli();
        byte[] hash = sha256(sourceRef + "|" + decision.semanticState() + "|" + decision.measuredValue());
        Map<String, Object> summary = new java.util.LinkedHashMap<>();
        summary.put("semanticState", decision.semanticState());
        summary.put("outcome", decision.outcome().name());
        summary.put("confidence", decision.confidence());
        summary.put("reason", decision.reason() == null ? "" : decision.reason());
        if (decision.qualificationDetail() != null && !decision.qualificationDetail().isEmpty()) {
            summary.putAll(decision.qualificationDetail());
        }
        EvidenceRefRecord ref = new EvidenceRefRecord(
                evidenceId,
                tenantId,
                "POLICY_EVALUATION",
                "alert-engine",
                sourceRef,
                entityId,
                now,
                now,
                quality,
                hash,
                "STANDARD",
                Map.copyOf(summary),
                now
        );
        evidenceRepo.insert(ref);
        return evidenceId;
    }

    private void appendEvent(
            UUID tenantId,
            UUID alertId,
            String fromState,
            String toState,
            String actorId,
            String reason,
            Instant occurredAt,
            Map<String, Object> detail
    ) {
        long seq = eventRepo.nextSeqForAlert(tenantId, alertId);
        eventRepo.append(new AlertLifecycleEvent(
                UuidV7.generate(),
                tenantId,
                alertId,
                seq,
                fromState,
                toState,
                actorId == null ? "SYSTEM" : "USER",
                actorId == null ? "alert-engine" : actorId,
                reason,
                detail,
                occurredAt
        ));
    }

    private List<Entity> resolveScopedEntities(UUID tenantId, SubjectSelectorV1 selector) {
        List<Entity> allItems = new ArrayList<>();
        for (int page = 1; page <= 20; page++) {
            PageResult<Entity> slice = entities.list(tenantId, page, PageResult.MAX_LIMIT);
            allItems.addAll(slice.items());
            if (!slice.hasMore() || slice.items().isEmpty()) {
                break;
            }
        }
        if (selector == null || "TENANT".equals(selector.scopeKind())) {
            return List.copyOf(allItems);
        }
        if ("ENTITY".equals(selector.scopeKind())) {
            return allItems.stream().filter(e -> e.entityId().equals(selector.scopeId())).toList();
        }
        if ("SITE".equals(selector.scopeKind())) {
            return allItems.stream().filter(e -> selector.scopeId().equals(e.siteId())).toList();
        }
        if ("GROUP".equals(selector.scopeKind())) {
            if (memberships == null) {
                throw new DomainException("VALIDATION_FAILED", "GROUP scope evaluation requires membership repository");
            }
            if (selector.scopeId() == null) {
                return List.of();
            }
            Set<UUID> groupMembers = new HashSet<>(memberships.listEntityIdsInGroup(tenantId, selector.scopeId()));
            return allItems.stream().filter(e -> groupMembers.contains(e.entityId())).toList();
        }
        if ("SERVICE".equals(selector.scopeKind())) {
            if (topologyRepo == null) {
                throw new DomainException("VALIDATION_FAILED", "SERVICE scope evaluation requires topology repository");
            }
            if (selector.scopeId() == null) {
                return List.of();
            }
            Set<UUID> serviceMembers = topologyRepo.listServiceMembers(tenantId, selector.scopeId()).stream()
                    .map(ServiceMember::entityId)
                    .collect(java.util.stream.Collectors.toSet());
            return allItems.stream().filter(e -> serviceMembers.contains(e.entityId())).toList();
        }
        throw new DomainException("VALIDATION_FAILED", "Unsupported alert policy scope kind: " + selector.scopeKind());
    }

    private record ReferenceAssessment(
            boolean referenceTargetHealthy,
            String referenceConfidence,
            boolean sharedFailureDomainSuspect
    ) {}

    private static boolean isFreshTimestamp(Instant ts, Instant evaluatedAt, long maxEvidenceAgeSeconds) {
        if (ts == null || evaluatedAt == null || ts.isAfter(evaluatedAt)) {
            return false;
        }
        long ageSec = java.time.Duration.between(ts, evaluatedAt).getSeconds();
        return ageSec >= 0 && ageSec <= Math.max(1L, maxEvidenceAgeSeconds);
    }

    private static ReferenceAssessment assessReferenceContext(
            UUID targetEntityId,
            CollectorHealthAssessment collector,
            Map<UUID, EntityTelemetrySnapshot> snapshotsByEntity,
            Map<UUID, Map<String, MetricSample>> samplesMap,
            Instant evaluatedAt,
            long maxEvidenceAgeSeconds
    ) {
        if (collector == null || collector.collectorId() == null) {
            return new ReferenceAssessment(false, "UNKNOWN", false);
        }
        String sensorId = collector.collectorId();
        int freshSameSensorPeers = 0;
        int healthySameSensorPeers = 0;
        int failedSameSensorPeers = 0;
        if (snapshotsByEntity != null && !snapshotsByEntity.isEmpty()) {
            for (Map.Entry<UUID, EntityTelemetrySnapshot> entry : snapshotsByEntity.entrySet()) {
                if (targetEntityId.equals(entry.getKey())) {
                    continue;
                }
                EntityTelemetrySnapshot peer = entry.getValue();
                if (peer == null || peer.numericMetrics().isEmpty()) {
                    continue;
                }
                boolean hasPerMetricTs = !peer.metricTimestamps().isEmpty();
                boolean hasPerMetricSensor = !peer.metricSensors().isEmpty();
                // Legacy aggregate snapshots without per-metric timestamp/sensor maps cannot
                // isolate reachability freshness/Sensor provenance from unrelated metrics.
                boolean mixedLegacyAggregate = (!hasPerMetricTs || !hasPerMetricSensor)
                        && (peer.numericMetrics().size() > 1
                        || peer.numericMetrics().keySet().stream().anyMatch(m -> !isReachabilityMetricId(m)));
                if (mixedLegacyAggregate) {
                    continue;
                }
                boolean peerHasFreshSameSensorReachability = false;
                boolean anyPositive = false;
                boolean anyZero = false;
                for (Map.Entry<String, Double> metricEntry : peer.numericMetrics().entrySet()) {
                    String metricId = metricEntry.getKey();
                    Double val = metricEntry.getValue();
                    if (!isReachabilityMetricId(metricId) || val == null) {
                        continue;
                    }
                    Instant metricTs = hasPerMetricTs
                            ? peer.metricTimestamps().get(metricId)
                            : peer.latestTimestamp();
                    String metricSensor = hasPerMetricSensor
                            ? peer.metricSensors().get(metricId)
                            : peer.latestSensorId();
                    if (!sensorId.equals(metricSensor)
                            || !isFreshTimestamp(metricTs, evaluatedAt, maxEvidenceAgeSeconds)) {
                        continue;
                    }
                    peerHasFreshSameSensorReachability = true;
                    int quality = peer.metricQualities().getOrDefault(metricId, peer.worstQuality());
                    if (quality == 1 && val > 0.0) {
                        anyPositive = true;
                    } else if (val == 0.0) {
                        anyZero = true;
                    }
                }
                if (!peerHasFreshSameSensorReachability) {
                    continue;
                }
                freshSameSensorPeers++;
                if (anyPositive) {
                    healthySameSensorPeers++;
                } else if (anyZero) {
                    failedSameSensorPeers++;
                }
            }
        } else if (samplesMap != null && !samplesMap.isEmpty()) {
            for (Map.Entry<UUID, Map<String, MetricSample>> entry : samplesMap.entrySet()) {
                if (targetEntityId.equals(entry.getKey())) {
                    continue;
                }
                Map<String, MetricSample> peerSamples = entry.getValue();
                if (peerSamples == null || peerSamples.isEmpty()) {
                    continue;
                }
                boolean peerHasFreshSameSensorReachability = false;
                boolean anyPositive = false;
                boolean anyZero = false;
                for (MetricSample s : peerSamples.values()) {
                    if (s == null || !isReachabilityMetricId(s.metricId())) {
                        continue;
                    }
                    if (!sensorId.equals(s.vantageId())
                            || !isFreshTimestamp(s.observedAt(), evaluatedAt, maxEvidenceAgeSeconds)) {
                        continue;
                    }
                    peerHasFreshSameSensorReachability = true;
                    if (s.quality() == 1 && s.numericValue() != null && s.numericValue() > 0.0) {
                        anyPositive = true;
                    } else if (s.numericValue() != null && s.numericValue() == 0.0) {
                        anyZero = true;
                    }
                }
                if (!peerHasFreshSameSensorReachability) {
                    continue;
                }
                freshSameSensorPeers++;
                if (anyPositive) {
                    healthySameSensorPeers++;
                } else if (anyZero) {
                    failedSameSensorPeers++;
                }
            }
        }
        if (freshSameSensorPeers == 0) {
            return new ReferenceAssessment(false, "UNKNOWN", false);
        }
        if (healthySameSensorPeers == 0 && failedSameSensorPeers > 0) {
            return new ReferenceAssessment(false, "LOW", true);
        }
        if (healthySameSensorPeers > 0) {
            return new ReferenceAssessment(true, "HIGH", false);
        }
        return new ReferenceAssessment(false, "UNKNOWN", false);
    }

    private static Map<UUID, Map<String, MetricSample>> toSamplesMap(
            UUID tenantId,
            Map<UUID, EntityTelemetrySnapshot> snapshots
    ) {
        Map<UUID, Map<String, MetricSample>> map = new HashMap<>();
        for (Map.Entry<UUID, EntityTelemetrySnapshot> entry : snapshots.entrySet()) {
            EntityTelemetrySnapshot snap = entry.getValue();
            Map<String, MetricSample> entitySamples = new HashMap<>();
            for (Map.Entry<String, Double> m : snap.numericMetrics().entrySet()) {
                String metricId = m.getKey();
                int q = snap.metricQualities().getOrDefault(metricId, snap.worstQuality());
                String counterVal = snap.counterMetrics().get(metricId);
                String sourceId = inferMetricSourceId(metricId, snap);
                String vantageId = inferMetricVantage(metricId, snap);
                Instant sampleTs = snap.metricTimestamps().getOrDefault(metricId, snap.latestTimestamp());
                entitySamples.put(metricId, new MetricSample(
                        metricId, m.getValue(), counterVal, q, sampleTs, null,
                        sourceId, vantageId, null, tenantId, snap.entityId(), "ACTIVE"));
            }
            for (Map.Entry<String, String> c : snap.counterMetrics().entrySet()) {
                String metricId = c.getKey();
                if (!entitySamples.containsKey(metricId)) {
                    int q = snap.metricQualities().getOrDefault(metricId, snap.worstQuality());
                    String sourceId = inferMetricSourceId(metricId, snap);
                    String vantageId = inferMetricVantage(metricId, snap);
                    Instant sampleTs = snap.metricTimestamps().getOrDefault(metricId, snap.latestTimestamp());
                    entitySamples.put(metricId, new MetricSample(
                            metricId, null, c.getValue(), q, sampleTs, null,
                            sourceId, vantageId, null, tenantId, snap.entityId(), "ACTIVE"));
                }
            }
            map.put(entry.getKey(), entitySamples);
        }
        return map;
    }

    private static boolean isReachabilityMetricId(String metricId) {
        if (metricId == null || metricId.isBlank()) {
            return false;
        }
        int at = metricId.indexOf('@');
        String base = at >= 0 ? metricId.substring(0, at) : metricId;
        return "snmp.reachability".equals(base) || "icmp.reachability".equals(base);
    }

    private static String inferMetricVantage(String metricId, EntityTelemetrySnapshot snap) {
        int at = metricId == null ? -1 : metricId.indexOf('@');
        if (at >= 0 && at + 1 < metricId.length()) {
            return metricId.substring(at + 1);
        }
        String perMetricSensor = metricId == null ? null : snap.metricSensors().get(metricId);
        if (perMetricSensor != null && !perMetricSensor.isBlank()) {
            return perMetricSensor;
        }
        return snap.latestSensorId();
    }

    private static String inferMetricSourceId(String metricId, EntityTelemetrySnapshot snap) {
        String vantage = inferMetricVantage(metricId, snap);
        String proto = null;
        if (metricId != null) {
            String lower = metricId.toLowerCase(Locale.ROOT);
            if (lower.startsWith("icmp.") || lower.contains("icmp")) {
                proto = "ICMP";
            } else if (lower.startsWith("snmp.") || lower.contains("snmp")) {
                proto = "SNMP";
            } else if (lower.startsWith("tcp.") || lower.contains("tcp")) {
                proto = "TCP";
            }
        }
        if (proto == null && snap.sourceProtocol() != null && !snap.sourceProtocol().isBlank()) {
            proto = snap.sourceProtocol();
        }
        if (proto == null && vantage == null) {
            return null;
        }
        return (proto != null ? proto : "SOURCE") + "@" + (vantage != null ? vantage : "unknown");
    }

    private static String canonicalAlertKey(UUID policyId, UUID entityId) {
        return "policy:" + policyId + "|entity:" + entityId;
    }

    private static final Set<String> TRANSIENT_EVAL_OVERLAYS = Set.of(
            "MUTED", "MAINTENANCE_EXPECTED_STATE", "SUPPRESSED_MAINTENANCE",
            "SUPPRESSED_DEPENDENCY", "COLLECTOR_OFFLINE", "COLLECTOR_DEGRADED", "FLAPPING"
    );

    private static List<String> recomputeOverlays(List<String> existing, List<String> computedThisTick) {
        Set<String> merged = new HashSet<>();
        if (existing != null) {
            for (String flag : existing) {
                if (!TRANSIENT_EVAL_OVERLAYS.contains(flag)) {
                    merged.add(flag);
                }
            }
        }
        if (computedThisTick != null) {
            merged.addAll(computedThisTick);
        }
        return merged.stream().sorted().toList();
    }

    private static byte[] sha256(String input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private MaintenanceResolution resolveMaintenance(
            UUID tenantId,
            List<Entity> targets,
            Instant now,
            Set<UUID> explicitExpected,
            Set<UUID> explicitSuppressed
    ) {
        if (explicitExpected != null || explicitSuppressed != null) {
            return new MaintenanceResolution(
                    explicitExpected == null ? Set.of() : explicitExpected,
                    explicitSuppressed == null ? Set.of() : explicitSuppressed);
        }
        if (maintenanceRepo == null) {
            return new MaintenanceResolution(Set.of(), Set.of());
        }
        List<MaintenanceWindow> windows = maintenanceRepo.listByTenant(tenantId, null);
        Set<UUID> expected = new HashSet<>();
        Set<UUID> suppressed = new HashSet<>();
        for (MaintenanceWindow w : windows) {
            if ("CANCELLED".equals(w.state()) || "ENDED".equals(w.state()) || "EXPIRED".equals(w.state())) {
                continue;
            }
            if (now.isBefore(w.startsAt()) || !now.isBefore(w.endsAt())) {
                continue;
            }
            for (Entity entity : targets) {
                if (matchesScope(tenantId, entity, w.scope())) {
                    if ("EXPECTED_STATE".equals(w.effect())) {
                        expected.add(entity.entityId());
                    } else {
                        suppressed.add(entity.entityId());
                    }
                }
            }
        }
        return new MaintenanceResolution(expected, suppressed);
    }

    private Set<UUID> resolveMutedEntities(UUID tenantId, Instant now) {
        if (muteRepo == null) {
            return Set.of();
        }
        Set<UUID> muted = new HashSet<>();
        for (AlertMute mute : muteRepo.listActive(tenantId, now)) {
            if ("SCOPE".equals(mute.targetType()) || "ENTITY".equals(mute.targetType())) {
                try {
                    muted.add(UUID.fromString(mute.targetRef()));
                } catch (IllegalArgumentException ignored) {
                    // Non-UUID scope refs handled elsewhere.
                }
            }
        }
        return muted;
    }

    private Set<UUID> resolveDependencySuppressedEntities(UUID tenantId, List<UUID> targetIds, Instant now) {
        if (suppressionRepo == null || topologyRepo == null) {
            return Set.of();
        }
        boolean hasDepRule = suppressionRepo.listByTenant(tenantId).stream()
                .anyMatch(r -> r.enabled() && "DEPENDENCY".equals(r.type()));
        if (!hasDepRule) {
            return Set.of();
        }
        List<EntityDependencyEdge> freshEdges = topologyRepo.listActiveEdges(tenantId).stream()
                .filter(e -> e.isFreshAt(now) && !"LOW".equals(e.confidence()))
                .toList();
        if (freshEdges.isEmpty()) {
            return Set.of();
        }
        List<AlertCurrent> openAlerts = alertRepo.listFiltered(
                tenantId, null, null, null, null, null, null, null, PageResult.MAX_LIMIT, 0);
        Set<UUID> failingUpstreamEntities = new HashSet<>();
        for (AlertCurrent a : openAlerts) {
            if (!"CLOSED".equalsIgnoreCase(a.lifecycleState()) && !"RESOLVED".equalsIgnoreCase(a.lifecycleState())) {
                failingUpstreamEntities.add(a.entityId());
            }
        }
        Set<UUID> suppressed = new HashSet<>();
        for (EntityDependencyEdge e : freshEdges) {
            if (("DEPENDS_ON".equals(e.relationship()) || "HOSTED_ON".equals(e.relationship()))
                    && failingUpstreamEntities.contains(e.dstEntityId())) {
                suppressed.add(e.srcEntityId());
            } else if (("UPSTREAM_OF".equals(e.relationship()) || "SERVES".equals(e.relationship()))
                    && failingUpstreamEntities.contains(e.srcEntityId())) {
                suppressed.add(e.dstEntityId());
            }
        }
        return suppressed;
    }

    private boolean matchesScope(UUID tenantId, Entity entity, Map<String, Object> scope) {
        if (scope == null || scope.isEmpty()) {
            return true;
        }
        Object kindObj = scope.get("scopeKind");
        Object idObj = scope.get("scopeId");
        if (kindObj == null) {
            Object entityIdObj = scope.get("entityId");
            if (entityIdObj != null) {
                return entity.entityId().toString().equals(entityIdObj.toString());
            }
            Object siteIdObj = scope.get("siteId");
            if (siteIdObj != null) {
                return entity.siteId() != null && entity.siteId().toString().equals(siteIdObj.toString());
            }
            return true;
        }
        String kind = kindObj.toString().trim().toUpperCase(java.util.Locale.ROOT);
        if ("TENANT".equals(kind)) {
            return true;
        }
        if (idObj == null) {
            return false;
        }
        String idStr = idObj.toString().trim();
        return switch (kind) {
            case "ENTITY" -> entity.entityId().toString().equals(idStr);
            case "SITE" -> entity.siteId() != null && entity.siteId().toString().equals(idStr);
            case "GROUP" -> memberships != null && memberships.listEntityIdsInGroup(tenantId, UUID.fromString(idStr))
                    .contains(entity.entityId());
            case "SERVICE" -> topologyRepo != null && topologyRepo.listServiceMembers(tenantId, UUID.fromString(idStr)).stream()
                    .anyMatch(m -> entity.entityId().equals(m.entityId()));
            default -> false;
        };
    }

    public record PrefetchedPolicySnapshot(
            Instant fetchedAt,
            Set<UUID> targetEntityIds,
            Map<UUID, Map<String, MetricSample>> samplesByEntity
    ) {
    }

    public record PrefetchedTenantTelemetry(
            Map<UUID, PrefetchedPolicySnapshot> byPolicy
    ) {
    }

    public record PrefetchedEvaluationResult(
            TenantEvaluationSummary summary,
            List<UUID> deferredPolicyIds
    ) {
    }

    private record MaintenanceResolution(Set<UUID> expectedEntities, Set<UUID> suppressedEntities) {
    }

    public record PolicyEvaluationSummary(
            UUID policyId,
            int versionNo,
            int evaluatedEntities,
            int alertsCreated,
            int alertsUpdated,
            int alertsResolved,
            List<AlertCurrent> alerts
    ) {
    }

    public record TenantEvaluationSummary(
            UUID tenantId,
            int policiesEvaluated,
            int alertsCreated,
            int alertsUpdated,
            int alertsResolved,
            List<PolicyEvaluationSummary> policySummaries
    ) {
    }
}
