package com.platform.core.domain.reporting;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.HealthQueryDtos.HealthDataQuality;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridItemDto;
import com.platform.core.api.dto.HealthQueryDtos.HealthGridPage;
import com.platform.core.api.dto.HealthQueryDtos.HealthSummaryDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import com.platform.core.domain.alert.AlertPolicy;
import com.platform.core.domain.health.HealthQueryService;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentEvent;
import com.platform.core.domain.incident.IncidentFlightRecorderBundle;
import com.platform.core.domain.incident.IncidentFlightRecorderService;
import com.platform.core.domain.incident.RcaFeedback;
import com.platform.core.domain.incident.RcaInvestigation;
import com.platform.core.domain.incident.RcaRevision;
import com.platform.core.domain.intelligence.OperationalValueAnalyticsService;
import com.platform.core.domain.intelligence.OperationalValueAnalyticsService.DurationDistribution;
import com.platform.core.domain.intelligence.OperationalValueAnalyticsService.ValueSnapshot;
import com.platform.core.domain.reporting.ReportRenderer.RenderedReport;
import com.platform.core.domain.reporting.ReportRenderer.ReportRow;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.AlertCurrentRepository;
import com.platform.core.persistence.AlertLifecycleEventRepository;
import com.platform.core.persistence.AlertPolicyRepository;
import com.platform.core.persistence.IncidentRepository;
import com.platform.core.persistence.RcaRepository;
import com.platform.core.persistence.ReportRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Operational reporting engine (Platform_17 §119.12, §9F).
 * Computes real operational health, alert/incident summaries, availability, monitoring coverage,
 * historical performance, RCA evidence, and response/resolution (MTTA/MTTR) strictly from observed
 * platform telemetry and persistence state — never fabricating coverage or savings numbers.
 */
@Service
public class ReportingService {

    public static final Set<String> VALID_FORMATS = Set.of("PDF", "CSV");
    public static final Set<String> VALID_TYPES = Set.of(
            "HEALTH_SUMMARY",
            "ALERT_INCIDENT_SUMMARY",
            "AVAILABILITY",
            "MONITORING_COVERAGE",
            "HISTORICAL_PERFORMANCE",
            "RCA_EVIDENCE",
            "RESPONSE_RESOLUTION",
            "OPERATIONAL_EXECUTIVE"
    );
    private static final Duration ARTIFACT_TTL = Duration.ofDays(7);
    public static final int MAX_REPORT_ROWS = 2000;
    private static final int MAX_FETCH_PAGES = 10;
    private static final int MAX_FETCH_RECORDS = 5000;

    private final TenantService tenants;
    private final ReportRepository reportRepo;
    private final HealthQueryService healthQueries;
    private final AlertCurrentRepository alertRepo;
    private final AlertLifecycleEventRepository alertEventRepo;
    private final AlertPolicyRepository policyRepo;
    private final IncidentRepository incidentRepo;
    private final RcaRepository rcaRepo;
    private final OperationalValueAnalyticsService valueAnalytics;
    private final IncidentFlightRecorderService flightRecorder;
    private final Clock clock;

    @Autowired
    public ReportingService(
            TenantService tenants,
            ReportRepository reportRepo,
            HealthQueryService healthQueries,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository alertEventRepo,
            AlertPolicyRepository policyRepo,
            IncidentRepository incidentRepo,
            RcaRepository rcaRepo,
            @Nullable OperationalValueAnalyticsService valueAnalytics,
            @Nullable IncidentFlightRecorderService flightRecorder
    ) {
        this(tenants, reportRepo, healthQueries, alertRepo, alertEventRepo,
                policyRepo, incidentRepo, rcaRepo, valueAnalytics, flightRecorder, Clock.systemUTC());
    }

    public ReportingService(
            TenantService tenants,
            ReportRepository reportRepo,
            HealthQueryService healthQueries,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository alertEventRepo,
            AlertPolicyRepository policyRepo,
            IncidentRepository incidentRepo,
            RcaRepository rcaRepo
    ) {
        this(tenants, reportRepo, healthQueries, alertRepo, alertEventRepo,
                policyRepo, incidentRepo, rcaRepo, new OperationalValueAnalyticsService(), null, Clock.systemUTC());
    }

    ReportingService(
            TenantService tenants,
            ReportRepository reportRepo,
            HealthQueryService healthQueries,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository alertEventRepo,
            AlertPolicyRepository policyRepo,
            IncidentRepository incidentRepo,
            RcaRepository rcaRepo,
            Clock clock
    ) {
        this(tenants, reportRepo, healthQueries, alertRepo, alertEventRepo,
                policyRepo, incidentRepo, rcaRepo, new OperationalValueAnalyticsService(), null, clock);
    }

    ReportingService(
            TenantService tenants,
            ReportRepository reportRepo,
            HealthQueryService healthQueries,
            AlertCurrentRepository alertRepo,
            AlertLifecycleEventRepository alertEventRepo,
            AlertPolicyRepository policyRepo,
            IncidentRepository incidentRepo,
            RcaRepository rcaRepo,
            @Nullable OperationalValueAnalyticsService valueAnalytics,
            @Nullable IncidentFlightRecorderService flightRecorder,
            Clock clock
    ) {
        this.tenants = tenants;
        this.reportRepo = reportRepo;
        this.healthQueries = healthQueries;
        this.alertRepo = alertRepo;
        this.alertEventRepo = alertEventRepo;
        this.policyRepo = policyRepo;
        this.incidentRepo = incidentRepo;
        this.rcaRepo = rcaRepo;
        this.valueAnalytics = valueAnalytics != null ? valueAnalytics : new OperationalValueAnalyticsService();
        this.flightRecorder = flightRecorder;
        this.clock = clock;
    }

    @Transactional("transactionManager")
    public ReportDefinition createDefinition(
            UUID tenantId,
            String name,
            String type,
            Map<String, Object> scope,
            Map<String, Object> periodSpec,
            String format,
            String brandingRef
    ) {
        tenants.requireExists(tenantId);
        if (name == null || name.isBlank() || name.trim().length() > 160) {
            throw new DomainException("VALIDATION_FAILED", "Report name must be 1..160 characters");
        }
        String normType = normalizeType(type);
        String normFormat = normalizeFormat(format);
        String normBrand = validateBranding(brandingRef);
        Instant now = Instant.now(clock);
        UUID defId = UuidV7.generate();
        Map<String, Object> safeScope = scope == null ? Map.of() : Map.copyOf(scope);
        Map<String, Object> safePeriod = periodSpec == null ? Map.of() : Map.copyOf(periodSpec);
        ReportDefinition def = new ReportDefinition(
                defId, tenantId, name.trim(), normType, safeScope, safePeriod,
                normFormat, normBrand, 1, 1L, now, now);
        Map<String, Object> snapshot = Map.of(
                "name", def.name(),
                "type", def.type(),
                "scope", safeScope,
                "periodSpec", safePeriod,
                "format", def.format()
        );
        reportRepo.insertDefinition(def, snapshot, sha256(snapshot.toString()));
        return def;
    }

