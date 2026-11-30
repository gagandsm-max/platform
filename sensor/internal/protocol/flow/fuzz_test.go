package flow

import (
	"net"
	"testing"
	"time"
)

func FuzzParseV5(f *testing.F) {
	parser := DefaultParser()
	transport := TransportProvenance{
		CollectorAddress: net.ParseIP("127.0.0.1"),
		CollectorPort:    2055,
		ReceivedAt:       time.Unix(1763640000, 0).UTC(),
		SensorID:         "sensor-fuzz",
		IngressContext:   "eth0",
	}
	exporter := ExporterProvenance{
		ExporterAddress:  net.ParseIP("10.0.0.1"),
		ExporterPort:     9999,
		ExporterEntityID: "fuzz-exporter",
		RoutingDomain:    "default",
	}

	// Seed with valid 1-record packet
	valid1 := buildV5PacketBytes(5, 1, 10000, 1763640000, 0, 1, 0, 0, 0, nil)
	f.Add(valid1)

	// Seed with valid 2-record packet
	valid2 := buildV5PacketBytes(5, 2, 20000, 1763640000, 0, 10, 1, 2, (0x01<<14)|100, nil)
	f.Add(valid2)

	// Seed with empty, short, and malformed slices
	f.Add([]byte{})
	f.Add([]byte{0x00, 0x05})
	f.Add(make([]byte, 24))
	f.Add(make([]byte, 72))

	f.Fuzz(func(t *testing.T, data []byte) {
		// Datagram size bound to prevent OOM in fuzz engine
		if len(data) > 65535 {
			return
		}

		// Must never panic on any malformed input
		pktV5, err := parser.ParseV5(data, transport, exporter)
		if err == nil && pktV5 != nil {
			// If parsing succeeded, converting to neutral representation must also not panic
			_, _ = pktV5.ToNeutral()
		}

		// Direct Parse to neutral must also never panic
		_, _ = parser.Parse(data, transport, exporter)
	})
}
