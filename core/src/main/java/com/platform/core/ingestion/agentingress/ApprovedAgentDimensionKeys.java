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

    /** Existing producer compatibility is metric-specific; generic keys stay denied. */
    public static boolean isApproved(String metricKey, String key) {
        if (isApproved(key)) {
            return true;
        }
        if (metricKey == null || key == null) {
            return false;
        }
        return switch (metricKey.trim()) {
            case "system.disk.collection.invalid_rows", "system.network.collection.invalid_rows",
                    "system.disk.collection.truncated_devices", "system.network.collection.truncated_interfaces" ->
                    "quality".equals(key.trim());
            case "system.os.id" -> "id".equals(key.trim());
            case "system.os.version" -> "version".equals(key.trim());
            case "system.os.pretty_name" -> "name".equals(key.trim());
            case "system.kernel.release" -> "release".equals(key.trim());
            case "system.kernel.sysname" -> "sysname".equals(key.trim());
            case "system.kernel.machine" -> "machine".equals(key.trim());
            default -> false;
        };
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