    public List<ReportDefinition> listDefinitions(UUID tenantId, Integer limit, Integer page) {
        tenants.requireExists(tenantId);
        int normLimit = PageResult.normalizeLimit(limit);
        int normPage = PageResult.normalizePage(page == null ? 1 : page);
        return reportRepo.listDefinitions(tenantId, normLimit, PageResult.offset(normPage, normLimit));
    }

    public ReportDefinition getDefinition(UUID tenantId, UUID reportDefId) {
        tenants.requireExists(tenantId);
        return reportRepo.findDefinition(tenantId, reportDefId)
                .orElseThrow(() -> new DomainException("REPORT_NOT_FOUND", "Report definition not found"));
    }

    @Transactional("transactionManager")
    public ReportDefinition updateDefinition(
            UUID tenantId,
            UUID reportDefId,
            long expectedVersion,
            String name,
            Map<String, Object> scope,
            Map<String, Object> periodSpec,
            String format,
            String brandingRef
    ) {
        ReportDefinition existing = getDefinition(tenantId, reportDefId);
        if (existing.version() != expectedVersion) {
            throw new DomainException("STALE_VERSION", "Report definition version conflict");
        }
        String normFormat = format == null ? null : normalizeFormat(format);
        String normBrand = brandingRef == null ? null : validateBranding(brandingRef);
        int nextVerNo = existing.currentVersionNo() + 1;
        Instant now = Instant.now(clock);
        int rows = reportRepo.updateDefinitionWithVersionCheck(
                tenantId, reportDefId, blankToNull(name), scope, periodSpec,
                normFormat, normBrand, nextVerNo, expectedVersion, now);
        if (rows == 0) {
            throw new DomainException("STALE_VERSION", "Report definition modified concurrently");
        }
        ReportDefinition updated = getDefinition(tenantId, reportDefId);
        Map<String, Object> snapshot = Map.of(
                "name", updated.name(),
                "type", updated.type(),
                "scope", updated.scope(),
                "periodSpec", updated.periodSpec(),
                "format", updated.format()
        );
        reportRepo.insertDefinitionVersion(
                reportDefId, tenantId, nextVerNo, snapshot, sha256(snapshot.toString()), now);
        return updated;
    }

    @Transactional
    public ReportObligation createObligation(
            UUID tenantId,
            UUID reportDefId,
            String rrule,
            String timezone,
            List<String> recipients,
            String delivery,
            String actorId
    ) {
        getDefinition(tenantId, reportDefId);
        if (rrule == null || rrule.isBlank() || rrule.trim().length() > 256) {
            throw new DomainException("VALIDATION_FAILED", "rrule is required (<=256 chars)");
        }
        Instant now = Instant.now(clock);
        ReportObligation ob = new ReportObligation(
                UuidV7.generate(), tenantId, reportDefId, rrule.trim(),
                (timezone == null || timezone.isBlank()) ? "UTC" : timezone.trim(),
                recipients == null ? List.of() : List.copyOf(recipients),
                (delivery == null || delivery.isBlank()) ? "ARTIFACT_ONLY" : delivery.trim().toUpperCase(Locale.ROOT),
                "ACTIVE", actorId == null ? "system" : actorId, 1L, now, now);
        reportRepo.insertObligation(ob);
        return ob;
    }

    public List<ReportObligation> listObligations(UUID tenantId, Integer limit, Integer page) {
        tenants.requireExists(tenantId);
        int normLimit = PageResult.normalizeLimit(limit);
        int normPage = PageResult.normalizePage(page == null ? 1 : page);
        return reportRepo.listObligations(tenantId, normLimit, PageResult.offset(normPage, normLimit));
    }

    @Transactional
    public ReportObligation updateObligation(
            UUID tenantId, UUID obligationId, long expectedVersion,
            String rrule, String timezone, List<String> recipients, String delivery
    ) {
        tenants.requireExists(tenantId);
        ReportObligation existing = reportRepo.findObligation(tenantId, obligationId)
                .orElseThrow(() -> new DomainException("OBLIGATION_NOT_FOUND", "Report obligation not found"));
        if (existing.version() != expectedVersion) {
            throw new DomainException("STALE_VERSION", "Report obligation version conflict");
        }
        int rows = reportRepo.updateObligation(
                tenantId, obligationId, blankToNull(rrule), blankToNull(timezone),
                recipients, blankToNull(delivery), null, expectedVersion, Instant.now(clock));
        if (rows == 0) {
            throw new DomainException("STALE_VERSION", "Report obligation modified concurrently");
        }
        return reportRepo.findObligation(tenantId, obligationId).orElseThrow();
    }

    @Transactional
    public ReportObligation transitionObligation(
            UUID tenantId, UUID obligationId, long expectedVersion, String targetState
    ) {
        tenants.requireExists(tenantId);
        ReportObligation existing = reportRepo.findObligation(tenantId, obligationId)
                .orElseThrow(() -> new DomainException("OBLIGATION_NOT_FOUND", "Report obligation not found"));
        if (existing.version() != expectedVersion) {
            throw new DomainException("STALE_VERSION", "Report obligation version conflict");
        }
        if ("CANCELLED".equals(existing.state())) {
            throw new DomainException("INVALID_TRANSITION", "Cancelled obligation cannot transition");
        }
        int rows = reportRepo.updateObligation(
                tenantId, obligationId, null, null, null, null, targetState, expectedVersion, Instant.now(clock));
        if (rows == 0) {
            throw new DomainException("STALE_VERSION", "Report obligation modified concurrently");
        }
        return reportRepo.findObligation(tenantId, obligationId).orElseThrow();
    }

