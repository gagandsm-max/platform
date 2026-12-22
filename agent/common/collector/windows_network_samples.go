package collector

import "platform/agent/common/telemetry"

type interfaceFacts struct {
	id, name                                                     string
	rxBytes, txBytes, rxErrors, txErrors, rxDiscards, txDiscards uint64
}

// windowsNetworkSamples is the pure conversion boundary for bounded native
// interface facts. Native enumeration, limits and syscall lifetimes stay in the
// Windows-only provider. The conversion is executable in source-only fixtures.
func windowsNetworkSamples(interfaces []interfaceFacts) []telemetry.Sample {
	out := make([]telemetry.Sample, 0, len(interfaces)*6)
	add := func(key string, value uint64, unit string, labels map[string]string) {
		out = append(out, telemetry.Sample{MetricKey: key, Counter64: &value, Unit: unit, Labels: labels})
	}
	for _, n := range interfaces {
		labels := map[string]string{"interface": n.name, "device": n.id}
		add("system.network.rx.bytes", n.rxBytes, "bytes", labels)
		add("system.network.tx.bytes", n.txBytes, "bytes", labels)
		add("system.network.rx.errors", n.rxErrors, "count", labels)
		add("system.network.tx.errors", n.txErrors, "count", labels)
		add("system.network.rx.dropped", n.rxDiscards, "count", labels)
		add("system.network.tx.dropped", n.txDiscards, "count", labels)
	}
	return out
}

func windowsVolumeLabels(id, mount string) map[string]string {
	return map[string]string{"mount": mount, "device": id}
}

// windowsTickCount64 decodes the native return words without truncating x86 uptime.
func windowsTickCount64(low, high uintptr, pointerBits int) uint64 {
	if pointerBits == 32 {
		return uint64(uint32(high))<<32 | uint64(uint32(low))
	}
	return uint64(low)
}
