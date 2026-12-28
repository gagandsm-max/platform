package com.platform.core.telemetry.read;

/**
 * Aggregated talker summary from {@code platform.flow_record}.
 * Keeps observed counters distinct from sampling-extrapolated estimated counters.
 */
public record FlowTopTalkerRow(
        String ip,
        long observedBytes,
        long txBytes,
        long rxBytes,
        long observedPackets,
        long flowCount,
        Long estimatedBytes,
        Long estimatedPackets,
        boolean hasSampledKnown,
        boolean hasSampledUnknown
) {
}