    @Transactional
    public ReportRunExecution executeRun(
            UUID tenantId,
            UUID definitionId,
            Integer requestedVersion,
            Instant from,
            Instant to,
            String siteId,
            String groupId,
            String domain,
            String actorId
    ) {
        ReportDefinition def = getDefinition(tenantId, definitionId);
        int verNo = requestedVersion == null ? def.currentVersionNo() : requestedVersion;
        if (verNo < 1 || verNo > def.currentVersionNo()) {
            throw new DomainException("VERSION_NOT_FOUND", "Report definition version not found");
        }
        Instant now = Instant.now(clock);
        Instant effectiveTo = to == null ? now : to;
        Instant effectiveFrom = from == null ? effectiveTo.minus(Duration.ofDays(7)) : from;
        if (!effectiveTo.isAfter(effectiveFrom)) {
            throw new DomainException("VALIDATION_FAILED", "Report period 'to' must be after 'from'");
        }
        if (Duration.between(effectiveFrom, effectiveTo).compareTo(Duration.ofDays(90)) > 0) {
            throw new DomainException("QUERY_LIMITED", "Report window exceeds 90-day maximum bound");
        }

        String effSite = siteId != null ? siteId : stringScope(def.scope(), "siteId");
        String effGroup = groupId != null ? groupId : stringScope(def.scope(), "groupId");
        String effDomain = domain != null ? domain : stringScope(def.scope(), "domain");

        ComputedReportData data = buildReportData(
                tenantId, def.type(), effSite, effGroup, effDomain, effectiveFrom, effectiveTo, now);

        return persistRenderedRun(def, verNo, null, null, actorId, data, now);
    }

    /**
     * Executes a scheduled {@link ReportObligation} occurrence idempotently.
     * Duplicate ticks for the same {@code (tenantId, obligationId, plannedAt)} return the existing run.
     */
    @Transactional
    public Optional<ReportRunExecution> executeScheduledOccurrence(
            UUID tenantId,
            ReportObligation obligation,
            Instant plannedAt,
            String actorId
    ) {
        tenants.requireExists(tenantId);
        if (!"ACTIVE".equals(obligation.state())) {
            return Optional.empty();
        }
        Optional<ReportRun> existing = reportRepo.findRunByObligationAndPlannedAt(
                tenantId, obligation.obligationId(), plannedAt);
        if (existing.isPresent()) {
            ReportArtifact art = reportRepo.findArtifactByRun(tenantId, existing.get().runId()).orElse(null);
            return Optional.of(new ReportRunExecution(existing.get(), art));
        }
        ReportDefinition def = getDefinition(tenantId, obligation.reportDefId());
        Instant effectiveTo = plannedAt;
        Instant effectiveFrom = effectiveTo.minus(Duration.ofHours(24));
        String effSite = stringScope(def.scope(), "siteId");
        String effGroup = stringScope(def.scope(), "groupId");
        String effDomain = stringScope(def.scope(), "domain");
        Instant now = Instant.now(clock);
        ComputedReportData data = buildReportData(
                tenantId, def.type(), effSite, effGroup, effDomain, effectiveFrom, effectiveTo, now);
        try {
            return Optional.of(persistRenderedRun(
                    def, def.currentVersionNo(), obligation.obligationId(), plannedAt, actorId, data, now));
        } catch (DuplicateKeyException concurrent) {
            Optional<ReportRun> winner = reportRepo.findRunByObligationAndPlannedAt(
                    tenantId, obligation.obligationId(), plannedAt);
            return winner.map(r -> new ReportRunExecution(
                    r, reportRepo.findArtifactByRun(tenantId, r.runId()).orElse(null)));
        }
    }

    private ReportRunExecution persistRenderedRun(
            ReportDefinition def,
            int verNo,
            UUID obligationId,
            Instant plannedAt,
            String actorId,
            ComputedReportData data,
            Instant now
    ) {
        UUID tenantId = def.tenantId();
        RenderedReport rendered;
        try {
            rendered = ReportRenderer.render(
                    def.format(),
                    def.name(),
                    def.type(),
                    tenantId.toString(),
                    def.brandingRef(),
                    now.toString(),
                    data.qualityBanner(),
                    data.rows()
            );
        } catch (RuntimeException ex) {
            throw new DomainException("RENDER_FAILED", "Unable to render report artifact: " + ex.getMessage());
        }

        UUID runId = UuidV7.generate();
        String finalState = data.partialData() ? "PARTIAL" : "SUCCEEDED";
        ReportRun run = new ReportRun(
                runId, tenantId, def.reportDefId(), verNo, obligationId, plannedAt,
                actorId == null ? "system" : actorId,
                finalState, data.qualityMetadata(),
                data.partialData() ? "PARTIAL_EVIDENCE_COVERAGE" : null,
                null, 1L, now, now);
        if (obligationId != null && plannedAt != null) {
            if (!reportRepo.insertRunIfAbsent(run)) {
                ReportRun winner = reportRepo.findRunByObligationAndPlannedAt(tenantId, obligationId, plannedAt)
                        .orElse(run);
                ReportArtifact winnerArt = reportRepo.findArtifactByRun(tenantId, winner.runId()).orElse(null);
                return new ReportRunExecution(winner, winnerArt);
            }
        } else {
            reportRepo.insertRun(run);
        }

        UUID artifactId = UuidV7.generate();
        String ext = "CSV".equals(def.format()) ? "csv" : "pdf";
        ReportArtifact artifact = new ReportArtifact(
                artifactId, tenantId, runId, def.format(), rendered.sha256(),
                rendered.payload().length,
                "db://report_artifact/" + artifactId + "." + ext,
                rendered.payload(), def.brandingRef(), "AVAILABLE",
                now.plus(ARTIFACT_TTL), now);
        reportRepo.insertArtifact(artifact);

        return new ReportRunExecution(run, artifact);
    }

    public List<ReportRun> listRuns(
            UUID tenantId, UUID definitionId, UUID obligationId, String state,
            Instant from, Instant to, Integer limit, Integer page
    ) {
        tenants.requireExists(tenantId);
        int normLimit = PageResult.normalizeLimit(limit);
        int normPage = PageResult.normalizePage(page == null ? 1 : page);
        return reportRepo.listRuns(
                tenantId, definitionId, obligationId, blankToNull(state),
                from, to, normLimit, PageResult.offset(normPage, normLimit));
    }

    public ReportRunExecution getRun(UUID tenantId, UUID runId) {
        tenants.requireExists(tenantId);
        ReportRun run = reportRepo.findRun(tenantId, runId)
                .orElseThrow(() -> new DomainException("REPORT_NOT_FOUND", "Report run not found"));
        ReportArtifact artifact = reportRepo.findArtifactByRun(tenantId, runId).orElse(null);
        return new ReportRunExecution(run, artifact);
    }

