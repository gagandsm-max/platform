package com.platform.core.domain.intelligence;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertGenerationService;
import com.platform.core.domain.alert.AlertGenerationService.TenantEvaluationSummary;
import com.platform.core.domain.alert.DefaultAvailabilityPolicyService;
import com.platform.core.domain.health.HealthQueryService;
import com.platform.core.domain.health.TelemetryArrivalListener;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentCorrelationService;
import com.platform.core.domain.incident.RcaEngineService;
import com.platform.core.domain.reporting.ReportObligation;
import com.platform.core.domain.reporting.ReportingService;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.OperationalIntelligencePipelineRepository;
import com.platform.core.persistence.ReportRepository;
import com.platform.core.id.UuidV7;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Governed end-to-end Operational Intelligence pipeline coordinator:
 * <ol>
 *   <li>Receives bounded, coalesced telemetry arrival notifications from {@link TelemetryArrivalListener}.</li>
 *   <li>Executes periodic + telemetry-triggered cycles under durable PostgreSQL lease fencing
 *       ({@code platform.op_intel_schedule_state}) to avoid overlapping execution and survive restarts.</li>
 *   <li>Chains: Telemetry -> Policy Evaluation -> Alert Generation -> Incident Correlation ->
 *       Deterministic RCA -> Health Summary check -> Due Scheduled Reports.</li>
 * </ol>
 */
@Service
public class OperationalIntelligencePipelineService implements TelemetryArrivalListener {

    private static final Logger log = LoggerFactory.getLogger(OperationalIntelligencePipelineService.class);
    private static final int MAX_PENDING_DIRTY_TENANTS = 1024;
    private static final int MAX_OVERFLOW_TENANTS = 256;
    private static final int MAX_DRAIN_EXECUTOR_QUEUE = 4;

    private final TenantService tenants;
    private final OperationalIntelligencePipelineRepository pipelineRepo;
    private final AlertGenerationService alertGeneration;
    private final IncidentCorrelationService incidentCorrelation;
    private final IncidentRepository incidentRepo;
    private final RcaEngineService rcaEngine;
    private final HealthQueryService healthQueries;
    private final ReportRepository reportRepo;
    private final ReportingService reportingService;
    private final String leaseOwner;
    private final int maxTenantsPerTick;
    private final int maxPoliciesPerTenant;
    private final int maxRcaPerTick;
    private final Duration leaseDuration;
    private final Duration telemetryCooldown;
    private final Clock clock;

    private final ConcurrentHashMap<UUID, Instant> pendingTelemetryTenants = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Instant> overflowTelemetryTenants = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Instant> lastTelemetryRunByTenant = new ConcurrentHashMap<>();
    private final AtomicBoolean asyncDrainScheduled = new AtomicBoolean(false);
    private final AtomicLong catchupRequested = new AtomicLong(1);
    private long catchupAcknowledged;
    private long catchupScanGeneration;
    private volatile UUID catchupCursor;
    private final AtomicLong droppedOverflowEvents = new AtomicLong(0);
    private final AtomicLong cyclesStarted = new AtomicLong(0);
    private final AtomicLong cyclesSucceeded = new AtomicLong(0);
    private final AtomicLong cyclesPartial = new AtomicLong(0);
    private final AtomicLong cyclesFailed = new AtomicLong(0);
    private final AtomicLong catchupDeferredCount = new AtomicLong(0);
    private final AtomicLong prefetchDriftRetries = new AtomicLong(0);
    private final AtomicLong lastCycleDurationMs = new AtomicLong(0);
    private final ConcurrentHashMap<UUID, TenantSelfObservability> tenantObservability = new ConcurrentHashMap<>();
    private final ExecutorService asyncExecutor;
    private volatile DefaultAvailabilityPolicyService defaultAvailabilityPolicies;

    @Autowired(required = false)
    public void setDefaultAvailabilityPolicies(DefaultAvailabilityPolicyService defaultAvailabilityPolicies) {
        this.defaultAvailabilityPolicies = defaultAvailabilityPolicies;
    }

