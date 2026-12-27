package typedwire

import (
	"encoding/json"
	"fmt"
	"platform/sensor/internal/spool"
	"strings"
	"testing"
	"time"
)

func TestWireUpperBoundUsesActualRecordAndMaximalMetadata(t *testing.T) {
	for _, class := range []spool.RecordClass{spool.ClassFlow, spool.ClassSyslog} {
		req := spool.AppendRequest{Class: class, Type: "type\"\n", Payload: []byte{0, 255, 1}, CreatedAt: time.Now()}
		maximum, err := MaximumRecordSize(req)
		if err != nil {
			t.Fatal(err)
		}
		for _, seq := range []uint64{1, spool.MaxSafeSequence} {
			for _, at := range []time.Time{time.Date(1, 1, 1, 0, 0, 0, 0, time.UTC), time.Date(9999, 12, 31, 23, 59, 59, 999999999, time.UTC), time.Now().In(time.FixedZone("offset", -3600))} {
				rec := spool.Record{SchemaVersion: 1, Sequence: seq, ID: fmt.Sprintf("rec-%020d-%s", seq, strings.Repeat("f", 16)), Class: class, Type: req.Type, CreatedAt: at.UTC(), ContentLength: len(req.Payload), Checksum: strings.Repeat("f", 64), Payload: req.Payload}
				wire, err := json.Marshal(rec)
				if err != nil {
					t.Fatal(err)
				}
				if len(wire) > maximum {
					t.Fatalf("wire=%d maximum=%d", len(wire), maximum)
				}
				if seq == spool.MaxSafeSequence && at.Year() == 9999 && len(wire) != maximum {
					t.Fatal("maximal metadata must achieve exact bound")
				}
			}
		}
	}
	if _, err := MaximumRecordSize(spool.AppendRequest{CreatedAt: time.Date(10000, 1, 1, 0, 0, 0, 0, time.UTC)}); err == nil {
		t.Fatal("unencodable timestamp must refuse")
	}
}
