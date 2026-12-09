package com.platform.core.domain.intelligence;

import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentEvent;
import com.platform.core.domain.incident.RcaFeedback;
import com.platform.core.domain.incident.RcaInvestigation;
import com.platform.core.domain.incident.RcaRevision;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Deterministic Platform Value & MTTR Analytics engine per Platform_19 §3.10–§3.12.
 * Calculates Layers 1–3 strictly from observed PostgreSQL timestamp deltas, alert occurrences,
 * correlated incidents, and immutable RCA revisions/feedback — never fabricating baseline
 * percentages or staffing/cost savings.
 */
@Service
public class OperationalValueAnalyticsService {

    public static final String METHODOLOGY = "OBSERVED_TIMESTAMP_DELTAS_AND_REVISION_COUNTS_ONLY";

    public record DurationDistribution(
            int sampleCount,
            int eligiblePopulationCount,
            Long meanSeconds,
            Long p50Seconds,
            Long p75Seconds,
            Long p90Seconds
    ) {
        public String status() {
            return sampleCount == 0 ? "INSUFFICIENT_COHORT" : "MEASURED";
        }

        public String formattedMean() {
            return sampleCount == 0 || meanSeconds == null ? "UNEVALUATED" : meanSeconds + "s";
        }
    }

    public record ValueSnapshot(
            long rawSignalOccurrences,
            int qualifiedAlertCount,
            int correlatedIncidentCount,
            int expectedStateAlertCount,
            String signalToAlertCompression,
            String alertToIncidentCompression,
            DurationDistribution alertMtta,
            DurationDistribution alertMttr,
            DurationDistribution incidentMtta,
            DurationDistribution incidentMttr,
            DurationDistribution timeToRootCandidate,
            int reopenedIncidentCount,
            String reopenRate,
            int rcaConcludedCount,
            int rcaInconclusiveCount,
            int rcaFeedbackAcceptedCount,
            int rcaFeedbackRejectedCount,
            int rcaFeedbackPartialCount
    ) {
    }