    private static final class TenantSelfObservability {
        final AtomicLong cyclesStarted = new AtomicLong(0);
        final AtomicLong cyclesSucceeded = new AtomicLong(0);
        final AtomicLong cyclesPartial = new AtomicLong(0);
        final AtomicLong cyclesFailed = new AtomicLong(0);
        final AtomicLong prefetchDriftRetries = new AtomicLong(0);
        final AtomicLong lastCycleDurationMs = new AtomicLong(0);
    }

    private TenantSelfObservability tenantCounters(UUID tenantId) {
        if (tenantObservability.size() > 4096 && !tenantObservability.containsKey(tenantId)) {
            return new TenantSelfObservability();
        }
        return tenantObservability.computeIfAbsent(tenantId, k -> new TenantSelfObservability());
    }

    @Autowired
    public OperationalIntelligencePipelineService(
            TenantService tenants,
            OperationalIntelligencePipelineRepository pipelineRepo,
            AlertGenerationService alertGeneration,
            IncidentCorrelationService incidentCorrelation,
            IncidentRepository incidentRepo,
            RcaEngineService rcaEngine,
            HealthQueryService healthQueries,
            ReportRepository reportRepo,
            ReportingService reportingService,
            @Value("${platform.node-id:core-node-01}") String nodeId,
            @Value("${platform.operational-intelligence.scheduler.max-tenants-per-tick:20}") int maxTenantsPerTick,
            @Value("${platform.operational-intelligence.scheduler.max-policies-per-tenant:50}") int maxPoliciesPerTenant,
            @Value("${platform.operational-intelligence.scheduler.max-rca-per-tick:25}") int maxRcaPerTick,
            @Value("${platform.operational-intelligence.scheduler.lease-seconds:90}") long leaseSeconds,
            @Value("${platform.operational-intelligence.scheduler.telemetry-cooldown-seconds:10}") long telemetryCooldownSeconds
    ) {
        this(
                tenants, pipelineRepo, alertGeneration, incidentCorrelation, incidentRepo,
                rcaEngine, healthQueries, reportRepo, reportingService,
                nodeId, maxTenantsPerTick, maxPoliciesPerTenant, maxRcaPerTick,
                Duration.ofSeconds(Math.max(15L, leaseSeconds)),
                Duration.ofSeconds(Math.max(0L, telemetryCooldownSeconds)),
                Clock.systemUTC(),
                new ThreadPoolExecutor(
                        1,
                        1,
                        0L,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(MAX_DRAIN_EXECUTOR_QUEUE),
                        r -> {
                            Thread t = new Thread(r, "op-intel-telemetry-trigger");
                            t.setDaemon(true);
                            return t;
                        },
                        new ThreadPoolExecutor.DiscardPolicy()
                )
        );
    }

    OperationalIntelligencePipelineService(
            TenantService tenants,
            OperationalIntelligencePipelineRepository pipelineRepo,
            AlertGenerationService alertGeneration,
            IncidentCorrelationService incidentCorrelation,
            IncidentRepository incidentRepo,
            RcaEngineService rcaEngine,
            HealthQueryService healthQueries,
            ReportRepository reportRepo,
            ReportingService reportingService,
            String leaseOwner,
            int maxTenantsPerTick,
            int maxPoliciesPerTenant,
            int maxRcaPerTick,
            Duration leaseDuration,
            Duration telemetryCooldown,
            Clock clock,
            ExecutorService asyncExecutor
    ) {
        this.tenants = tenants;
        this.pipelineRepo = pipelineRepo;
        this.alertGeneration = alertGeneration;
        this.incidentCorrelation = incidentCorrelation;
        this.incidentRepo = incidentRepo;
        this.rcaEngine = rcaEngine;
        this.healthQueries = healthQueries;
        this.reportRepo = reportRepo;
        this.reportingService = reportingService;
        this.leaseOwner = (leaseOwner == null || leaseOwner.isBlank()) ? "core-node-01" : leaseOwner;
        this.maxTenantsPerTick = Math.max(1, maxTenantsPerTick);
        this.maxPoliciesPerTenant = Math.max(1, maxPoliciesPerTenant);
        this.maxRcaPerTick = Math.max(1, maxRcaPerTick);
        this.leaseDuration = leaseDuration;
        this.telemetryCooldown = telemetryCooldown;
        this.clock = clock;
        this.asyncExecutor = asyncExecutor;
    }