    @Transactional
    public ReportRun cancelRun(UUID tenantId, UUID runId, long expectedVersion, String reason) {
        tenants.requireExists(tenantId);
        ReportRun existing = reportRepo.findRun(tenantId, runId)
                .orElseThrow(() -> new DomainException("REPORT_NOT_FOUND", "Report run not found"));
        if (existing.version() != expectedVersion) {
            throw new DomainException("STALE_VERSION", "Report run version conflict");
        }
        if ("SUCCEEDED".equals(existing.state()) || "PARTIAL".equals(existing.state())
                || "FAILED".equals(existing.state()) || "CANCELLED".equals(existing.state())
                || "EXPIRED".equals(existing.state())) {
            throw new DomainException("INVALID_TRANSITION", "Cannot cancel report run in terminal state " + existing.state());
        }
        int rows = reportRepo.updateRunStateWithVersionCheck(
                tenantId, runId, "CANCELLED", existing.quality(), "CANCELLED_BY_OPERATOR",
                expectedVersion, Instant.now(clock));
        if (rows == 0) {
            throw new DomainException("STALE_VERSION", "Report run modified concurrently");
        }
        return reportRepo.findRun(tenantId, runId).orElseThrow();
    }

    public ReportArtifact downloadArtifact(UUID tenantId, UUID runId) {
        tenants.requireExists(tenantId);
        reportRepo.findRun(tenantId, runId)
                .orElseThrow(() -> new DomainException("REPORT_NOT_FOUND", "Report run not found"));
        ReportArtifact artifact = reportRepo.findArtifactByRun(tenantId, runId)
                .orElseThrow(() -> new DomainException("REPORT_NOT_FOUND", "Report artifact not found"));
        Instant now = Instant.now(clock);
        if ("EXPIRED".equals(artifact.state()) || "REVOKED".equals(artifact.state())
                || artifact.expiresAt().isBefore(now)) {
            throw new DomainException("ARTIFACT_EXPIRED", "Report artifact has expired or been revoked");
        }
        return artifact;
    }

    @Transactional
    public ReportArtifact revokeArtifact(UUID tenantId, UUID runId) {
        tenants.requireExists(tenantId);
        reportRepo.findRun(tenantId, runId)
                .orElseThrow(() -> new DomainException("REPORT_NOT_FOUND", "Report run not found"));
        reportRepo.findArtifactByRun(tenantId, runId)
                .orElseThrow(() -> new DomainException("REPORT_NOT_FOUND", "Report artifact not found"));
        reportRepo.updateArtifactState(tenantId, runId, "REVOKED");
        return reportRepo.findArtifactByRun(tenantId, runId).orElseThrow();
    }

