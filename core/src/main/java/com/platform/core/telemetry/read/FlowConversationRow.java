package com.platform.core.telemetry.read;

/**
 * Aggregated 5-tuple conversation summary from {@code platform.flow_record}.
 * Keeps observed counters distinct from sampling-extrapolated estimated counters.
 */
public record FlowConversationRow(
        String srcIp,
        String dstIp,
        int srcPort,
        int dstPort,
        int proto,
        String protocol,
        long observedBytes,
        long observedPackets,
        long flowCount,
        Long estimatedBytes,
        Long estimatedPackets,
        boolean hasSampledKnown,
        boolean hasSampledUnknown
) {
}