    /**
     * Coalesces telemetry arrival events by tenant without blocking ClickHouse ingestion.
     */
    @Override
    public void onTelemetryPersisted(UUID tenantId, Instant observedAt) {
        if (tenantId == null) {
            return;
        }
        Instant ts = observedAt == null ? Instant.now(clock) : observedAt;
        synchronized (pendingTelemetryTenants) {
            if (pendingTelemetryTenants.size() < MAX_PENDING_DIRTY_TENANTS
                    || pendingTelemetryTenants.containsKey(tenantId)) {
                pendingTelemetryTenants.merge(tenantId, ts, (a, b) -> a.isAfter(b) ? a : b);
            } else if (overflowTelemetryTenants.size() < MAX_OVERFLOW_TENANTS
                    || overflowTelemetryTenants.containsKey(tenantId)) {
                overflowTelemetryTenants.merge(tenantId, ts, (a, b) -> a.isAfter(b) ? a : b);
            } else {
                catchupRequested.incrementAndGet();
                long dropped = droppedOverflowEvents.incrementAndGet();
                if (dropped == 1 || dropped % 100 == 0) {
                    log.warn("Operational intelligence bounded telemetry buffer saturated droppedOverflowEvents={}", dropped);
                }
            }
        }
        if (asyncExecutor != null && asyncDrainScheduled.compareAndSet(false, true)) {
            try {
                asyncExecutor.submit(() -> {
                    try {
                        drainTelemetryTriggers();
                    } finally {
                        asyncDrainScheduled.set(false);
                    }
                });
            } catch (RuntimeException rejected) {
                asyncDrainScheduled.set(false);
            }
        }
    }

    public long getDroppedOverflowEvents() {
        return droppedOverflowEvents.get();
    }

    /**
     * Bounded scheduled tick executing telemetry-dirty tenants and active periodic tenants.
     */
    public List<PipelineCycleResult> runScheduledTick() {
        List<PipelineCycleResult> results = new ArrayList<>();
        results.addAll(drainTelemetryTriggers());

        Set<UUID> alreadyRun = new LinkedHashSet<>();
        for (PipelineCycleResult r : results) {
            alreadyRun.add(r.tenantId());
        }

        List<UUID> candidates = pipelineRepo.listCandidateTenants(maxTenantsPerTick);
        for (UUID tenantId : candidates) {
            if (results.size() >= maxTenantsPerTick) {
                break;
            }
            if (alreadyRun.contains(tenantId)) {
                continue;
            }
            PipelineCycleResult cycle = runTenantCycle(tenantId, false);
            if (cycle != null) {
                results.add(cycle);
            }
        }
        return results;
    }