    private ComputedReportData buildReportData(
            UUID tenantId,
            String type,
            String siteId,
            String groupId,
            String domain,
            Instant from,
            Instant to,
            Instant now
    ) {
        List<ReportRow> rows = new ArrayList<>();
        boolean partial = false;
        Map<String, Object> quality = new LinkedHashMap<>();
        quality.put("reportType", type);
        quality.put("periodFrom", from.toString());
        quality.put("periodTo", to.toString());
        quality.put("evaluatedAt", now.toString());

        boolean includeAll = "OPERATIONAL_EXECUTIVE".equals(type);
        boolean hasScopeFilter = siteId != null || groupId != null || domain != null;
        boolean dataTruncated = false;

        HealthSummaryDto healthSummary = null;
        List<HealthGridItemDto> healthGridItems = List.of();
        HealthDataQuality gridDataQuality = null;
        java.util.Set<UUID> scopedEntityIds = null;

        boolean needHealthSummary = includeAll || "HEALTH_SUMMARY".equals(type)
                || "AVAILABILITY".equals(type) || "MONITORING_COVERAGE".equals(type);
        if (needHealthSummary) {
            healthSummary = healthQueries.summary(tenantId, siteId, groupId, null, null, null);
            String cov = healthSummary.dataQuality().coverage();
            if (!HealthQueryService.COVERAGE_FULL.equals(cov)) {
                partial = true;
            }
            quality.put("healthCoverage", cov);
            quality.put("healthQualityReason", healthSummary.dataQuality().reason());
            quality.put("healthFreshness", healthSummary.dataQuality().freshness());
        }

        if (needHealthSummary || hasScopeFilter) {
            List<HealthGridItemDto> collectedGrid = new ArrayList<>();
            String cursor = null;
            for (int pageNo = 0; pageNo < MAX_FETCH_PAGES; pageNo++) {
                HealthGridPage gridPage = healthQueries.grid(
                        tenantId, siteId, groupId, null, null, domain, cursor, PageResult.MAX_LIMIT, null);
                if (gridPage != null && gridPage.items() != null) {
                    collectedGrid.addAll(gridPage.items());
                    gridDataQuality = gridPage.dataQuality();
                    if (gridPage.truncated() && gridPage.nextCursor() == null) {
                        dataTruncated = true;
                        partial = true;
                    }
                }
                if (gridPage == null || gridPage.nextCursor() == null) {
                    break;
                }
                if (pageNo == MAX_FETCH_PAGES - 1) {
                    dataTruncated = true;
                    partial = true;
                }
                cursor = gridPage.nextCursor();
            }
            healthGridItems = List.copyOf(collectedGrid);
            if (hasScopeFilter) {
                java.util.Set<UUID> ids = new java.util.HashSet<>();
                for (HealthGridItemDto item : healthGridItems) {
                    try {
                        ids.add(UUID.fromString(item.id()));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                scopedEntityIds = java.util.Set.copyOf(ids);
            }
        }
        String gridCoverage = gridDataQuality != null ? gridDataQuality.coverage()
                : (healthSummary != null ? healthSummary.dataQuality().coverage() : "UNKNOWN");

        if (includeAll || "HEALTH_SUMMARY".equals(type)) {
            String summaryState = healthSummary.semanticState();
            Map<String, Long> summaryCounts = healthSummary.countsByState();
            String summaryScope = healthSummary.scopeId();
            String summaryCoverage = healthSummary.dataQuality().coverage();
            String summaryReason = healthSummary.dataQuality().reason();
            if (domain != null && !domain.isBlank()) {
                Map<String, Long> domainCounts = new LinkedHashMap<>();
                String worstDomainState = "NO_DATA";
                int worstRank = -1;
                for (HealthGridItemDto item : healthGridItems) {
                    String st = item.semanticState() == null ? "UNKNOWN" : item.semanticState();
                    domainCounts.merge(st, 1L, Long::sum);
                    int r = semanticStateRank(st);
                    if (r > worstRank) {
                        worstRank = r;
                        worstDomainState = st;
                    }
                }
                summaryState = worstDomainState;
                summaryCounts = domainCounts;
                summaryScope = healthSummary.scopeId() + ":domain=" + domain.trim();
                summaryCoverage = dataTruncated ? "PARTIAL" : gridCoverage;
                summaryReason = dataTruncated ? "BOUNDED_DOMAIN_GRID_CAP" : "DOMAIN_SCOPED_FROM_GRID";
            }
            rows.add(new ReportRow("HEALTH", "Scope Semantic State", summaryScope,
                    summaryState, summaryState, summaryCoverage, summaryReason));
            for (Map.Entry<String, Long> e : summaryCounts.entrySet()) {
                rows.add(new ReportRow("HEALTH", "State Count: " + e.getKey(), summaryScope,
                        String.valueOf(e.getValue()), e.getKey(), summaryCoverage, ""));
            }
            for (HealthGridItemDto item : healthGridItems) {
                rows.add(new ReportRow("HEALTH_ENTITY", item.name(), item.id(),
                        "alerts=" + valueOrUnevidenced(item.openAlerts()) + ",incidents=" + valueOrUnevidenced(item.openIncidents()),
                        item.semanticState(),
                        "collector=" + item.collectorHealth() + ",freshness=" + item.freshness(), ""));
            }
        }

        if (includeAll || "MONITORING_COVERAGE".equals(type)) {
            Map<String, Integer> collectorCounts = new LinkedHashMap<>();
            Map<String, Integer> freshnessCounts = new LinkedHashMap<>();
            for (HealthGridItemDto item : healthGridItems) {
                collectorCounts.merge(item.collectorHealth(), 1, Integer::sum);
                freshnessCounts.merge(item.freshness(), 1, Integer::sum);
            }
            for (Map.Entry<String, Integer> c : collectorCounts.entrySet()) {
                rows.add(new ReportRow("COVERAGE", "Collector Health: " + c.getKey(), tenantId.toString(),
                        String.valueOf(c.getValue()), c.getKey(), gridCoverage, ""));
            }
            for (Map.Entry<String, Integer> f : freshnessCounts.entrySet()) {
                rows.add(new ReportRow("COVERAGE", "Telemetry Freshness: " + f.getKey(), tenantId.toString(),
                        String.valueOf(f.getValue()), f.getKey(), gridCoverage, ""));
            }
            List<AlertPolicy> activePolicies = new ArrayList<>();
            for (int pageNo = 0; pageNo < MAX_FETCH_PAGES; pageNo++) {
                List<AlertPolicy> slice = policyRepo.listPolicies(
                        tenantId, "ACTIVE", PageResult.MAX_LIMIT, (long) pageNo * PageResult.MAX_LIMIT);
                activePolicies.addAll(slice);
                if (slice.size() < PageResult.MAX_LIMIT) {
                    break;
                }
                if (pageNo == MAX_FETCH_PAGES - 1) {
                    dataTruncated = true;
                    partial = true;
                }
            }
            long evalStates = policyRepo.countEvaluatedStates(tenantId);
            rows.add(new ReportRow("COVERAGE", "Active Alert Policies", tenantId.toString(),
                    String.valueOf(activePolicies.size()), activePolicies.isEmpty() ? "NONE" : "ACTIVE",
                    "eval_states=" + evalStates, dataTruncated ? "truncated_at_cap=true" : ""));
            quality.put("activePolicyCount", activePolicies.size());
            quality.put("evaluatedStateCount", evalStates);
        }

        if (includeAll || "AVAILABILITY".equals(type)) {
            int total = healthGridItems.size();
            int unevaluated = 0;
            int available = 0;
            int degraded = 0;
            int unavailable = 0;
            for (HealthGridItemDto item : healthGridItems) {
                String st = item.semanticState();
                if (HealthQueryService.SEMANTIC_NO_DATA.equals(st) || HealthQueryService.SEMANTIC_UNKNOWN.equals(st)
                        || HealthQueryService.SEMANTIC_STALE.equals(st) || HealthQueryService.SEMANTIC_MONITORING_DEGRADED.equals(st)) {
                    unevaluated++;
                } else if (HealthQueryService.SEMANTIC_DOWN.equals(st)) {
                    unavailable++;
                } else if (HealthQueryService.SEMANTIC_DEGRADED.equals(st)
                        || HealthQueryService.SEMANTIC_SLA_DEGRADED.equals(st)
                        || HealthQueryService.SEMANTIC_REDUNDANCY_LOST.equals(st)) {
                    degraded++;
                } else {
                    available++;
                }
            }
            int measured = total - unevaluated;
            String availPct = measured == 0
                    ? "UNEVALUATED"
                    : String.format(Locale.ROOT, "%.2f%%", (available * 100.0) / measured);
            boolean requestedHistoricalWindow = from != null || to != null;
            if (measured == 0 || unevaluated > 0 || requestedHistoricalWindow) {
                partial = true;
            }
            String modeNote = requestedHistoricalWindow ? ",evidence_mode=CURRENT_SNAPSHOT_ONLY" : "";
            rows.add(new ReportRow("AVAILABILITY", "Evaluated Entity Availability", tenantId.toString(),
                    availPct, measured == 0 ? "UNEVALUATED" : "MEASURED",
                    "measured=" + measured + "/" + total + ",unevaluated=" + unevaluated,
                    "available=" + available + ",degraded=" + degraded + ",down=" + unavailable + modeNote));
            quality.put("availabilityMeasuredEntities", measured);
            quality.put("availabilityUnevaluatedEntities", unevaluated);
            quality.put("availabilityEvidenceMode",
                    requestedHistoricalWindow ? "CURRENT_SNAPSHOT_ONLY" : "CURRENT_SNAPSHOT");
        }

        List<AlertCurrent> allAlerts = List.of();
        List<Incident> allIncidents = List.of();
        boolean needAlertOrIncident = includeAll || "ALERT_INCIDENT_SUMMARY".equals(type)
                || "HISTORICAL_PERFORMANCE".equals(type) || "RESPONSE_RESOLUTION".equals(type)
                || "RCA_EVIDENCE".equals(type);
        if (needAlertOrIncident) {
            List<AlertCurrent> fetchedAlerts = new ArrayList<>();
            for (int pageNo = 0; pageNo < MAX_FETCH_PAGES; pageNo++) {
                List<AlertCurrent> slice = alertRepo.listFiltered(
                        tenantId, null, null, null, null, null, null, null,
                        PageResult.MAX_LIMIT, (long) pageNo * PageResult.MAX_LIMIT);
                fetchedAlerts.addAll(slice);
                if (slice.size() < PageResult.MAX_LIMIT) {
                    break;
                }
                if (pageNo == MAX_FETCH_PAGES - 1) {
                    dataTruncated = true;
                    partial = true;
                }
            }
            List<Incident> fetchedIncidents = new ArrayList<>();
            for (int pageNo = 0; pageNo < MAX_FETCH_PAGES; pageNo++) {
                List<Incident> slice = incidentRepo.listByTenant(
                        tenantId, null, null, null, PageResult.MAX_LIMIT, (long) pageNo * PageResult.MAX_LIMIT);
                fetchedIncidents.addAll(slice);
                if (slice.size() < PageResult.MAX_LIMIT) {
                    break;
                }
                if (pageNo == MAX_FETCH_PAGES - 1) {
                    dataTruncated = true;
                    partial = true;
                }
            }

            // Enforce requested scope (site/group/domain) and requested period [from, to]
            final java.util.Set<UUID> scopeEntities = scopedEntityIds;
            allAlerts = fetchedAlerts.stream()
                    .filter(a -> scopeEntities == null || scopeEntities.contains(a.entityId()))
                    .filter(a -> !a.lastEvaluatedAt().isBefore(from) && !a.firstFiredAt().isAfter(to))
                    .toList();

            java.util.Set<UUID> incidentsTouchedByScopedAlerts = new java.util.HashSet<>();
            for (AlertCurrent a : fetchedAlerts) {
                if (a.incidentId() != null && (scopeEntities == null || scopeEntities.contains(a.entityId()))) {
                    incidentsTouchedByScopedAlerts.add(a.incidentId());
                }
            }
            allIncidents = fetchedIncidents.stream()
                    .filter(inc -> !inc.openedAt().isBefore(from) && !inc.openedAt().isAfter(to))
                    .filter(inc -> scopeEntities == null || incidentMatchesScope(inc, scopeEntities, incidentsTouchedByScopedAlerts))
                    .toList();
        }

        if (includeAll || "ALERT_INCIDENT_SUMMARY".equals(type)) {
            Map<String, Integer> bySev = new LinkedHashMap<>();
            Map<String, Integer> byLifecycle = new LinkedHashMap<>();
            for (AlertCurrent a : allAlerts) {
                bySev.merge(a.severity(), 1, Integer::sum);
                byLifecycle.merge(a.lifecycleState(), 1, Integer::sum);
            }
            String sourceLabel = dataTruncated ? "BOUNDED_PARTIAL_CAP" : "AUTHORITATIVE_STORE";
            rows.add(new ReportRow("ALERTS", "Scoped Alerts in Window", tenantId.toString(),
                    String.valueOf(allAlerts.size()), "CURRENT", sourceLabel,
                    dataTruncated ? "truncated_at_cap=true" : ""));
            for (Map.Entry<String, Integer> e : bySev.entrySet()) {
                rows.add(new ReportRow("ALERTS", "Severity " + e.getKey(), tenantId.toString(),
                        String.valueOf(e.getValue()), e.getKey(), sourceLabel, ""));
            }
            for (Map.Entry<String, Integer> e : byLifecycle.entrySet()) {
                rows.add(new ReportRow("ALERTS", "Lifecycle " + e.getKey(), tenantId.toString(),
                        String.valueOf(e.getValue()), e.getKey(), sourceLabel, ""));
            }

            Map<String, Integer> incByState = new LinkedHashMap<>();
            Map<String, Integer> incByPrio = new LinkedHashMap<>();
            for (Incident inc : allIncidents) {
                incByState.merge(inc.state(), 1, Integer::sum);
                incByPrio.merge(inc.priority(), 1, Integer::sum);
            }
            rows.add(new ReportRow("INCIDENTS", "Scoped Incidents in Window", tenantId.toString(),
                    String.valueOf(allIncidents.size()), "CURRENT", sourceLabel,
                    dataTruncated ? "truncated_at_cap=true" : ""));
            for (Map.Entry<String, Integer> e : incByState.entrySet()) {
                rows.add(new ReportRow("INCIDENTS", "State " + e.getKey(), tenantId.toString(),
                        String.valueOf(e.getValue()), e.getKey(), sourceLabel, ""));
            }
            for (Map.Entry<String, Integer> e : incByPrio.entrySet()) {
                rows.add(new ReportRow("INCIDENTS", "Priority " + e.getKey(), tenantId.toString(),
                        String.valueOf(e.getValue()), e.getKey(), sourceLabel, ""));
            }
        }

        if (includeAll || "HISTORICAL_PERFORMANCE".equals(type)) {
            int alertsInWindow = 0;
            int totalOccurrences = 0;
            int flappingAlerts = 0;
            for (AlertCurrent a : allAlerts) {
                if (!a.firstFiredAt().isBefore(from) && !a.firstFiredAt().isAfter(to)) {
                    alertsInWindow++;
                    totalOccurrences += Math.max(1, a.occurrenceCount());
                    if (a.overlayFlags() != null && a.overlayFlags().contains("FLAPPING")) {
                        flappingAlerts++;
                    }
                }
            }
            int incidentsInWindow = (int) allIncidents.stream()
                    .filter(i -> !i.openedAt().isBefore(from) && !i.openedAt().isAfter(to))
                    .count();
            rows.add(new ReportRow("HISTORY", "Alerts Fired in Window", from + ".." + to,
                    String.valueOf(alertsInWindow), "OBSERVED", "occurrences=" + totalOccurrences,
                    "flapping=" + flappingAlerts));
            rows.add(new ReportRow("HISTORY", "Incidents Opened in Window", from + ".." + to,
                    String.valueOf(incidentsInWindow), "OBSERVED",
                    dataTruncated ? "BOUNDED_PARTIAL_CAP" : "AUTHORITATIVE_STORE", ""));
        }

        if (includeAll || "RCA_EVIDENCE".equals(type)) {
            java.util.Set<UUID> scopedIncidentIds = new java.util.HashSet<>();
            for (Incident inc : allIncidents) {
                scopedIncidentIds.add(inc.incidentId());
            }
            List<RcaInvestigation> fetchedInvestigations = rcaRepo.listInvestigations(tenantId, MAX_FETCH_RECORDS);
            if (fetchedInvestigations.size() >= MAX_FETCH_RECORDS) {
                dataTruncated = true;
                partial = true;
            }
            List<RcaInvestigation> investigations = fetchedInvestigations.stream()
                    .filter(inv -> scopedIncidentIds.contains(inv.incidentId())
                            && (inv.createdAt() == null || !inv.createdAt().isAfter(to)))
                    .toList();
            int concluded = 0;
            int inconclusive = 0;
            for (RcaInvestigation inv : investigations) {
                List<RcaRevision> revs = rcaRepo.listRevisions(tenantId, inv.rcaId());
                RcaRevision asOfRev = revs.stream()
                        .filter(r -> r.createdAt() == null || !r.createdAt().isAfter(to))
                        .findFirst()
                        .orElse(null);
                if (asOfRev == null) {
                    continue;
                }
                if ("CONCLUDED".equals(asOfRev.outcome())) {
                    concluded++;
                } else {
                    inconclusive++;
                }
                String causeSummary = asOfRev.likelyCause() != null && asOfRev.likelyCause().get("entityId") != null
                        ? String.valueOf(asOfRev.likelyCause().get("entityId"))
                        : "NONE";
                rows.add(new ReportRow("RCA", "Incident " + inv.incidentId(), inv.rcaId().toString(),
                        "rev=" + asOfRev.revisionNo() + ",cause=" + causeSummary,
                        asOfRev.outcome(), "confidence=" + asOfRev.confidence(),
                        "supporting=" + asOfRev.supportingRefs().size()
                                + ",contradicting=" + asOfRev.contradictingRefs().size()
                                + ",missing=" + asOfRev.missingRefs().size()));
            }
            rows.add(new ReportRow("RCA_SUMMARY", "RCA Investigations", tenantId.toString(),
                    String.valueOf(investigations.size()), "OBSERVED",
                    "concluded=" + concluded + ",inconclusive=" + inconclusive,
                    dataTruncated ? "truncated_at_cap=true" : ""));
            if (flightRecorder != null && !allIncidents.isEmpty()) {
                int frLimit = Math.min(10, allIncidents.size());
                if (allIncidents.size() > frLimit) {
                    dataTruncated = true;
                    partial = true;
                }
                for (int idx = 0; idx < frLimit; idx++) {
                    Incident inc = allIncidents.get(idx);
                    IncidentFlightRecorderBundle bundle = flightRecorder.captureIncidentWindow(
                            tenantId, inc.incidentId(), "REPORT", "reporting-service");
                    rows.add(new ReportRow("FLIGHT_RECORDER", "Incident Dossier " + inc.incidentId(),
                            bundle.evidenceWindowId().toString(),
                            "completeness=" + bundle.completenessScore() + "%",
                            bundle.state(),
                            "events=" + bundle.timeline().size() + ",changes=" + bundle.changeFacts().size(),
                            bundle.missingSources().isEmpty() ? "NONE" : String.join("|", bundle.missingSources())));
                }
                quality.put("flightRecorderIncidentCount", frLimit);
                quality.put("flightRecorderTruncated", allIncidents.size() > frLimit);
            }
            quality.put("rcaInvestigationCount", investigations.size());
        }

        if (includeAll || "RESPONSE_RESOLUTION".equals(type)) {
            List<AlertLifecycleEvent> events = alertEventRepo.listByTenant(tenantId, MAX_FETCH_RECORDS);
            if (events.size() >= MAX_FETCH_RECORDS) {
                dataTruncated = true;
                partial = true;
            }
            Map<UUID, List<IncidentEvent>> incEventsByInc = new HashMap<>();
            java.util.Set<UUID> scopedIncidentIds = new java.util.HashSet<>();
            int incEventFetchCap = Math.min(50, allIncidents.size());
            if (allIncidents.size() > incEventFetchCap) {
                dataTruncated = true;
                partial = true;
            }
            for (int i = 0; i < incEventFetchCap; i++) {
                UUID incId = allIncidents.get(i).incidentId();
                scopedIncidentIds.add(incId);
                List<IncidentEvent> evs = incidentRepo.listEvents(tenantId, incId);
                if (evs != null && !evs.isEmpty()) {
                    incEventsByInc.put(incId, evs);
                }
            }
            for (int i = incEventFetchCap; i < allIncidents.size(); i++) {
                scopedIncidentIds.add(allIncidents.get(i).incidentId());
            }
            List<RcaInvestigation> scopedInvs = List.of();
            Map<UUID, List<RcaRevision>> revsByRca = new HashMap<>();
            Map<UUID, List<RcaFeedback>> feedbackByRca = new HashMap<>();
            if (!scopedIncidentIds.isEmpty()) {
                List<RcaInvestigation> fetchedInvs = rcaRepo.listInvestigations(tenantId, MAX_FETCH_RECORDS);
                if (fetchedInvs != null) {
                    if (fetchedInvs.size() >= MAX_FETCH_RECORDS) {
                        dataTruncated = true;
                        partial = true;
                    }
                    scopedInvs = fetchedInvs.stream()
                            .filter(inv -> scopedIncidentIds.contains(inv.incidentId()))
                            .toList();
                    int rcaCap = Math.min(50, scopedInvs.size());
                    if (scopedInvs.size() > rcaCap) {
                        dataTruncated = true;
                        partial = true;
                    }
                    for (int i = 0; i < rcaCap; i++) {
                        UUID rcaId = scopedInvs.get(i).rcaId();
                        List<RcaRevision> revs = rcaRepo.listRevisions(tenantId, rcaId);
                        if (revs != null) {
                            revsByRca.put(rcaId, revs);
                        }
                        List<RcaFeedback> fbs = rcaRepo.listFeedback(tenantId, rcaId);
                        if (fbs != null) {
                            feedbackByRca.put(rcaId, fbs);
                        }
                    }
                }
            }

            ValueSnapshot value = valueAnalytics.compute(
                    allAlerts, events, allIncidents, incEventsByInc, scopedInvs, revsByRca, feedbackByRca, from, to);

            DurationDistribution alertMtta = value.alertMtta();
            DurationDistribution alertMttr = value.alertMttr();
            DurationDistribution incMttr = value.incidentMttr();
            DurationDistribution incMtta = value.incidentMtta();
            DurationDistribution rootCand = value.timeToRootCandidate();

            rows.add(new ReportRow("VALUE_NOISE_REDUCTION", "Event-to-Alert & Alert-to-Incident Compression",
                    tenantId.toString(), value.alertToIncidentCompression(),
                    allAlerts.isEmpty() ? "INSUFFICIENT_COHORT" : "MEASURED",
                    "signals=" + value.rawSignalOccurrences() + ",alerts=" + value.qualifiedAlertCount()
                            + ",incidents=" + value.correlatedIncidentCount(),
                    "signal_to_alert=" + value.signalToAlertCompression() + ",expected_state=" + value.expectedStateAlertCount()));
            rows.add(new ReportRow("RESPONSE_MTTA", "Mean Time To Acknowledge (Alerts)", tenantId.toString(),
                    alertMtta.formattedMean(), alertMtta.status(),
                    cohortDetail(alertMtta), OperationalValueAnalyticsService.METHODOLOGY));
            rows.add(new ReportRow("RESOLUTION_MTTR", "Mean Time To Resolve (Alerts)", tenantId.toString(),
                    alertMttr.formattedMean(), alertMttr.status(),
                    cohortDetail(alertMttr), OperationalValueAnalyticsService.METHODOLOGY));
            rows.add(new ReportRow("INCIDENT_MTTA", "Mean Time To Acknowledge (Incidents)", tenantId.toString(),
                    incMtta.formattedMean(), incMtta.status(),
                    cohortDetail(incMtta), OperationalValueAnalyticsService.METHODOLOGY));
            rows.add(new ReportRow("INCIDENT_MTTR", "Mean Time To Resolve (Incidents)", tenantId.toString(),
                    incMttr.formattedMean(), incMttr.status(),
                    cohortDetail(incMttr), OperationalValueAnalyticsService.METHODOLOGY));
            rows.add(new ReportRow("DIAGNOSIS_SPEED", "Time To Root Candidate (Incidents)", tenantId.toString(),
                    rootCand.formattedMean(), rootCand.status(),
                    cohortDetail(rootCand),
                    "rca_concluded=" + value.rcaConcludedCount() + ",rca_inconclusive=" + value.rcaInconclusiveCount()
                            + ",fb_accept=" + value.rcaFeedbackAcceptedCount()
                            + ",fb_reject=" + value.rcaFeedbackRejectedCount()));
            rows.add(new ReportRow("INCIDENT_QUALITY", "Incident Reopen Rate", tenantId.toString(),
                    value.reopenRate(), allIncidents.isEmpty() ? "INSUFFICIENT_COHORT" : "MEASURED",
                    "reopened=" + value.reopenedIncidentCount() + "/" + allIncidents.size(),
                    OperationalValueAnalyticsService.METHODOLOGY));

            quality.put("mttaSampleCount", alertMtta.sampleCount());
            quality.put("alertMttrSampleCount", alertMttr.sampleCount());
            quality.put("incidentMttaSampleCount", incMtta.sampleCount());
            quality.put("incidentMttrSampleCount", incMttr.sampleCount());
            quality.put("timeToRootCandidateSampleCount", rootCand.sampleCount());
            quality.put("reopenedIncidentCount", value.reopenedIncidentCount());
            quality.put("signalToAlertCompression", value.signalToAlertCompression());
            quality.put("alertToIncidentCompression", value.alertToIncidentCompression());
            quality.put("responseMethodology", "OBSERVED_TIMESTAMP_DELTAS_ONLY");
            quality.put("valueAnalyticsMethodology", OperationalValueAnalyticsService.METHODOLOGY);
        }

        if (rows.isEmpty()) {
            partial = true;
            rows.add(new ReportRow(type, "No Qualifying Evidence", tenantId.toString(),
                    "0", "NO_DATA", "NONE", "No monitored entities or alerts in selected scope"));
        }
        boolean rowTruncated = rows.size() > MAX_REPORT_ROWS;
        List<ReportRow> boundedRows = rowTruncated ? rows.subList(0, MAX_REPORT_ROWS) : rows;
        boolean truncated = dataTruncated || rowTruncated;
        if (truncated) {
            partial = true;
        }
        quality.put("rowCount", boundedRows.size());
        quality.put("truncated", truncated);
        quality.put("dataTruncated", dataTruncated);

        String qualityBanner = "partial=" + partial + ", truncated=" + truncated + ", type=" + type
                + (healthSummary != null ? ", coverage=" + healthSummary.dataQuality().coverage()
                + ", reason=" + healthSummary.dataQuality().reason() : "");
        return new ComputedReportData(boundedRows, partial, quality, qualityBanner);
    }

    private static String cohortDetail(DurationDistribution dist) {
        if (dist.sampleCount() == 0) {
            return "cohort=0/" + dist.eligiblePopulationCount();
        }
        return "cohort=" + dist.sampleCount() + "/" + dist.eligiblePopulationCount()
                + ",p50=" + dist.p50Seconds() + "s,p75=" + dist.p75Seconds() + "s,p90=" + dist.p90Seconds() + "s";
    }

    private static int semanticStateRank(String state) {
        if (state == null) {
            return 0;
        }
        return switch (state) {
            case HealthQueryService.SEMANTIC_DOWN -> 90;
            case HealthQueryService.SEMANTIC_SLA_DEGRADED -> 80;
            case HealthQueryService.SEMANTIC_DEGRADED -> 70;
            case HealthQueryService.SEMANTIC_REDUNDANCY_LOST -> 60;
            case HealthQueryService.SEMANTIC_MONITORING_DEGRADED -> 50;
            case HealthQueryService.SEMANTIC_STALE -> 40;
            case HealthQueryService.SEMANTIC_UNKNOWN -> 30;
            case HealthQueryService.SEMANTIC_EXPECTED_STATE -> 20;
            case HealthQueryService.SEMANTIC_UP -> 10;
            default -> 0;
        };
    }

    private static String validateBranding(String brandingRef) {
        String normalized = blankToNull(brandingRef);
        if (normalized == null) {
            return null;
        }
        try {
            ReportRenderer.validateAndResolveBrandName(normalized);
            return normalized;
        } catch (IllegalArgumentException ex) {
            throw new DomainException("VALIDATION_FAILED", ex.getMessage());
        }
    }

    private static boolean incidentMatchesScope(
            Incident inc,
            java.util.Set<UUID> scopedEntityIds,
            java.util.Set<UUID> incidentsTouchedByScopedAlerts
    ) {
        if (incidentsTouchedByScopedAlerts.contains(inc.incidentId())) {
            return true;
        }
        if (inc.rootScope() != null && inc.rootScope().get("rootEntityId") != null) {
            try {
                return scopedEntityIds.contains(UUID.fromString(inc.rootScope().get("rootEntityId").toString()));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return false;
    }

    private static String normalizeType(String type) {
        String norm = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        if (!VALID_TYPES.contains(norm)) {
            throw new DomainException("VALIDATION_FAILED", "Unsupported report type: " + type);
        }
        return norm;
    }

    private static String normalizeFormat(String format) {
        String norm = format == null ? "" : format.trim().toUpperCase(Locale.ROOT);
        if (!VALID_FORMATS.contains(norm)) {
            throw new DomainException("UNSUPPORTED_FORMAT", "Report format must be PDF or CSV");
        }
        return norm;
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String stringScope(Map<String, Object> scope, String key) {
        if (scope == null || !scope.containsKey(key) || scope.get(key) == null) {
            return null;
        }
        return scope.get(key).toString();
    }

    private static String valueOrUnevidenced(Integer n) {
        return n == null ? "unevidenced" : String.valueOf(n);
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hex(byte[] bytes) {
        return bytes == null ? "" : HexFormat.of().formatHex(bytes);
    }

    public record ReportRunExecution(ReportRun run, ReportArtifact artifact) {
    }

    private record ComputedReportData(
            List<ReportRow> rows,
            boolean partialData,
            Map<String, Object> qualityMetadata,
            String qualityBanner
    ) {
    }
}
