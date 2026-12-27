package com.platform.core.domain.alert;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

public record SubjectSelectorV1(
        @JsonProperty("scope_kind") String scopeKind,
        @JsonProperty("scope_id") UUID scopeId,
        @JsonProperty("metric_ref") String metricRef,
        @JsonProperty("monitor_ref") String monitorRef,
        @JsonProperty("include_descendants") boolean includeDescendants
) {
}
