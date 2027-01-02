package com.platform.core.telemetry.read;

/**
 * One Top Talkers row. Byte, packet and flow totals stay decimal strings so the full
 * UInt64 range survives JSON clients.
 */
public record FlowTalkerRow(
        String key,
        String srcIp,
        String dstIp,
        Integer srcPort,
        Integer dstPort,
        Integer proto,
        String observedBytes,
        String observedPackets,
        String flowCount
) {
}