    public synchronized List<PipelineCycleResult> drainTelemetryTriggers() {
        List<PipelineCycleResult> results = new ArrayList<>();
        Instant now = Instant.now(clock);
        int overflowRecorded = 0;
        for (Map.Entry<UUID, Instant> entry : overflowTelemetryTenants.entrySet()) {
            if (overflowRecorded >= maxTenantsPerTick) {
                break;
            }
            UUID tenantId = entry.getKey();
            if (overflowTelemetryTenants.containsKey(tenantId)) {
                try {
                    pipelineRepo.recordTelemetryArrival(tenantId, entry.getValue(), now);
                    overflowTelemetryTenants.remove(tenantId, entry.getValue());
                    overflowRecorded++;
                } catch (RuntimeException ex) {
                    log.warn("Overflow telemetry durable mark failed tenant={} failureClass={}",
                            tenantId, ex.getClass().getSimpleName());
                }
            }
        }
        // Saturation coalesces to a bounded active-tenant scan; no unbounded per-tenant queue.
        if (catchupRequested.get() != catchupAcknowledged) {
            if (catchupCursor == null) {
                catchupScanGeneration = catchupRequested.get();
            }
            try {
                List<UUID> page = pipelineRepo.listActiveTenantsAfter(catchupCursor, maxTenantsPerTick);
                for (UUID tenantId : page) {
                    pipelineRepo.recordTelemetryArrival(tenantId, now, now);
                    catchupCursor = tenantId; // advance only after durable acknowledgement
                }
                if (page.size() < maxTenantsPerTick) {
                    catchupCursor = null;
                    catchupAcknowledged = catchupScanGeneration;
                }
            } catch (RuntimeException failure) {
                // Retain cursor/generation and keep unrelated pending work eligible this tick.
                catchupDeferredCount.incrementAndGet();
                log.warn("Operational intelligence catch-up deferred failureClass={}",failure.getClass().getSimpleName());
            }
        }
        List<Map.Entry<UUID, Instant>> batch = new ArrayList<>();
        for (Map.Entry<UUID, Instant> entry : pendingTelemetryTenants.entrySet()) {
            if (batch.size() >= maxTenantsPerTick) {
                break;
            }
            UUID tenantId = entry.getKey();
            Instant lastTrigger = lastTelemetryRunByTenant.get(tenantId);
            if (lastTrigger != null && Duration.between(lastTrigger, now).compareTo(telemetryCooldown) < 0) {
                continue;
            }
            if (pendingTelemetryTenants.containsKey(tenantId)) {
                batch.add(entry);
            }
        }

        for (Map.Entry<UUID, Instant> entry : batch) {
            UUID tenantId = entry.getKey();
            try {
                pipelineRepo.recordTelemetryArrival(tenantId, entry.getValue(), now);
                pendingTelemetryTenants.remove(tenantId, entry.getValue());
                lastTelemetryRunByTenant.put(tenantId, now);
                PipelineCycleResult res = runTenantCycle(tenantId, true);
                if (res != null) {
                    results.add(res);
                }
            } catch (RuntimeException ex) {
                log.warn("Telemetry-triggered pipeline evaluation failed tenant={} failureClass={}",
                        tenantId, ex.getClass().getSimpleName());
            }
        }
        return results;
    }

    /**
     * Executes one lease-fenced operational intelligence cycle for a single tenant.
     * Returns {@code null} when an active lease is currently held by another execution.
     */
    public PipelineCycleResult runTenantCycle(UUID tenantId, boolean bypassPolicyCadence) {
        tenants.requireExists(tenantId);
        Instant now = Instant.now(clock);
        String leaseClaimId = leaseOwner + ":" + UuidV7.generate();
        if (!pipelineRepo.tryClaimTenantLease(tenantId, leaseClaimId, now, now.plus(leaseDuration))) {
            return null;
        }
        cyclesStarted.incrementAndGet();
        TenantSelfObservability tObs = tenantCounters(tenantId);
        tObs.cyclesStarted.incrementAndGet();
        long cycleStartNanos = System.nanoTime();

        try {
            if (defaultAvailabilityPolicies != null) {
                defaultAvailabilityPolicies.ensureDefaultPolicy(tenantId, "op-intel-bootstrap");
            }
            // Pre-read ClickHouse telemetry outside the PostgreSQL FOR UPDATE NOWAIT transaction (M5 & OI9-04).
            AlertGenerationService.PrefetchedTenantTelemetry prefetched = alertGeneration.prefetchTenantTelemetry(
                    tenantId, now, maxPoliciesPerTenant, !bypassPolicyCadence);
            com.platform.core.domain.incident.ServiceImpactService.PrefetchedServiceImpactEvidence prefetchedImpact =
                    rcaEngine.prefetchServiceImpact(tenantId, now);
            FencedMutationCounts counts = pipelineRepo.executeFencedCycle(tenantId, leaseClaimId,
                    () -> executeFencedMutations(tenantId, bypassPolicyCadence, now, prefetched, prefetchedImpact, null));
            if (!counts.deferredPolicyIds().isEmpty()) {
                prefetchDriftRetries.incrementAndGet();
                tObs.prefetchDriftRetries.incrementAndGet();
                Set<UUID> retryFilter = Set.copyOf(counts.deferredPolicyIds());
                // At most one bounded re-prefetch outside the lock for only deferred policies.
                AlertGenerationService.PrefetchedTenantTelemetry reprefetched = alertGeneration.prefetchTenantTelemetry(
                        tenantId, now, maxPoliciesPerTenant, !bypassPolicyCadence);
                FencedMutationCounts retryCounts = pipelineRepo.executeFencedCycle(tenantId, leaseClaimId,
                        () -> executeFencedMutations(tenantId, bypassPolicyCadence, now, reprefetched, prefetchedImpact, retryFilter));
                counts = new FencedMutationCounts(
                        counts.policiesEvaluated() + retryCounts.policiesEvaluated(),
                        counts.alertsTouched() + retryCounts.alertsTouched(),
                        counts.incidentsTouched() + retryCounts.incidentsTouched(),
                        counts.rcaEvaluated() + retryCounts.rcaEvaluated(),
                        retryCounts.deferredPolicyIds());
            }
            PipelineCycleResult result = finalizeCycleOutsideLock(tenantId, now, leaseClaimId, counts);
            long elapsedMs = Math.max(0L, Duration.ofNanos(System.nanoTime() - cycleStartNanos).toMillis());
            lastCycleDurationMs.set(elapsedMs);
            tObs.lastCycleDurationMs.set(elapsedMs);
            if ("PARTIAL".equals(result.status())) {
                cyclesPartial.incrementAndGet();
                tObs.cyclesPartial.incrementAndGet();
            } else {
                cyclesSucceeded.incrementAndGet();
                tObs.cyclesSucceeded.incrementAndGet();
            }
            return result;
        } catch (RuntimeException failure) {
            cyclesFailed.incrementAndGet();
            tObs.cyclesFailed.incrementAndGet();
            long elapsedMs = Math.max(0L, Duration.ofNanos(System.nanoTime() - cycleStartNanos).toMillis());
            lastCycleDurationMs.set(elapsedMs);
            tObs.lastCycleDurationMs.set(elapsedMs);
            // The fenced transaction has rolled back. Record failure separately, without
            // clearing a replacement claim or masking the original failure.
            try {
                pipelineRepo.completeCycle(tenantId, leaseClaimId, Instant.now(clock), "FAILED",
                        failure instanceof DomainException dex ? dex.getCode() : failure.getClass().getSimpleName(),
                        0, 0, 0, 0, 0);
            } catch (RuntimeException accountingFailure) {
                failure.addSuppressed(accountingFailure);
            }
            throw failure;
        }
    }

