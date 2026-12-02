package com.platform.core.ingestion.agentingress;

import java.util.Locale;
import java.util.Set;

/**
 * Allowlisted Agent observation dimension keys for DEF-LNX-016 Core persistence.
 * Unapproved keys are rejected fail-closed (cardinality / identity safety).
 * Label-scoped query selectors remain CORE-X-024 HOLD.
 */
public final class ApprovedAgentDimensionKeys {

    private static final Set<String> EXACT = Set.of(
            "interface",
            "device",
            "mount",
            "fstype",
            "zone",
            "resource",
            "scope",
            "state",
            "core",
            "cpu"
    );

    private ApprovedAgentDimensionKeys() {
    }

    public static boolean isApproved(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String trimmed = key.trim();
        if (EXACT.contains(trimmed)) {
            return true;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return lower.startsWith("os.");
    }
}
