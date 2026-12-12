package com.platform.core.domain.intelligence;

import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertLifecycleEvent;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentEvent;
import com.platform.core.domain.incident.RcaFeedback;
import com.platform.core.domain.incident.RcaInvestigation;
import com.platform.core.domain.incident.RcaRevision;
import com.platform.core.domain.intelligence.OperationalValueAnalyticsService.ValueSnapshot;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class OperationalValueAnalyticsServiceTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID POLICY = UUID.fromString("018f0e0a-0000-7000-8000-00000000f001");
    private static final Instant BASE = Instant.parse("2026-12-09T10:00:00Z");

    private final OperationalValueAnalyticsService analytics = new OperationalValueAnalyticsService();

    @Test
    void computesObservedPercentilesCompressionReopenAndRcaFeedbackAccurately() {
        UUID a1Id = UUID.randomUUID();
        UUID a2Id = UUID.randomUUID();
        UUID inc1Id = UUID.randomUUID();
        UUID inc2Id = UUID.randomUUID();
        UUID rca1Id = UUID.randomUUID();

        AlertCurrent a1 = new AlertCurrent(
                a1Id, TENANT, "k1", UUID.randomUUID(), POLICY, 1, "DOWN", "CRITICAL", "HIGH",
                "RESOLVED", "alice", "alice", BASE.plusSeconds(60), List.of(),
                5, BASE, BASE.plusSeconds(300), "ev:1", inc1Id, 2L, BASE, BASE.plusSeconds(300));
        AlertCurrent a2 = new AlertCurrent(
                a2Id, TENANT, "k2", UUID.randomUUID(), POLICY, 1, "EXPECTED_STATE", "WARNING", "LOW",
                "RESOLVED", "alice", "alice", BASE.plusSeconds(120), List.of("MAINTENANCE_EXPECTED_STATE"),
                3, BASE, BASE.plusSeconds(600), "ev:2", inc2Id, 2L, BASE, BASE.plusSeconds(600));

        List<AlertLifecycleEvent> alertEvents = List.of(
                new AlertLifecycleEvent(UUID.randomUUID(), TENANT, a1Id, 1L, "NEW", "RESOLVED",
                        "SYSTEM", "eval", "recovered", Map.of(), BASE.plusSeconds(300)),
                new AlertLifecycleEvent(UUID.randomUUID(), TENANT, a2Id, 1L, "NEW", "RESOLVED",
                        "SYSTEM", "eval", "recovered", Map.of(), BASE.plusSeconds(600))
        );

        Incident inc1 = new Incident(inc1Id, TENANT, "root:1", "Outage 1", "RESOLVED", "P1", "alice",
                Map.of(), "CONCLUDED", "NONE", BASE, BASE.plusSeconds(300), null, null, 2L, BASE, BASE.plusSeconds(300));
        Incident inc2 = new Incident(inc2Id, TENANT, "root:2", "Reopened", "RESOLVED", "P2", "alice",
                Map.of(), "INCONCLUSIVE", "NONE", BASE, BASE.plusSeconds(900), null, inc1Id, 2L, BASE, BASE.plusSeconds(900));

        Map<UUID, List<IncidentEvent>> incEvents = Map.of(
                inc1Id, List.of(new IncidentEvent(UUID.randomUUID(), TENANT, inc1Id, 1L, "ACKNOWLEDGED",
                        "alice", "on it", Map.of(), BASE.plusSeconds(45)))
        );

        RcaInvestigation inv1 = new RcaInvestigation(rca1Id, TENANT, inc1Id, "CONCLUDED", 1, 1L, BASE, BASE);
        RcaRevision rev1 = new RcaRevision(rca1Id, TENANT, 1, "CONCLUDED",
                Map.of("entityId", a1.entityId().toString()), "HIGH",
                List.of(), List.of(), List.of(), List.of(), List.of(), "ag", "v1", new byte[]{1}, BASE.plusSeconds(30));
        RcaFeedback fb1 = new RcaFeedback(UUID.randomUUID(), TENANT, rca1Id, 1, "ACCEPT", "CONFIRMED", "good", "alice", BASE.plusSeconds(90));

        ValueSnapshot snap = analytics.compute(
                List.of(a1, a2), alertEvents, List.of(inc1, inc2), incEvents,
                List.of(inv1), Map.of(rca1Id, List.of(rev1)), Map.of(rca1Id, List.of(fb1)),
                BASE.minusSeconds(60), BASE.plusSeconds(1000));

        assertEquals(8L, snap.rawSignalOccurrences());
        assertEquals(2, snap.qualifiedAlertCount());
        assertEquals(2, snap.correlatedIncidentCount());
        assertEquals(1, snap.expectedStateAlertCount());
        assertEquals("4.00x", snap.signalToAlertCompression());
        assertEquals("1.00x", snap.alertToIncidentCompression());
        assertEquals(90L, snap.alertMtta().meanSeconds());
        assertEquals(60L, snap.alertMtta().p50Seconds());
        assertEquals(120L, snap.alertMtta().p90Seconds());
        assertEquals(450L, snap.alertMttr().meanSeconds());
        assertEquals(45L, snap.incidentMtta().p50Seconds());
        assertEquals(600L, snap.incidentMttr().meanSeconds());
        assertEquals(30L, snap.timeToRootCandidate().p50Seconds());
        assertEquals(1, snap.reopenedIncidentCount());
        assertEquals("50.00%", snap.reopenRate());
        assertEquals(1, snap.rcaConcludedCount());
        assertEquals(1, snap.rcaFeedbackAcceptedCount());
    }

    @Test
    void returnsInsufficientCohortWhenSamplesEmpty() {
        ValueSnapshot empty = analytics.compute(
                List.of(), List.of(), List.of(), Map.of(),
                List.of(), Map.of(), Map.of(), BASE, BASE.plusSeconds(60));
        assertEquals("INSUFFICIENT_COHORT", empty.alertMtta().status());
        assertEquals("UNEVALUATED", empty.alertMtta().formattedMean());
        assertNull(empty.incidentMttr().p50Seconds());
        assertEquals("UNEVALUATED", empty.reopenRate());
    }

    @Test
    void oi703_excludesInconclusiveRevisionWithoutCandidateAndFiltersFeedbackOutsideWindow() {
        UUID incId = UUID.randomUUID();
        UUID rcaId = UUID.randomUUID();
        Incident inc = new Incident(incId, TENANT, "root:r1", "Uncertain then localized",
                "RESOLVED", "P2", null, Map.of(), "CONCLUDED", "NONE",
                BASE, BASE.plusSeconds(180), null, null, 2L, BASE, BASE.plusSeconds(180));
        RcaInvestigation inv = new RcaInvestigation(rcaId, TENANT, incId, "CONCLUDED", 2, 2L, BASE, BASE.plusSeconds(120));
        RcaRevision noCandidateInconclusive = new RcaRevision(
                rcaId, TENANT, 1, "INCONCLUSIVE", null, "LOW",
                List.of(), List.of(), List.of(), List.of(), List.of(),
                "m", "v1", new byte[]{1}, BASE.plusSeconds(10));
        RcaRevision resolvedCandidate = new RcaRevision(
                rcaId, TENANT, 2, "CONCLUDED", Map.of("entityId", "e1"), "HIGH",
                List.of(), List.of("ev:1"), List.of(), List.of(), List.of(),
                "m", "v1", new byte[]{2}, BASE.plusSeconds(75));
        RcaFeedback inWindowAccepted = new RcaFeedback(
                UUID.randomUUID(), TENANT, rcaId, 2, "ACCEPT", "CONFIRMED", "Good", "alice", BASE.plusSeconds(90));
        RcaFeedback outOfWindowRejected = new RcaFeedback(
                UUID.randomUUID(), TENANT, rcaId, 2, "REJECT", "INCORRECT", "Late", "bob", BASE.plusSeconds(500));

        // 1. Only INCONCLUSIVE revision without candidate -> timeToRootCandidate stays INSUFFICIENT_COHORT
        ValueSnapshot onlyNoCandidate = analytics.compute(
                List.of(), List.of(), List.of(inc), Map.of(),
                List.of(inv), Map.of(rcaId, List.of(noCandidateInconclusive)),
                Map.of(rcaId, List.of(inWindowAccepted, outOfWindowRejected)),
                BASE, BASE.plusSeconds(200));
        assertEquals("INSUFFICIENT_COHORT", onlyNoCandidate.timeToRootCandidate().status());
        assertEquals("UNEVALUATED", onlyNoCandidate.timeToRootCandidate().formattedMean());
        assertEquals(1, onlyNoCandidate.rcaFeedbackAcceptedCount());
        assertEquals(0, onlyNoCandidate.rcaFeedbackRejectedCount());

        // 2. When qualifying later revision exists, latency uses revision 2 (+75s), not revision 1 (+10s)
        ValueSnapshot withLaterCandidate = analytics.compute(
                List.of(), List.of(), List.of(inc), Map.of(),
                List.of(inv), Map.of(rcaId, List.of(noCandidateInconclusive, resolvedCandidate)),
                Map.of(rcaId, List.of(inWindowAccepted, outOfWindowRejected)),
                BASE, BASE.plusSeconds(200));
        assertEquals("MEASURED", withLaterCandidate.timeToRootCandidate().status());
        assertEquals(75L, withLaterCandidate.timeToRootCandidate().p50Seconds());
    }

    @Test
    void oi906_filtersAlertsAndIncidentsByRequestedWindowBeforeAggregatingCohorts() {
        UUID aRecent = UUID.randomUUID();
        UUID incRecent = UUID.randomUUID();
        AlertCurrent recentAlert = new AlertCurrent(
                aRecent, TENANT, "k-rec", UUID.randomUUID(), POLICY, 1, "DOWN", "CRITICAL", "HIGH",
                "RESOLVED", "alice", "alice", BASE.plusSeconds(30), List.of(),
                9, BASE, BASE.plusSeconds(60), "ev:1", incRecent, 2L, BASE, BASE.plusSeconds(60));
        Incident recentIncident = new Incident(
                incRecent, TENANT, "root:r-rec", "Outage", "RESOLVED", "P1",
                "alice", Map.of(), "CONCLUDED", "NONE", BASE, BASE.plusSeconds(90), null, null, 2L, BASE, BASE.plusSeconds(90));

        // Empty historical window 10 days earlier must NOT count recent alerts, raw occurrences, or incidents
        ValueSnapshot emptyHistorical = analytics.compute(
                List.of(recentAlert), List.of(), List.of(recentIncident), Map.of(),
                List.of(), Map.of(), Map.of(),
                BASE.minusSeconds(864_000), BASE.minusSeconds(860_000));
        assertEquals(0L, emptyHistorical.rawSignalOccurrences());
        assertEquals(0, emptyHistorical.qualifiedAlertCount());
        assertEquals(0, emptyHistorical.correlatedIncidentCount());
        assertEquals("INSUFFICIENT_COHORT", emptyHistorical.alertMtta().status());
        assertEquals("UNEVALUATED", emptyHistorical.signalToAlertCompression());

        // R5: Open/unresolved incident started before [from, to] must stay inside overlapping cohort
        UUID incOpenId = UUID.randomUUID();
        Incident openEarlierIncident = new Incident(
                incOpenId, TENANT, "root:open", "Ongoing outage", "OPEN", "P1",
                "alice", Map.of(), "PENDING", "NONE", BASE.minusSeconds(3600), null, null, null,
                1L, BASE.minusSeconds(3600), BASE.minusSeconds(3600));
        ValueSnapshot overlapOpen = analytics.compute(
                List.of(), List.of(), List.of(openEarlierIncident), Map.of(),
                List.of(), Map.of(), Map.of(),
                BASE.minusSeconds(600), BASE.plusSeconds(600));
        assertEquals(1, overlapOpen.correlatedIncidentCount());
    }
}