    private record FencedMutationCounts(
            int policiesEvaluated,
            int alertsTouched,
            int incidentsTouched,
            int rcaEvaluated,
            List<UUID> deferredPolicyIds
    ) {
    }

    private FencedMutationCounts executeFencedMutations(
            UUID tenantId,
            boolean bypassPolicyCadence,
            Instant now,
            AlertGenerationService.PrefetchedTenantTelemetry prefetched,
            com.platform.core.domain.incident.ServiceImpactService.PrefetchedServiceImpactEvidence prefetchedImpact,
            Set<UUID> policyFilter
    ) {
        // 1. Bounded policy evaluation -> alert_current + evidence_ref + alert_lifecycle_event
        TenantEvaluationSummary evalSummary;
        List<UUID> deferredPolicyIds = List.of();
        if (prefetched != null) {
            AlertGenerationService.PrefetchedEvaluationResult res = policyFilter == null
                    ? alertGeneration.evaluateTenantPoliciesWithPrefetched(
                            tenantId, now, "op-intel-scheduler", maxPoliciesPerTenant, !bypassPolicyCadence, prefetched)
                    : alertGeneration.evaluateTenantPoliciesWithPrefetched(
                            tenantId, now, "op-intel-scheduler", maxPoliciesPerTenant, !bypassPolicyCadence, prefetched, policyFilter);
            evalSummary = res.summary();
            deferredPolicyIds = res.deferredPolicyIds();
        } else {
            evalSummary = alertGeneration.evaluateTenantPolicies(
                    tenantId, now, "op-intel-scheduler", maxPoliciesPerTenant, !bypassPolicyCadence);
        }
        int policiesEvaluated = evalSummary.policiesEvaluated();
        int alertsTouched = evalSummary.alertsCreated() + evalSummary.alertsUpdated() + evalSummary.alertsResolved();

        // 2. Deterministic correlation -> deduplicated incidents
        List<Incident> correlated = incidentCorrelation.correlateOpenAlerts(tenantId, "op-intel-scheduler");
        int incidentsTouched = correlated.size();

        // 3. Deterministic RCA for newly correlated or open/inconclusive incidents (idempotent on evidence hash)
        int rcaEvaluated = 0;
        Set<UUID> rcaCandidateIncidents = new LinkedHashSet<>();
        for (Incident inc : correlated) {
            rcaCandidateIncidents.add(inc.incidentId());
        }
        for (Incident openInc : incidentRepo.listByTenant(tenantId, null, null, null, maxRcaPerTick, 0L)) {
            if (!"CLOSED".equals(openInc.state())
                    && ("PENDING".equals(openInc.rcaStatus()) || "INCONCLUSIVE".equals(openInc.rcaStatus()))) {
                rcaCandidateIncidents.add(openInc.incidentId());
            }
        }
        for (UUID incidentId : rcaCandidateIncidents) {
            if (rcaEvaluated >= maxRcaPerTick) {
                break;
            }
            if (prefetchedImpact != null) {
                rcaEngine.evaluateIncidentRca(tenantId, incidentId, "op-intel-scheduler", prefetchedImpact);
            } else {
                rcaEngine.evaluateIncidentRca(tenantId, incidentId, "op-intel-scheduler");
            }
            rcaEvaluated++;
        }

        return new FencedMutationCounts(policiesEvaluated, alertsTouched, incidentsTouched, rcaEvaluated, deferredPolicyIds);
    }

