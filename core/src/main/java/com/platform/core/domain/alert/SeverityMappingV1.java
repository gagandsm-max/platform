package com.platform.core.domain.alert;

import com.fasterxml.jackson.annotation.JsonProperty;

public record SeverityMappingV1(
        @JsonProperty("on_true") String onTrue,
        @JsonProperty("on_false") String onFalse,
        @JsonProperty("on_unknown") String onUnknown
) {
}
