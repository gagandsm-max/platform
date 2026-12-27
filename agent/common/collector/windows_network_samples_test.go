package collector

import (
	"encoding/json"
	"math"
	"platform/agent/common/identity"
	"platform/agent/common/telemetry"
	"strconv"
	"testing"
	"time"
)

func TestWindowsNetworkSamplesPreserveExactCounter64Wire(t *testing.T) {
	facts := []interfaceFacts{{id: "{fixture-native-guid}", name: "Ethernet", rxBytes: 9007199254740993, txBytes: math.MaxUint64, rxErrors: 0, txErrors: 4294967295, rxDiscards: 17, txDiscards: 9007199254740995}}
	want := map[string]uint64{"system.network.rx.bytes": 9007199254740993, "system.network.tx.bytes": math.MaxUint64, "system.network.rx.errors": 0, "system.network.tx.errors": 4294967295, "system.network.rx.dropped": 17, "system.network.tx.dropped": 9007199254740995}
	samples := windowsNetworkSamples(facts)
	if len(samples) != len(want) {
		t.Fatalf("got%d samples,want%d", len(samples), len(want))
	}
	ident := &identity.AgentIdentity{AgentID: "agent-fixture", TenantID: "tenant-fixture", HostID: "host-fixture"}
	for _, sample := range samples {
		exact, ok := want[sample.MetricKey]
		if !ok {
			t.Fatalf("unexpected metric:%s", sample.MetricKey)
		}
		if sample.Counter64 == nil || *sample.Counter64 != exact || sample.Value != 0 {
			t.Errorf("%s notexactCounter64: %+v,want%d", sample.MetricKey, sample, exact)
			continue
		}
		observation, err := telemetry.Normalize(ident, "windows_network", time.Unix(1, 0), sample)
		if err != nil {
			t.Fatal(err)
		}
		raw, err := json.Marshal(observation)
		if err != nil {
			t.Fatal(err)
		}
		var wire map[string]json.RawMessage
		if err := json.Unmarshal(raw, &wire); err != nil {
			t.Fatal(err)
		}
		var counter string
		if err := json.Unmarshal(wire["counterValue"], &counter); err != nil || counter != strconv.FormatUint(exact, 10) {
			t.Fatalf("wrongwirecounter:%s", raw)
		}
		if _, numeric := wire["value"]; numeric {
			t.Fatalf("counteralsohasnumericvalue:%s", raw)
		}
	}
}

func TestWindowsScalarDimensionsUseCanonicalDeviceIdentity(t *testing.T) {
	mount := `C:\Mounted\Data\`
	labels := windowsVolumeLabels(`\\?\Volume{native-volume-guid}\`, mount)
	if len(labels) != 2 || labels["device"] != `\\?\Volume{native-volume-guid}\` || labels["mount"] != mount {
		t.Errorf("noncanonical volume dimensions:%v", labels)
	}
	samples := windowsNetworkSamples([]interfaceFacts{{id: "{native-interface-guid}", name: "Ethernet"}})
	for _, s := range samples {
		if len(s.Labels) != 2 || s.Labels["device"] != "{native-interface-guid}" || s.Labels["interface"] != "Ethernet" {
			t.Errorf("noncanonical NIC dimensions:%v", s.Labels)
		}
	}
}

func TestWindowsTickCount64PreservesX86HighReturnWord(t *testing.T) {
	cases := []struct {
		name      string
		low, high uintptr
		bits      int
		want      uint64
	}{
		{"x86-after-49-days", 1234, 1, 32, 4294968530},
		{"x86-boundary", 0, 1, 32, 4294967296},
		{"x86-low-only", 1234, 0, 32, 1234},
		{"native-word", 1234, 99, 64, 1234},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if got := windowsTickCount64(c.low, c.high, c.bits); got != c.want {
				t.Fatalf("uptime milliseconds got %d, want %d", got, c.want)
			}
		})
	}
}