    private PipelineCycleResult finalizeCycleOutsideLock(
            UUID tenantId,
            Instant now,
            String leaseClaimId,
            FencedMutationCounts counts
    ) {
        boolean partial = false;
        String errorCode = null;
        String finalStatus = "SUCCEEDED";
        int reportsExecuted = 0;

        // 4. Verify live health summary quality & collector posture outside DB row lock
        HealthSummaryDto health = healthQueries.summary(tenantId, null, null, null, null, null);
        boolean healthPartial = !HealthQueryService.COVERAGE_FULL.equals(health.dataQuality().coverage());
        boolean deferredRemaining = counts.deferredPolicyIds() != null && !counts.deferredPolicyIds().isEmpty();
        partial = healthPartial || deferredRemaining;

        // 5. Execute due scheduled report obligations idempotently
        for (ReportObligation ob : reportRepo.listObligations(tenantId, PageResult.MAX_LIMIT, 0L)) {
            if (!"ACTIVE".equals(ob.state())) {
                continue;
            }
            Instant plannedBucket = computeCurrentPlannedBucket(ob, now);
            if (reportRepo.findRunByObligationAndPlannedAt(tenantId, ob.obligationId(), plannedBucket).isEmpty()) {
                var exec = reportingService.executeScheduledOccurrence(
                        tenantId, ob, plannedBucket, "op-intel-scheduler");
                if (exec.isPresent()) {
                    reportsExecuted++;
                }
            }
        }

        if (deferredRemaining) {
            finalStatus = "PARTIAL";
            errorCode = healthPartial
                    ? "PREFETCH_DEFERRED_POLICIES:" + health.dataQuality().reason()
                    : "PREFETCH_DEFERRED_POLICIES";
        } else if (healthPartial) {
            finalStatus = "PARTIAL";
            errorCode = health.dataQuality().reason();
        }
        Instant finishedAt = Instant.now(clock);
        int updatedRows = deferredRemaining
                ? pipelineRepo.completeCycle(
                        tenantId, leaseClaimId, finishedAt, finalStatus, errorCode,
                        counts.policiesEvaluated(), counts.alertsTouched(), counts.incidentsTouched(),
                        counts.rcaEvaluated(), reportsExecuted, false)
                : pipelineRepo.completeCycle(
                        tenantId, leaseClaimId, finishedAt, finalStatus, errorCode,
                        counts.policiesEvaluated(), counts.alertsTouched(), counts.incidentsTouched(),
                        counts.rcaEvaluated(), reportsExecuted);
        if (updatedRows == 0) {
            throw new DomainException("STALE_LEASE_LOST",
                    "Operational intelligence cycle lost lease before completion commit");
        }
        return new PipelineCycleResult(
                tenantId, finalStatus, counts.policiesEvaluated(), counts.alertsTouched(),
                counts.incidentsTouched(), counts.rcaEvaluated(), reportsExecuted, now);
    }

