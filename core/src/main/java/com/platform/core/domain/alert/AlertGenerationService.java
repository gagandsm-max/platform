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
            if (operationalUnsupportedPath(version.definition()) != null) {
                continue; // WP-A2S: never prefetch telemetry for a policy that will not be evaluated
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
                    now, Set.copyOf(targetIds), toSamplesMap(batch.snapshotsByEntity())));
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
        List<UUID> unsupportedPolicyIds = new ArrayList<>();
        for (AlertPolicy policy : activePolicies) {
            if (policyFilter != null && !policyFilter.contains(policy.policyId())) {
                continue;
            }
            if (respectCadence && !isPolicyDue(tenantId, policy, now)) {
                continue;
            }
            int verNo = policy.currentVersionNo() == null ? 1 : policy.currentVersionNo();
            AlertPolicyVersion version = policies.findVersion(tenantId, policy.policyId(), verNo).orElse(null);
            if (version != null && version.definition() != null) {
                String unsupportedPath = operationalUnsupportedPath(version.definition());
                if (unsupportedPath != null) {
                    // WP-A2S: permanent incompatibility is reported, not deferred (no retry) and not counted as evaluated.
                    org.slf4j.LoggerFactory.getLogger(AlertGenerationService.class).warn(
                            "policy {} version {} skipped: unsupported temporal nesting at {} (WP-A2S limitation)",
                            policy.policyId(), verNo, unsupportedPath);
                    unsupportedPolicyIds.add(policy.policyId());
                    continue;
                }
            }
            PrefetchedPolicySnapshot snap = prefetched == null ? null : prefetched.byPolicy().get(policy.policyId());
            if (snap == null) {
                deferredPolicyIds.add(policy.policyId());
                continue;
            }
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
                List.copyOf(deferredPolicyIds), List.copyOf(unsupportedPolicyIds));
    }

    /** Path of an unsupported temporal nesting in the root or recovery condition, or null when supported. */
    private static String operationalUnsupportedPath(AlertPolicyDefinitionV1 def) {
        String path = AlertPolicyValidator.unsupportedTemporalNestingPath(def.rootCondition(), "root_condition");
        if (path == null && def.recoveryCondition() != null) {
            path = AlertPolicyValidator.unsupportedTemporalNestingPath(def.recoveryCondition(), "recovery_condition");
        }
        return path;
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
        // POC WP-A2S (LEAD-AUTHORED, NOT_CERTIFIED): fail closed for operational evaluation (live telemetry,
        // or the scheduled prefetched cycle). A policy persisted before the admission guard may nest a
        // CONSECUTIVE/DURATION inside a composite or temporal node; its state would be silently wrong, so it
        // is not evaluated. Existing alerts and evidence are left untouched and other policies continue.
        // Deterministic replay with caller-supplied samples (the test/replay seam) is exempt.
        boolean operationalEvaluation = suppliedSamplesByEntity == null || !allowLiveTelemetryFetch;
        if (operationalEvaluation) {
            String unsupported = operationalUnsupportedPath(def);
            if (unsupported != null) {
                org.slf4j.LoggerFactory.getLogger(AlertGenerationService.class).warn(
                        "policy {} version {} skipped: unsupported temporal nesting at {} (WP-A2S limitation)",
                        policyId, verNo, unsupported);
                if (suppliedSamplesByEntity == null) {
                    throw new DomainException("POLICY_UNSUPPORTED_TEMPORAL_NESTING",
                            "Policy uses CONSECUTIVE/DURATION nested in a composite or temporal node; not supported",
                            Map.of(unsupported, "WP-A2S limitation"));
                }
                return new PolicyEvaluationSummary(policyId, verNo, 0, 0, 0, 0, List.of());
            }
        }
        List<Entity> targets = resolveScopedEntities(tenantId, def.subjectSelector());
        if (targets.isEmpty()) {
            return new PolicyEvaluationSummary(policyId, verNo, 0, 0, 0, 0, List.of());
        }

        List<UUID> targetIds = targets.stream().map(Entity::entityId).toList();
        Map<UUID, CollectorHealthAssessment> collectorMap = collectorPort.assessEntities(tenantId, targetIds, now);

        Map<UUID, Map<String, MetricSample>> samplesMap;
        boolean storeAvailable = true;
        if (suppliedSamplesByEntity != null) {
            samplesMap = suppliedSamplesByEntity;
        } else {
            if (!allowLiveTelemetryFetch) {
                throw new DomainException("ALERT_STORE_UNAVAILABLE", "Telemetry prefetch missing for fenced evaluation");
            }
            TelemetryEvidenceBatch batch = telemetryPort.readLatestForEntities(
                    tenantId, targetIds, now.minus(TELEMETRY_LOOKBACK), now);
            storeAvailable = batch.storeAvailable();
            samplesMap = toSamplesMap(batch.snapshotsByEntity());
        }
        if (!storeAvailable) {
            throw new DomainException("ALERT_STORE_UNAVAILABLE", "Telemetry store unavailable for policy evaluation");
        }
        if (operationalEvaluation) {
            samplesMap = applyFreshness(samplesMap, def.evaluationCadence(), now);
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

        // POC WP-F1 (LEAD-AUTHORED, NOT_CERTIFIED): configured recovery stability. Absent or 1 keeps the
        // legacy single-clear behaviour exactly; no policy state is read for it.
        final int stabilityCount = def.evaluationCadence() == null
                ? 1 : def.evaluationCadence().effectiveRecoveryStabilityCount();
        // A streak persisted before this version was activated was built under another policy version
        // and must not carry over (read once, before this cycle writes any state).
        final boolean streakPredatesActivation = stabilityCount > 1 && version.activatedAt() != null
                && policies.latestEvalUpdatedAtForPolicy(tenantId, policyId)
                        .map(t -> t.isBefore(version.activatedAt())).orElse(false);
        // POC WP-F1-12 (LEAD-AUTHORED, NOT_CERTIFIED): an interval no evaluation covered cannot be continuous
        // qualified TRUE time for a DURATION (see ThresholdEvaluator.bridgeEvaluationGap).
        final long maxEvaluationSpacingSeconds = evaluationSpacingSeconds(def.evaluationCadence());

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

            EvaluationContext ctx = new EvaluationContext(
                    tenantId,
                    eid,
                    now,
                    samplesMap.getOrDefault(eid, Map.of()),
                    collector,
                    existingOpen.orElse(null),
                    ThresholdEvaluator.bridgeEvaluationGap(
                            def.rootCondition(), evalState, now, maxEvaluationSpacingSeconds),
                    Map.of(),
                    depSuppress,
                    false,
                    maintExpected,
                    maintSuppress
            );

            EvaluationDecision decision = ThresholdEvaluator.evaluatePolicy(
                    def.rootCondition(), def.severityMapping(), def.evidenceClass(), ctx);
            if (mutedEntities.contains(eid) && !decision.overlayFlags().contains("MUTED")) {
                List<String> withMuted = new ArrayList<>(decision.overlayFlags());
                withMuted.add("MUTED");
                decision = new EvaluationDecision(
                        decision.outcome(), decision.semanticState(), decision.severity(),
                        decision.confidence(), decision.measuredValue(), decision.reason(),
                        decision.nextState(), List.copyOf(withMuted), decision.recoveryQualified(), decision.pending());
            }

            decision = applyRecoveryStability(stabilityCount, def.rootCondition(), version.activatedAt(),
                    streakPredatesActivation, existingOpen.orElse(null), evalState, decision, ctx);

            // POC WP-F1-12: stamp the evaluation time; the repository stores it as updated_at and reads it back.
            policies.saveEvalState(tenantId, policyId, eid,
                    decision.nextState() == null ? null : decision.nextState().withLastEvaluatedAt(now), now);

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

    private static final Set<String> RECOVERY_STABILITY_RESET_FLAGS = Set.of(
            "MUTED", "MAINTENANCE_EXPECTED_STATE", "SUPPRESSED_MAINTENANCE", "SUPPRESSED_DEPENDENCY");

    /**
     * POC WP-F1 (LEAD-AUTHORED, NOT_CERTIFIED): requires {@code recovery_stability_count} consecutive fresh,
     * qualified, non-pending, distinct clear observations before an open alert may resolve. The streak is
     * the persisted {@code consecutiveClearCount}. Any other cycle (TRUE, UNKNOWN, pending, stale, future,
     * maintenance, mute, dependency suppression) resets it to 0; a replayed or pre-activation observation
     * neither adds nor resets, and a reset keeps the proof time of the last counted clear as a replay floor
     * (in {@code lastUnknownAt}) so already-counted evidence can never start the next streak.
     * Non-final ticks leave the alert, its lifecycle and evidence untouched because
     * the returned decision is not recovery-qualified. Count 1 (or absent) returns the decision unchanged.
     */
    private static EvaluationDecision applyRecoveryStability(
            int required,
            ThresholdExprV1 root,
            Instant versionActivatedAt,
            boolean streakPredatesActivation,
            AlertCurrent existingOpen,
            EvalStateSnapshot previous,
            EvaluationDecision d,
            EvaluationContext ctx
    ) {
        if (required <= 1 || d.nextState() == null) {
            return d;
        }
        // lastObservedAt keeps ONE meaning for every consumer: the evaluation watermark (newest observation
        // consumed). This gate must not repurpose it: HealthQueryService and ServiceImpactService compare it
        // with the entity's latest telemetry. A composite whose lagged sibling is flagged out of order by the
        // evaluator's per-sample guard behaves exactly as it does at count 1 (UNKNOWN, streak resets, never a
        // premature resolve); correcting that needs per-node temporal state (WP-A2S backlog), not this gate.
        boolean qualifiedClear = d.outcome() == TriState.FALSE
                && d.recoveryQualified()
                && !d.pending()
                && !"EXPECTED_STATE".equals(d.semanticState())
                && d.overlayFlags().stream().noneMatch(RECOVERY_STABILITY_RESET_FLAGS::contains);
        boolean hasOpenAlert = existingOpen != null && !"RESOLVED".equals(existingOpen.lifecycleState());
        if (!qualifiedClear) {
            // A reset zeroes the streak but keeps the replay floor (see withStability).
            return withStability(d, 0, false, null, previous.lastUnknownAt());
        }
        if (!hasOpenAlert) {
            return withStability(d, 0, d.recoveryQualified(), null, null);
        }
        // The streak's reference is the proof time of the last counted clear (stored in lastUnknownAt), not the
        // evaluator's high-water lastObservedAt, which an unrelated metric can advance. A streak whose marker
        // predates this version's activation was built under another version and is discarded.
        int prior = streakPredatesActivation ? 0 : previous.consecutiveClearCount();
        Instant marker = prior > 0 ? previous.lastUnknownAt() : null;
        if (marker != null && versionActivatedAt != null && marker.isBefore(versionActivatedAt)) {
            prior = 0;
            marker = null;
        }
        // Replay after a reset (D-F1-02): a reset zeroes the streak, but the proof time of the last counted clear
        // stays in lastUnknownAt (withStability carries it), so after a reset the reference is that floor and a
        // still-fresh, already-counted clear cannot start the next streak, whether or not an unrelated sibling
        // advanced the watermark meanwhile. Floors only ever lag or equal real time, so a stale floor is harmless;
        // a floor above a late-arriving proof costs at most one extra sample (fail-closed).
        Instant reference = prior > 0
                ? (marker != null ? marker : previous.lastObservedAt())
                : previous.lastUnknownAt();
        Instant proof = clearProofObservedAt(root, ctx);
        boolean eligible = proof != null && (versionActivatedAt == null || !proof.isBefore(versionActivatedAt));
        boolean distinct = eligible && (reference == null || proof.isAfter(reference));
        int count = distinct ? prior + 1 : prior;
        if (count >= required) {
            return withStability(d, 0, true, null, null);
        }
        return withStability(d, count, false, distinct ? proof : marker, reference);
    }

    /**
     * Applies the recovery streak to the next state. At streak 0 the replay floor (the last counted proof time,
     * or whatever the previous row held) is carried in {@code lastUnknownAt} so the evaluator's own writes cannot
     * drop it (duration and consecutive clears null that field). It is carried only while no breach accumulation
     * is in progress, because the evaluator reads {@code lastUnknownAt} as "unknown since" for a PAUSE only when
     * {@code conditionStartedAt} is set; it never replaces a later value.
     */
    private static EvaluationDecision withStability(EvaluationDecision d, int clearCount, boolean recoveryQualified,
                                                    Instant proofMarker, Instant replayFloor) {
        EvalStateSnapshot next = d.nextState().withClearStreak(clearCount, proofMarker);
        if (clearCount == 0 && replayFloor != null
                && next.conditionStartedAt() == null && next.consecutiveTrueCount() == 0
                && (next.lastUnknownAt() == null || next.lastUnknownAt().isBefore(replayFloor))) {
            next = next.withLastUnknown(replayFloor);
        }
        return new EvaluationDecision(d.outcome(), d.semanticState(), d.severity(), d.confidence(),
                d.measuredValue(), d.reason(), next, d.overlayFlags(), recoveryQualified, d.pending());
    }

    /**
     * Observation time of the evidence that proves the clear (POC WP-F1-06, Codex and ChatGPT 13 Dec 2026;
     * LEAD-AUTHORED, NOT_CERTIFIED). It is taken from the evidence that DECIDES the expression, with polarity followed
     * through NOT, never from a node that supplies no evidence of the wanted outcome. A node that is UNKNOWN (a
     * BUSINESS_TIME hold, a degraded or missing input) returns the evaluation state it was given, so its
     * {@code lastObservedAt} is a copy of an EARLIER watermark, not an observation of this cycle; counting it let one
     * decisive observation advance the streak twice (NOT(OR(hold, STATIC)): the held leaf lent the previous watermark
     * on the first clear and the replayed watermark on the second). Null when no sound proof exists (never a clear).
     */
    private static Instant clearProofObservedAt(ThresholdExprV1 e, EvaluationContext ctx) {
        return proofObservedAt(e, ctx, TriState.FALSE);
    }

    /**
     * Proof time of {@code e} having the outcome {@code wanted} (TRUE or FALSE). AND is FALSE through its freshest firm
     * FALSE child, OR is TRUE through its freshest firm TRUE child (a replayed deciding child cannot be hidden behind a
     * newer sibling, and an UNKNOWN sibling lends nothing); AND-TRUE and OR-FALSE need every child, so the oldest child
     * proof applies; NOT proves its child with the opposite outcome; GROUP is transparent. A wrapper that passes its
     * child's decision through (DEPENDENCY, an applicable BUSINESS_TIME, DURATION, CONSECUTIVE) proves {@code wanted}
     * only if the wrapper itself evaluates to it, firm and not pending, and then takes the proof from its CHILD with the
     * same polarity (POC WP-F1-07, ChatGPT 13 Dec 2026 handoff (4); LEAD-AUTHORED, NOT_CERTIFIED): a wrapper's own
     * state watermark is the maximum over every leaf beneath it, including siblings that decide nothing, so reading
     * it let a replayed deciding leaf be lifted by a newer breaching sibling. Any other node proves {@code wanted} only
     * if it evaluates to it, firm and not pending, and then by its own observation time.
     */
    private static Instant proofObservedAt(ThresholdExprV1 e, EvaluationContext ctx, TriState wanted) {
        if (e == null || e.kind() == null) {
            return null;
        }
        if ("GROUP".equals(e.kind())) {
            return proofObservedAt(e.child(), ctx, wanted);
        }
        if ("COMPOSITE".equals(e.kind())) {
            List<ThresholdExprV1> children = e.children();
            if (children == null || children.isEmpty()) {
                return null;
            }
            String op = e.operator();
            if ("NOT".equals(op)) {
                return children.size() == 1
                        ? proofObservedAt(children.get(0), ctx, wanted == TriState.TRUE ? TriState.FALSE : TriState.TRUE)
                        : null;
            }
            boolean anAndIsFalseOrAnOrIsTrue = ("AND".equals(op) && wanted == TriState.FALSE)
                    || ("OR".equals(op) && wanted == TriState.TRUE);
            if (anAndIsFalseOrAnOrIsTrue) {
                Instant freshest = null;
                for (ThresholdExprV1 child : children) {
                    EvaluationDecision cd = ThresholdEvaluator.evaluateNode(child, ctx);
                    if (cd.outcome() == wanted && !cd.pending()) {
                        Instant t = proofObservedAt(child, ctx, wanted);
                        if (t != null && (freshest == null || t.isAfter(freshest))) {
                            freshest = t;
                        }
                    }
                }
                return freshest;
            }
            if (!"AND".equals(op) && !"OR".equals(op)) {
                return null;
            }
            Instant oldest = null;
            for (ThresholdExprV1 child : children) {
                Instant t = proofObservedAt(child, ctx, wanted);
                if (t == null) {
                    return null;
                }
                if (oldest == null || t.isBefore(oldest)) {
                    oldest = t;
                }
            }
            return oldest;
        }
        EvaluationDecision d = ThresholdEvaluator.evaluateNode(e, ctx);
        if (d.outcome() != wanted || d.pending() || d.nextState() == null) {
            return null;
        }
        if (isPassThroughWrapper(e.kind())) {
            // The wrapper decides exactly as its child does (a held BUSINESS_TIME is UNKNOWN and returned above), so
            // the evidence that decides is the child's, with the same polarity. An unqualified or inactive DEPENDENCY
            // returns its child's decision unchanged; an active one only adds overlay flags, which the gate reads
            // from the decision, not from this walk, so suppression is unaffected.
            return proofObservedAt(e.child(), ctx, wanted);
        }
        return d.nextState().lastObservedAt();
    }

    /** Wrapper kinds whose outcome, pending flag and evidence are their single child's (see proofObservedAt). */
    private static boolean isPassThroughWrapper(String kind) {
        return "DEPENDENCY".equals(kind) || "BUSINESS_TIME".equals(kind)
                || "DURATION".equals(kind) || "CONSECUTIVE".equals(kind);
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
        boolean isFiring = decision.outcome() == TriState.TRUE
                || "MONITORING_DEGRADED".equals(decision.semanticState());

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
                Map.of(
                        "semanticState", decision.semanticState(),
                        "outcome", decision.outcome().name(),
                        "confidence", decision.confidence(),
                        "reason", decision.reason() == null ? "" : decision.reason()
                ),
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

    /** Per-metric observation time when known; otherwise the entity-level latest timestamp (compat). */
    private static Instant observedAtFor(EntityTelemetrySnapshot snap, String metricId) {
        Instant t = snap.metricTimestamps().get(metricId);
        return t != null ? t : snap.latestTimestamp();
    }

    /**
     * WP-F2 (LEAD-AUTHORED, NOT_CERTIFIED): operational evidence older than the policy's max staleness
     * (default 300 s when absent or non-positive), or timestamped after evaluation time, is not current
     * evidence. Such a sample becomes quality UNKNOWN: it can neither fire nor qualify a recovery.
     * A missing timestamp is left to the evaluator, which already returns UNKNOWN.
     */
    private static Map<UUID, Map<String, MetricSample>> applyFreshness(
            Map<UUID, Map<String, MetricSample>> samplesByEntity, EvaluationCadenceV1 cadence, Instant now) {
        int maxStale = cadence == null || cadence.maxStalenessSeconds() == null || cadence.maxStalenessSeconds() <= 0
                ? DEFAULT_MAX_STALENESS_SECONDS : cadence.maxStalenessSeconds();
        Instant oldest = now.minusSeconds(maxStale);
        Map<UUID, Map<String, MetricSample>> out = new HashMap<>();
        for (Map.Entry<UUID, Map<String, MetricSample>> e : samplesByEntity.entrySet()) {
            Map<String, MetricSample> fresh = new HashMap<>();
            for (Map.Entry<String, MetricSample> m : e.getValue().entrySet()) {
                MetricSample s = m.getValue();
                boolean unusable = s.observedAt() != null && (s.observedAt().isAfter(now) || s.observedAt().isBefore(oldest));
                fresh.put(m.getKey(), unusable
                        ? new MetricSample(s.metricId(), s.numericValue(), s.counterValue(), 0, s.observedAt(), s.unit())
                        : s);
            }
            out.put(e.getKey(), fresh);
        }
        return out;
    }

    private static final int DEFAULT_MAX_STALENESS_SECONDS = 300;

    /**
     * Allowance for ordinary scheduler delay on top of the cadence-derived spacing (POC WP-F1-12 redesign). A policy
     * that is evaluated late is not an interrupted policy; this must stay above the delay a loaded scheduler adds,
     * because a false interruption restarts a DURATION clock and starves a healthy alert.
     */
    private static final int EVALUATION_JITTER_SECONDS = 30;

    /**
     * The longest spacing between two consecutive evaluations of one policy and entity that still counts as continuous
     * evaluation of a running DURATION. A fixed-interval policy tolerates one missed evaluation: two intervals plus the
     * jitter allowance. An evidence-driven policy (no interval, e.g. ON_EVIDENCE) is evaluated as evidence arrives, so a
     * silence longer than its staleness bound (default 300 s, the bound applyFreshness uses) plus the allowance is a
     * lapse. A longer spacing means no evaluation covered the interval (Core or scheduler interruption, or a closed
     * business-time window nobody evaluated), whatever the age of the samples then found.
     */
    private static long evaluationSpacingSeconds(EvaluationCadenceV1 cadence) {
        if (cadence != null && cadence.intervalSeconds() != null && cadence.intervalSeconds() > 0) {
            return 2L * cadence.intervalSeconds() + EVALUATION_JITTER_SECONDS;
        }
        long maxStale = cadence == null || cadence.maxStalenessSeconds() == null || cadence.maxStalenessSeconds() <= 0
                ? DEFAULT_MAX_STALENESS_SECONDS : cadence.maxStalenessSeconds();
        return maxStale + EVALUATION_JITTER_SECONDS;
    }

    private static Map<UUID, Map<String, MetricSample>> toSamplesMap(Map<UUID, EntityTelemetrySnapshot> snapshots) {
        Map<UUID, Map<String, MetricSample>> map = new HashMap<>();
        for (Map.Entry<UUID, EntityTelemetrySnapshot> entry : snapshots.entrySet()) {
            EntityTelemetrySnapshot snap = entry.getValue();
            Map<String, MetricSample> entitySamples = new HashMap<>();
            for (Map.Entry<String, Double> m : snap.numericMetrics().entrySet()) {
                int q = snap.metricQualities().getOrDefault(m.getKey(), snap.worstQuality());
                String counterVal = snap.counterMetrics().get(m.getKey());
                entitySamples.put(m.getKey(), new MetricSample(
                        m.getKey(), m.getValue(), counterVal, q, observedAtFor(snap, m.getKey()), null));
            }
            for (Map.Entry<String, String> c : snap.counterMetrics().entrySet()) {
                if (!entitySamples.containsKey(c.getKey())) {
                    int q = snap.metricQualities().getOrDefault(c.getKey(), snap.worstQuality());
                    entitySamples.put(c.getKey(), new MetricSample(
                            c.getKey(), null, c.getValue(), q, observedAtFor(snap, c.getKey()), null));
                }
            }
            map.put(entry.getKey(), entitySamples);
        }
        return map;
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
            List<UUID> deferredPolicyIds,
            List<UUID> unsupportedPolicyIds
    ) {
        public PrefetchedEvaluationResult(TenantEvaluationSummary summary, List<UUID> deferredPolicyIds) {
            this(summary, deferredPolicyIds, List.of());
        }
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