    public ValueSnapshot compute(
            List<AlertCurrent> alerts,
            List<AlertLifecycleEvent> alertEvents,
            List<Incident> incidents,
            Map<UUID, List<IncidentEvent>> incidentEventsByIncident,
            List<RcaInvestigation> investigations,
            Map<UUID, List<RcaRevision>> revisionsByRca,
            Map<UUID, List<RcaFeedback>> feedbackByRca,
            Instant from,
            Instant to
    ) {
        List<AlertCurrent> rawAlerts = alerts == null ? List.of() : alerts;
        List<AlertLifecycleEvent> safeAlertEvents = alertEvents == null ? List.of() : alertEvents;
        List<Incident> rawIncidents = incidents == null ? List.of() : incidents;

        // OI9-06: Filter alert and incident cohorts cleanly by [from, to] when a window is specified.
        List<AlertCurrent> safeAlerts = rawAlerts.stream()
                .filter(a -> overlapsWindow(
                        a.firstFiredAt(),
                        a.lastEvaluatedAt() != null ? a.lastEvaluatedAt() : a.firstFiredAt(),
                        from, to))
                .toList();
        List<Incident> safeIncidents = rawIncidents.stream()
                .filter(inc -> overlapsWindow(
                        inc.openedAt(),
                        inc.closedAt() != null ? inc.closedAt()
                                : (inc.resolvedAt() != null ? inc.resolvedAt() : inc.openedAt()),
                        from, to))
                .toList();

        long totalOccurrences = 0L;
        int expectedStateCount = 0;
        for (AlertCurrent a : safeAlerts) {
            totalOccurrences += Math.max(1, a.occurrenceCount());
            if ("EXPECTED_STATE".equalsIgnoreCase(a.semanticState())) {
                expectedStateCount++;
            }
        }

        Map<UUID, Instant> firstResolvedByAlert = new HashMap<>();
        for (AlertLifecycleEvent ev : safeAlertEvents) {
            if ("RESOLVED".equals(ev.toState())
                    && (from == null || !ev.occurredAt().isBefore(from))
                    && (to == null || !ev.occurredAt().isAfter(to))) {
                firstResolvedByAlert.merge(ev.alertId(), ev.occurredAt(), (a, b) -> a.isBefore(b) ? a : b);
            }
        }

        List<Long> alertMttaSamples = new ArrayList<>();
        List<Long> alertMttrSamples = new ArrayList<>();
        for (AlertCurrent a : safeAlerts) {
            if (a.ackedAt() != null
                    && !a.ackedAt().isBefore(a.firstFiredAt())
                    && (from == null || !a.ackedAt().isBefore(from))
                    && (to == null || !a.ackedAt().isAfter(to))) {
                alertMttaSamples.add(Duration.between(a.firstFiredAt(), a.ackedAt()).getSeconds());
            }
            Instant resAt = firstResolvedByAlert.get(a.alertId());
            if (resAt != null && !resAt.isBefore(a.firstFiredAt())) {
                alertMttrSamples.add(Duration.between(a.firstFiredAt(), resAt).getSeconds());
            }
        }

        List<Long> incidentMttaSamples = new ArrayList<>();
        List<Long> incidentMttrSamples = new ArrayList<>();
        int reopenedCount = 0;
        Map<UUID, Incident> incidentById = new HashMap<>();
        for (Incident inc : safeIncidents) {
            incidentById.put(inc.incidentId(), inc);
            if (inc.reopenOf() != null) {
                reopenedCount++;
            } else if (incidentEventsByIncident != null) {
                List<IncidentEvent> evs = incidentEventsByIncident.getOrDefault(inc.incidentId(), List.of());
                if (evs.stream().anyMatch(e -> "REOPENED".equals(e.type()))) {
                    reopenedCount++;
                }
            }
            if (incidentEventsByIncident != null) {
                List<IncidentEvent> evs = incidentEventsByIncident.getOrDefault(inc.incidentId(), List.of());
                Instant firstAck = null;
                for (IncidentEvent ev : evs) {
                    if ("ACKNOWLEDGED".equals(ev.type())
                            && ev.occurredAt() != null
                            && !ev.occurredAt().isBefore(inc.openedAt())
                            && (to == null || !ev.occurredAt().isAfter(to))) {
                        if (firstAck == null || ev.occurredAt().isBefore(firstAck)) {
                            firstAck = ev.occurredAt();
                        }
                    }
                }
                if (firstAck != null) {
                    incidentMttaSamples.add(Duration.between(inc.openedAt(), firstAck).getSeconds());
                }
            }
            if (inc.resolvedAt() != null
                    && !inc.resolvedAt().isBefore(inc.openedAt())
                    && (from == null || !inc.resolvedAt().isBefore(from))
                    && (to == null || !inc.resolvedAt().isAfter(to))) {
                incidentMttrSamples.add(Duration.between(inc.openedAt(), inc.resolvedAt()).getSeconds());
            }
        }

        List<Long> rootCandidateSamples = new ArrayList<>();
        int rcaConcluded = 0;
        int rcaInconclusive = 0;
        int fbAccept = 0;
        int fbReject = 0;
        int fbPartial = 0;

        if (investigations != null) {
            for (RcaInvestigation inv : investigations) {
                Incident inc = incidentById.get(inv.incidentId());
                if (inc == null) {
                    continue;
                }
                List<RcaRevision> revs = revisionsByRca == null
                        ? List.of()
                        : revisionsByRca.getOrDefault(inv.rcaId(), List.of());
                RcaRevision latestAsOf = null;
                Instant earliestCandidateAt = null;
                for (RcaRevision rev : revs) {
                    if (to != null && rev.createdAt() != null && rev.createdAt().isAfter(to)) {
                        continue;
                    }
                    if (latestAsOf == null || rev.revisionNo() > latestAsOf.revisionNo()) {
                        latestAsOf = rev;
                    }
                    if (rev.createdAt() != null
                            && hasQualifyingRootCandidate(rev)
                            && (earliestCandidateAt == null || rev.createdAt().isBefore(earliestCandidateAt))) {
                        earliestCandidateAt = rev.createdAt();
                    }
                }
                if (latestAsOf != null) {
                    if ("CONCLUDED".equals(latestAsOf.outcome())) {
                        rcaConcluded++;
                    } else {
                        rcaInconclusive++;
                    }
                }
                if (earliestCandidateAt != null && !earliestCandidateAt.isBefore(inc.openedAt())) {
                    rootCandidateSamples.add(Duration.between(inc.openedAt(), earliestCandidateAt).getSeconds());
                }
                if (feedbackByRca != null) {
                    for (RcaFeedback fb : feedbackByRca.getOrDefault(inv.rcaId(), List.of())) {
                        if (fb.createdAt() != null && ((from != null && fb.createdAt().isBefore(from))
                                || (to != null && fb.createdAt().isAfter(to)))) {
                            continue;
                        }
                        if ("ACCEPT".equalsIgnoreCase(fb.verdict())) {
                            fbAccept++;
                        } else if ("REJECT".equalsIgnoreCase(fb.verdict())) {
                            fbReject++;
                        } else if ("PARTIAL".equalsIgnoreCase(fb.verdict())) {
                            fbPartial++;
                        }
                    }
                }
            }
        }

        String sigToAlertRatio = safeAlerts.isEmpty()
                ? "UNEVALUATED"
                : String.format(Locale.ROOT, "%.2fx", ((double) totalOccurrences) / safeAlerts.size());
        String alertToIncRatio = safeIncidents.isEmpty()
                ? "UNEVALUATED"
                : String.format(Locale.ROOT, "%.2fx", ((double) safeAlerts.size()) / safeIncidents.size());
        String reopenPct = safeIncidents.isEmpty()
                ? "UNEVALUATED"
                : String.format(Locale.ROOT, "%.2f%%", (reopenedCount * 100.0) / safeIncidents.size());

        return new ValueSnapshot(
                totalOccurrences,
                safeAlerts.size(),
                safeIncidents.size(),
                expectedStateCount,
                sigToAlertRatio,
                alertToIncRatio,
                summarize(alertMttaSamples, safeAlerts.size()),
                summarize(alertMttrSamples, safeAlerts.size()),
                summarize(incidentMttaSamples, safeIncidents.size()),
                summarize(incidentMttrSamples, safeIncidents.size()),
                summarize(rootCandidateSamples, safeIncidents.size()),
                reopenedCount,
                reopenPct,
                rcaConcluded,
                rcaInconclusive,
                fbAccept,
                fbReject,
                fbPartial
        );
    }