    public OperationalIntelligenceScheduleState getStatus(UUID tenantId) {
        tenants.requireExists(tenantId);
        return pipelineRepo.findByTenant(tenantId)
                .orElseGet(() -> OperationalIntelligenceScheduleState.idle(tenantId));
    }

    public int pendingTelemetryTenantCount() {
        return pendingTelemetryTenants.size();
    }

    /** OI6-03: strictly tenant-scoped telemetry trigger flag for tenant status endpoint. */
    public boolean isTenantTelemetryTriggerPending(UUID tenantId) {
        return tenantId != null
                && (pendingTelemetryTenants.containsKey(tenantId) || overflowTelemetryTenants.containsKey(tenantId));
    }

    /** OI6-03: strictly tenant-scoped pipeline self-observability counters (no cross-tenant leakage). */
    public Map<String, Long> getTenantSelfObservabilitySnapshot(UUID tenantId) {
        TenantSelfObservability obs = tenantId == null ? null : tenantObservability.get(tenantId);
        Map<String, Long> out = new java.util.LinkedHashMap<>();
        out.put("cyclesStarted", obs == null ? 0L : obs.cyclesStarted.get());
        out.put("cyclesSucceeded", obs == null ? 0L : obs.cyclesSucceeded.get());
        out.put("cyclesPartial", obs == null ? 0L : obs.cyclesPartial.get());
        out.put("cyclesFailed", obs == null ? 0L : obs.cyclesFailed.get());
        out.put("prefetchDriftRetries", obs == null ? 0L : obs.prefetchDriftRetries.get());
        out.put("overflowTelemetryTriggers", (tenantId != null && overflowTelemetryTenants.containsKey(tenantId)) ? 1L : 0L);
        out.put("lastCycleDurationMs", obs == null ? 0L : obs.lastCycleDurationMs.get());
        return Map.copyOf(out);
    }

    /** Internal/platform-operator-only process-global metrics; never expose on tenant-scoped status API. */
    public Map<String, Long> getSelfObservabilitySnapshot() {
        return Map.of(
                "cyclesStarted", cyclesStarted.get(),
                "cyclesSucceeded", cyclesSucceeded.get(),
                "cyclesPartial", cyclesPartial.get(),
                "cyclesFailed", cyclesFailed.get(),
                "catchupDeferredCount", catchupDeferredCount.get(),
                "prefetchDriftRetries", prefetchDriftRetries.get(),
                "droppedOverflowEvents", droppedOverflowEvents.get(),
                "overflowTelemetryTriggers", (long) overflowTelemetryTenants.size(),
                "lastCycleDurationMs", lastCycleDurationMs.get()
        );
    }

    static Instant computeCurrentPlannedBucket(ReportObligation ob, Instant now) {
        ZoneId zone;
        try {
            zone = ZoneId.of(ob.timezone() == null || ob.timezone().isBlank() ? "UTC" : ob.timezone());
        } catch (Exception ignored) {
            zone = ZoneId.of("UTC");
        }
        String rrule = ob.rrule() == null ? "" : ob.rrule().toUpperCase(Locale.ROOT);
        ZonedDateTime zdt = now.atZone(zone);
        if (rrule.contains("HOURLY")) {
            return zdt.truncatedTo(ChronoUnit.HOURS).toInstant();
        }
        if (rrule.contains("MINUTELY")) {
            return zdt.truncatedTo(ChronoUnit.MINUTES).toInstant();
        }
        if (rrule.contains("WEEKLY")) {
            return zdt.with(java.time.DayOfWeek.MONDAY).truncatedTo(ChronoUnit.DAYS).toInstant();
        }
        return zdt.truncatedTo(ChronoUnit.DAYS).toInstant();
    }

    public record PipelineCycleResult(
            UUID tenantId,
            String status,
            int policiesEvaluated,
            int alertsTouched,
            int incidentsTouched,
            int rcaEvaluated,
            int reportsExecuted,
            Instant completedAt
    ) {
    }
}
