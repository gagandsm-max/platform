package com.platform.core.domain.alert;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.platform.core.domain.health.CollectorHealthAssessment;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Frozen AlertPolicyDefinitionV1 contract (Platform_17 §15.2) and evaluation value types
 * for deterministic policy evaluation under Platform_22 §4–6.
 */
@JsonIgnoreProperties(ignoreUnknown = false)
@JsonInclude(JsonInclude.Include.NON_NULL)
record AlertPolicyDefinitionJsonEnvelope(
        @JsonProperty("schema_version") String schemaVersion,
        @JsonProperty("subject_selector") SubjectSelectorV1 subjectSelector,
        @JsonProperty("evidence_class") String evidenceClass,
        @JsonProperty("root_condition") ThresholdExprV1 rootCondition,
        @JsonProperty("recovery_condition") ThresholdExprV1 recoveryCondition,
        @JsonProperty("severity_mapping") SeverityMappingV1 severityMapping,
        @JsonProperty("evaluation_cadence") EvaluationCadenceV1 evaluationCadence,
        @JsonProperty("evidence_contract_ref") String evidenceContractRef,
        Map<String, Object> metadata,
        @JsonProperty("business_calendar_ref") Object forbiddenBusinessCalendarRef
) {
}

public record AlertPolicyDefinitionV1(
        @JsonProperty("schema_version") String schemaVersion,
        @JsonProperty("subject_selector") SubjectSelectorV1 subjectSelector,
        @JsonProperty("evidence_class") String evidenceClass,
        @JsonProperty("root_condition") ThresholdExprV1 rootCondition,
        @JsonProperty("recovery_condition") ThresholdExprV1 recoveryCondition,
        @JsonProperty("severity_mapping") SeverityMappingV1 severityMapping,
        @JsonProperty("evaluation_cadence") EvaluationCadenceV1 evaluationCadence,
        @JsonProperty("evidence_contract_ref") String evidenceContractRef,
        Map<String, Object> metadata
) {
}

@JsonIgnoreProperties(ignoreUnknown = false)
record SubjectSelectorJson(
        @JsonProperty("scope_kind") String scopeKind,
        @JsonProperty("scope_id") UUID scopeId,
        @JsonProperty("metric_ref") String metricRef,
        @JsonProperty("monitor_ref") String monitorRef,
        @JsonProperty("include_descendants") boolean includeDescendants
) {
}