    static DurationDistribution summarize(List<Long> samples, int population) {
        if (samples == null || samples.isEmpty()) {
            return new DurationDistribution(0, population, null, null, null, null);
        }
        List<Long> sorted = new ArrayList<>(samples);
        Collections.sort(sorted);
        long sum = 0L;
        for (long v : sorted) {
            sum += v;
        }
        long mean = sum / sorted.size();
        return new DurationDistribution(
                sorted.size(),
                population,
                mean,
                percentile(sorted, 50),
                percentile(sorted, 75),
                percentile(sorted, 90)
        );
    }

    private static boolean hasQualifyingRootCandidate(RcaRevision rev) {
        if (rev == null || rev.revisionNo() < 1) {
            return false;
        }
        Map<String, Object> lc = rev.likelyCause();
        if (lc != null && lc.get("entityId") != null && !"MONITORING_FAILURE".equals(lc.get("causalRole"))) {
            return true;
        }
        if (rev.hypotheses() != null) {
            for (Map<String, Object> h : rev.hypotheses()) {
                if (h != null && h.get("candidateEntityId") != null
                        && !"MONITORING_FAILURE".equals(h.get("causalRole"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static long percentile(List<Long> sorted, int pct) {
        int n = sorted.size();
        int idx = (int) Math.ceil((pct / 100.0) * n) - 1;
        idx = Math.max(0, Math.min(n - 1, idx));
        return sorted.get(idx);
    }

    private static boolean overlapsWindow(Instant start, Instant end, Instant from, Instant to) {
        if (from != null && end != null && end.isBefore(from)) {
            return false;
        }
        if (to != null && start != null && start.isAfter(to)) {
            return false;
        }
        return true;
    }
}
