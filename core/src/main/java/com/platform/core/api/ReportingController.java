package com.platform.core.api;

import com.platform.core.api.dto.ReportDtos.ReportArtifactSummaryDto;
import com.platform.core.api.dto.ReportDtos.ReportDefinitionCreateRequest;
import com.platform.core.api.dto.ReportDtos.ReportDefinitionDto;
import com.platform.core.api.dto.ReportDtos.ReportDefinitionUpdateRequest;
import com.platform.core.api.dto.ReportDtos.ReportObligationCreateRequest;
import com.platform.core.api.dto.ReportDtos.ReportObligationDto;
import com.platform.core.api.dto.ReportDtos.ReportObligationUpdateRequest;
import com.platform.core.api.dto.ReportDtos.ReportRunCancelRequest;
import com.platform.core.api.dto.ReportDtos.ReportRunCreateRequest;
import com.platform.core.api.dto.ReportDtos.ReportRunDto;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.reporting.ReportArtifact;
import com.platform.core.domain.reporting.ReportDefinition;
import com.platform.core.domain.reporting.ReportObligation;
import com.platform.core.domain.reporting.ReportRun;
import com.platform.core.domain.reporting.ReportingService;
import com.platform.core.domain.reporting.ReportingService.ReportRunExecution;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Platform_17 §119.12 OP-RPT-* operational reporting definitions, obligations, runs, and PDF/CSV artifact downloads.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class ReportingController {

    private final ReportingService reporting;

    public ReportingController(ReportingService reporting) {
        this.reporting = reporting;
    }

    @PostMapping("/report-definitions")
    public ResponseEntity<ReportDefinitionDto> createDefinition(
            @PathVariable UUID tenantId,
            @RequestBody ReportDefinitionCreateRequest req
    ) {
        ReportDefinition def = reporting.createDefinition(
                tenantId, req.name(), req.type(), req.scope(), req.periodSpec(), req.format(), req.brandingRef());
        return ResponseEntity.status(201).eTag("\"" + def.version() + "\"").body(toDefDto(def));
    }

    @GetMapping("/report-definitions")
    public PageResult<ReportDefinitionDto> listDefinitions(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer page
    ) {
        int normLimit = PageResult.normalizeLimit(limit);
        int normPage = PageResult.normalizePage(page == null ? 1 : page);
        List<ReportDefinitionDto> items = reporting.listDefinitions(tenantId, normLimit, normPage)
                .stream().map(ReportingController::toDefDto).toList();
        return new PageResult<>(items, normPage, normLimit, items.size(), items.size() == normLimit);
    }

    @GetMapping("/report-definitions/{reportDefId}")
    public ResponseEntity<ReportDefinitionDto> getDefinition(
            @PathVariable UUID tenantId,
            @PathVariable UUID reportDefId
    ) {
        ReportDefinition def = reporting.getDefinition(tenantId, reportDefId);
        return ResponseEntity.ok().eTag("\"" + def.version() + "\"").body(toDefDto(def));
    }

    @PatchMapping("/report-definitions/{reportDefId}")
    public ResponseEntity<ReportDefinitionDto> updateDefinition(
            @PathVariable UUID tenantId,
            @PathVariable UUID reportDefId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody ReportDefinitionUpdateRequest req
    ) {
        long expected = AlertPolicyController.parseExpectedVersion(
                ifMatch, req.expectedVersion() == null ? 1L : req.expectedVersion());
        ReportDefinition def = reporting.updateDefinition(
                tenantId, reportDefId, expected, req.name(), req.scope(), req.periodSpec(),
                req.format(), req.brandingRef());
        return ResponseEntity.ok().eTag("\"" + def.version() + "\"").body(toDefDto(def));
    }

    @PostMapping("/report-obligations")
    public ResponseEntity<ReportObligationDto> createObligation(
            @PathVariable UUID tenantId,
            @RequestBody ReportObligationCreateRequest req,
            Authentication auth
    ) {
        ReportObligation ob = reporting.createObligation(
                tenantId, req.reportDefId(), req.rrule(), req.timezone(),
                req.recipients(), req.delivery(), actor(auth));
        return ResponseEntity.status(201).eTag("\"" + ob.version() + "\"").body(toObDto(ob));
    }

    @GetMapping("/report-obligations")
    public List<ReportObligationDto> listObligations(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer page
    ) {
        return reporting.listObligations(tenantId, limit, page).stream().map(ReportingController::toObDto).toList();
    }

    @PatchMapping("/report-obligations/{obligationId}")
    public ResponseEntity<ReportObligationDto> updateObligation(
            @PathVariable UUID tenantId,
            @PathVariable UUID obligationId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody ReportObligationUpdateRequest req
    ) {
        long expected = AlertPolicyController.parseExpectedVersion(
                ifMatch, req.expectedVersion() == null ? 1L : req.expectedVersion());
        ReportObligation ob = reporting.updateObligation(
                tenantId, obligationId, expected, req.rrule(), req.timezone(), req.recipients(), req.delivery());
        return ResponseEntity.ok().eTag("\"" + ob.version() + "\"").body(toObDto(ob));
    }

    @PostMapping("/report-obligations/{obligationId}:pause")
    public ResponseEntity<ReportObligationDto> pauseObligation(
            @PathVariable UUID tenantId,
            @PathVariable UUID obligationId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch
    ) {
        ReportObligation ob = reporting.transitionObligation(
                tenantId, obligationId, AlertPolicyController.parseExpectedVersion(ifMatch, 1L), "PAUSED");
        return ResponseEntity.ok().eTag("\"" + ob.version() + "\"").body(toObDto(ob));
    }

    @PostMapping("/report-obligations/{obligationId}:resume")
    public ResponseEntity<ReportObligationDto> resumeObligation(
            @PathVariable UUID tenantId,
            @PathVariable UUID obligationId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch
    ) {
        ReportObligation ob = reporting.transitionObligation(
                tenantId, obligationId, AlertPolicyController.parseExpectedVersion(ifMatch, 1L), "ACTIVE");
        return ResponseEntity.ok().eTag("\"" + ob.version() + "\"").body(toObDto(ob));
    }

    @PostMapping("/report-obligations/{obligationId}:cancel")
    public ResponseEntity<ReportObligationDto> cancelObligation(
            @PathVariable UUID tenantId,
            @PathVariable UUID obligationId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch
    ) {
        ReportObligation ob = reporting.transitionObligation(
                tenantId, obligationId, AlertPolicyController.parseExpectedVersion(ifMatch, 1L), "CANCELLED");
        return ResponseEntity.ok().eTag("\"" + ob.version() + "\"").body(toObDto(ob));
    }

    @PostMapping("/report-runs")
    public ResponseEntity<ReportRunDto> createRun(
            @PathVariable UUID tenantId,
            @RequestBody ReportRunCreateRequest req,
            Authentication auth
    ) {
        if (req.definitionId() == null) {
            throw new DomainException("VALIDATION_FAILED", "definitionId is required");
        }
        ReportRunExecution exec = reporting.executeRun(
                tenantId,
                req.definitionId(),
                req.version(),
                parseOptionalTs(req.from(), "from"),
                parseOptionalTs(req.to(), "to"),
                req.siteId(),
                req.groupId(),
                req.domain(),
                actor(auth)
        );
        return ResponseEntity.accepted()
                .eTag("\"" + exec.run().version() + "\"")
                .body(toRunDto(exec.run(), exec.artifact()));
    }

    @GetMapping("/report-runs")
    public List<ReportRunDto> listRuns(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) UUID definition_id,
            @RequestParam(required = false) UUID obligation_id,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer page
    ) {
        return reporting.listRuns(
                        tenantId,
                        definition_id,
                        obligation_id,
                        state,
                        parseOptionalTs(from, "from"),
                        parseOptionalTs(to, "to"),
                        limit,
                        page)
                .stream()
                .map(r -> toRunDto(r, null))
                .toList();
    }

    @GetMapping("/report-runs/{runId}")
    public ResponseEntity<ReportRunDto> getRun(@PathVariable UUID tenantId, @PathVariable UUID runId) {
        ReportRunExecution exec = reporting.getRun(tenantId, runId);
        return ResponseEntity.ok()
                .eTag("\"" + exec.run().version() + "\"")
                .body(toRunDto(exec.run(), exec.artifact()));
    }

    @PostMapping("/report-runs/{runId}:cancel")
    public ResponseEntity<ReportRunDto> cancelRun(
            @PathVariable UUID tenantId,
            @PathVariable UUID runId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) ReportRunCancelRequest req
    ) {
        long expected = AlertPolicyController.parseExpectedVersion(
                ifMatch, req == null || req.expectedVersion() == null ? 1L : req.expectedVersion());
        ReportRun run = reporting.cancelRun(tenantId, runId, expected, req == null ? null : req.reason());
        return ResponseEntity.accepted().eTag("\"" + run.version() + "\"").body(toRunDto(run, null));
    }

    @GetMapping("/report-runs/{runId}/artifact")
    public ResponseEntity<byte[]> downloadArtifact(@PathVariable UUID tenantId, @PathVariable UUID runId) {
        ReportArtifact art = reporting.downloadArtifact(tenantId, runId);
        boolean isCsv = "CSV".equals(art.format());
        MediaType mediaType = isCsv ? MediaType.parseMediaType("text/csv; charset=utf-8") : MediaType.APPLICATION_PDF;
        String filename = "amrudai-report-" + runId + (isCsv ? ".csv" : ".pdf");
        return ResponseEntity.ok()
                .contentType(mediaType)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString())
                .header("X-Content-SHA256", ReportingService.hex(art.checksum()))
                .body(art.payloadBytes());
    }

    @PostMapping("/report-runs/{runId}/artifact:revoke")
    public ReportArtifactSummaryDto revokeArtifact(@PathVariable UUID tenantId, @PathVariable UUID runId) {
        ReportArtifact art = reporting.revokeArtifact(tenantId, runId);
        return new ReportArtifactSummaryDto(
                art.artifactId().toString(),
                art.format(),
                ReportingService.hex(art.checksum()),
                art.sizeBytes(),
                art.state(),
                art.expiresAt().toString()
        );
    }

    private static Instant parseOptionalTs(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (RuntimeException ex) {
            throw new DomainException("VALIDATION_FAILED", field + " must be an ISO-8601 timestamp");
        }
    }

    private static String actor(Authentication auth) {
        return auth == null ? "system" : auth.getName();
    }

    private static ReportDefinitionDto toDefDto(ReportDefinition d) {
        return new ReportDefinitionDto(
                d.reportDefId().toString(),
                d.tenantId().toString(),
                d.name(),
                d.type(),
                d.scope(),
                d.periodSpec(),
                d.format(),
                d.brandingRef(),
                d.currentVersionNo(),
                d.version(),
                d.createdAt().toString(),
                d.updatedAt().toString()
        );
    }

    private static ReportObligationDto toObDto(ReportObligation o) {
        return new ReportObligationDto(
                o.obligationId().toString(),
                o.tenantId().toString(),
                o.reportDefId().toString(),
                o.rrule(),
                o.timezone(),
                o.recipients(),
                o.delivery(),
                o.state(),
                o.ownerPrincipal(),
                o.version(),
                o.createdAt().toString(),
                o.updatedAt().toString()
        );
    }

    private static ReportRunDto toRunDto(ReportRun r, ReportArtifact a) {
        ReportArtifactSummaryDto artDto = a == null ? null : new ReportArtifactSummaryDto(
                a.artifactId().toString(),
                a.format(),
                ReportingService.hex(a.checksum()),
                a.sizeBytes(),
                a.state(),
                a.expiresAt().toString()
        );
        return new ReportRunDto(
                r.runId().toString(),
                r.tenantId().toString(),
                r.reportDefId().toString(),
                r.definitionVersionNo(),
                r.obligationId() == null ? null : r.obligationId().toString(),
                r.plannedAt() == null ? null : r.plannedAt().toString(),
                r.requestedBy(),
                r.state(),
                r.quality(),
                r.failureCode(),
                r.version(),
                r.createdAt().toString(),
                r.updatedAt().toString(),
                artDto
        );
    }
}
