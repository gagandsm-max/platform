package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.incident.Incident;
import com.platform.core.domain.incident.IncidentCorrelationService;
import com.platform.core.domain.incident.IncidentEvent;
import com.platform.core.domain.incident.IncidentFlightRecorderBundle;
import com.platform.core.domain.incident.IncidentFlightRecorderService;
import com.platform.core.domain.incident.RcaEngineService;
import com.platform.core.domain.incident.RcaFeedback;
import com.platform.core.domain.incident.RcaInvestigation;
import com.platform.core.domain.incident.RcaRevision;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Platform_17 §15.4 OP-INC-* and OP-RCA-* incident correlation, lifecycle, and revisioned RCA endpoints.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class IncidentAndRcaController {

    private final IncidentCorrelationService incidents;
    private final RcaEngineService rca;
    private final IncidentFlightRecorderService flightRecorder;

    public IncidentAndRcaController(IncidentCorrelationService incidents, RcaEngineService rca) {
        this(incidents, rca, null);
    }

    @Autowired
    public IncidentAndRcaController(
            IncidentCorrelationService incidents,
            RcaEngineService rca,
            @Nullable IncidentFlightRecorderService flightRecorder
    ) {
        this.incidents = incidents;
        this.rca = rca;
        this.flightRecorder = flightRecorder;
    }

    @PostMapping("/incidents:correlate")
    public List<Incident> correlate(@PathVariable UUID tenantId, Authentication auth) {
        return incidents.correlateOpenAlerts(tenantId, actor(auth));
    }

    @PostMapping("/incidents")
    public ResponseEntity<Incident> create(
            @PathVariable UUID tenantId,
            @RequestBody IncidentCreateReq req,
            Authentication auth
    ) {
        Incident inc = incidents.createManual(
                tenantId, req.title(), req.priority(), req.linkedAlertIds(), req.reason(), actor(auth));
        return ResponseEntity.status(201).eTag("\"" + inc.version() + "\"").body(inc);
    }

    @GetMapping("/incidents")
    public List<Incident> list(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String priority,
            @RequestParam(required = false) String owner,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer page
    ) {
        return incidents.list(tenantId, state, priority, owner, limit, page);
    }

    @GetMapping("/incidents/{incidentId}")
    public ResponseEntity<Incident> get(@PathVariable UUID tenantId, @PathVariable UUID incidentId) {
        Incident inc = incidents.get(tenantId, incidentId);
        return ResponseEntity.ok().eTag("\"" + inc.version() + "\"").body(inc);
    }

    @GetMapping("/incidents/{incidentId}/events")
    public List<IncidentEvent> events(@PathVariable UUID tenantId, @PathVariable UUID incidentId) {
        return incidents.listEvents(tenantId, incidentId);
    }

    @GetMapping("/incidents/{incidentId}/flight-recorder")
    public Map<String, Object> flightRecorder(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            Authentication auth
    ) {
        if (flightRecorder == null) {
            throw new DomainException("SERVICE_UNAVAILABLE", "Incident Flight Recorder service is unavailable");
        }
        IncidentFlightRecorderBundle bundle = flightRecorder.captureIncidentWindow(
                tenantId, incidentId, "ON_DEMAND", actor(auth));
        List<IncidentEvent> pinned = flightRecorder.listPinnedWindows(tenantId, incidentId);
        return Map.of("bundle", bundle, "pinnedManifests", pinned);
    }

    @PostMapping("/incidents/{incidentId}/flight-recorder:pin")
    public ResponseEntity<IncidentFlightRecorderBundle.PinnedManifest> pinFlightRecorder(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            Authentication auth
    ) {
        if (flightRecorder == null) {
            throw new DomainException("SERVICE_UNAVAILABLE", "Incident Flight Recorder service is unavailable");
        }
        IncidentFlightRecorderBundle.PinnedManifest pinned = flightRecorder.pinIncidentWindow(
                tenantId, incidentId, "PINNED", actor(auth));
        return ResponseEntity.status(201).body(pinned);
    }

    @PostMapping("/incidents/{incidentId}:acknowledge")
    public ResponseEntity<Incident> acknowledge(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) VersionReasonReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req == null ? null : req.expectedVersion());
        Incident updated = incidents.acknowledge(tenantId, incidentId, ver, actor(auth), req == null ? null : req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/incidents/{incidentId}:assign")
    public ResponseEntity<Incident> assign(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody AssignReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req.expectedVersion());
        Incident updated = incidents.assign(tenantId, incidentId, ver, req.assigneeRef(), actor(auth), req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/incidents/{incidentId}:priority")
    public ResponseEntity<Incident> priority(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody PriorityReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req.expectedVersion());
        Incident updated = incidents.setPriority(tenantId, incidentId, ver, req.priority(), actor(auth), req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/incidents/{incidentId}:note")
    public ResponseEntity<Incident> note(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody NoteReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req.expectedVersion());
        Incident updated = incidents.addNote(tenantId, incidentId, ver, req.note(), actor(auth));
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/incidents/{incidentId}:link-alert")
    public ResponseEntity<Incident> linkAlert(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody LinkAlertReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req.expectedVersion());
        Incident updated = incidents.linkAlert(tenantId, incidentId, ver, req.alertId(), actor(auth), req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/incidents/{incidentId}:unlink-alert")
    public ResponseEntity<Incident> unlinkAlert(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody LinkAlertReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req.expectedVersion());
        Incident updated = incidents.unlinkAlert(tenantId, incidentId, ver, req.alertId(), actor(auth), req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/incidents/{incidentId}:resolve")
    public ResponseEntity<Incident> resolve(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody ResolveReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req.expectedVersion());
        Incident updated = incidents.resolve(
                tenantId, incidentId, ver, actor(auth), req.reason(),
                Boolean.TRUE.equals(req.manualOverride()), req.evidenceRefs());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/incidents/{incidentId}:close")
    public ResponseEntity<Incident> close(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody VersionReasonReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req.expectedVersion());
        Incident updated = incidents.close(tenantId, incidentId, ver, actor(auth), req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/incidents/{incidentId}:reopen")
    public ResponseEntity<Incident> reopen(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody VersionReasonReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req.expectedVersion());
        Incident updated = incidents.reopen(tenantId, incidentId, ver, actor(auth), req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/incidents/{incidentId}:merge")
    public ResponseEntity<Incident> merge(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody MergeReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req.expectedVersion());
        Incident updated = incidents.merge(tenantId, incidentId, ver, req.sourceIncidentIds(), actor(auth), req.reason());
        return ResponseEntity.ok().eTag("\"" + updated.version() + "\"").body(updated);
    }

    @PostMapping("/incidents/{incidentId}:split")
    public List<Incident> split(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody SplitReq req,
            Authentication auth
    ) {
        long ver = AlertPolicyController.requireExpectedVersion(ifMatch, req.expectedVersion());
        return incidents.split(tenantId, incidentId, ver, req.alertIds(), req.newTitle(), actor(auth), req.reason());
    }

    @GetMapping("/incidents/{incidentId}/rca")
    public Map<String, Object> getIncidentRca(@PathVariable UUID tenantId, @PathVariable UUID incidentId) {
        RcaInvestigation inv = rca.getByIncident(tenantId, incidentId);
        List<RcaRevision> revs = rca.listRevisions(tenantId, inv.rcaId());
        return Map.of("investigation", inv, "revisions", revs);
    }

    @PostMapping("/incidents/{incidentId}/rca:evaluate")
    public RcaRevision evaluateIncidentRca(
            @PathVariable UUID tenantId,
            @PathVariable UUID incidentId,
            Authentication auth
    ) {
        return rca.evaluateIncidentRca(tenantId, incidentId, actor(auth));
    }

    @GetMapping("/rca/{rcaId}/revisions")
    public List<RcaRevision> listRcaRevisions(@PathVariable UUID tenantId, @PathVariable UUID rcaId) {
        return rca.listRevisions(tenantId, rcaId);
    }

    @GetMapping("/rca/{rcaId}/revisions/{revisionNo}")
    public ResponseEntity<RcaRevision> getRcaRevision(
            @PathVariable UUID tenantId,
            @PathVariable UUID rcaId,
            @PathVariable int revisionNo
    ) {
        RcaRevision rev = rca.getRevision(tenantId, rcaId, revisionNo);
        return ResponseEntity.ok().eTag("\"" + rev.revisionNo() + "\"").body(rev);
    }

    @PostMapping("/rca/{rcaId}/revisions/{revisionNo}:feedback")
    public RcaFeedback feedback(
            @PathVariable UUID tenantId,
            @PathVariable UUID rcaId,
            @PathVariable int revisionNo,
            @RequestBody FeedbackReq req,
            Authentication auth
    ) {
        return rca.submitFeedback(tenantId, rcaId, revisionNo, req.verdict(), req.reasonCode(), req.note(), actor(auth));
    }

    @PostMapping("/rca/{rcaId}:rerun")
    public ResponseEntity<RcaRevision> rerun(
            @PathVariable UUID tenantId,
            @PathVariable UUID rcaId,
            Authentication auth
    ) {
        RcaRevision rev = rca.rerunByRcaId(tenantId, rcaId, actor(auth));
        return ResponseEntity.accepted().eTag("\"" + rev.revisionNo() + "\"").body(rev);
    }

    private static String actor(Authentication auth) {
        return auth == null ? "system" : auth.getName();
    }

    public record IncidentCreateReq(String title, String priority, List<UUID> linkedAlertIds, String reason) {
    }

    public record VersionReasonReq(Long expectedVersion, String reason) {
    }

    public record AssignReq(Long expectedVersion, String assigneeRef, String reason) {
    }

    public record PriorityReq(Long expectedVersion, String priority, String reason) {
    }

    public record NoteReq(Long expectedVersion, String note) {
    }

    public record LinkAlertReq(Long expectedVersion, UUID alertId, String reason) {
    }

    public record ResolveReq(Long expectedVersion, String reason, Boolean manualOverride, List<String> evidenceRefs) {
    }

    public record MergeReq(Long expectedVersion, List<UUID> sourceIncidentIds, String reason) {
    }

    public record SplitReq(Long expectedVersion, List<UUID> alertIds, String newTitle, String reason) {
    }

    public record FeedbackReq(String verdict, String reasonCode, String note) {
    }
}
