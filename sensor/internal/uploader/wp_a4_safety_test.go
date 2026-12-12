package uploader

import (
	"context"
	"fmt"
	"testing"
	"time"

	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/spool"
)

// WP-A4 / AVL-02F safety characterization only. Irreparable-rejection recovery
// is blocked; this suite never skips or abandons a pending batch.
func TestWpA4UnacceptedBatchCustodyAndVisibility(t *testing.T) {
	cases := []struct {
		name string
		reply func(coreclient.Batch) (coreclient.UploadAck, error)
		state State
		code ErrorCode
	}{
		{"permanent-rejection", func(_ coreclient.Batch) (coreclient.UploadAck, error) {
			return coreclient.UploadAck{}, &coreclient.Error{Code: coreclient.CodeProtocol}
		}, StateDegraded, CodeTransport},
		{"cannot-settle", func(_ coreclient.Batch) (coreclient.UploadAck, error) {
			return coreclient.UploadAck{}, transientErr{}
		}, StateCoreUnavailable, CodeTransport},
		{"missing-ack", func(_ coreclient.Batch) (coreclient.UploadAck, error) {
			return coreclient.UploadAck{}, &coreclient.Error{Code: coreclient.CodeAckContractMissing}
		}, StateAckContractUnavailable, CodeAckContractUnavailable},
		{"partial-ack", func(b coreclient.Batch) (coreclient.UploadAck, error) {
			v := b.FirstSequence
			return coreclient.UploadAck{Status: "ACCEPTED", SensorIdentity: b.SensorID, AcceptedThroughSequence: &v}, nil
		}, StateDegraded, CodeAckInvalid},
		{"over-ack", func(b coreclient.Batch) (coreclient.UploadAck, error) {
			v := b.LastSequence + 1
			return coreclient.UploadAck{Status: "ACCEPTED", SensorIdentity: b.SensorID, AcceptedThroughSequence: &v}, nil
		}, StateDegraded, CodeAckInvalid},
		{"wrong-sensor", func(b coreclient.Batch) (coreclient.UploadAck, error) {
			v := b.LastSequence
			return coreclient.UploadAck{Status: "ACCEPTED", SensorIdentity: "different-sensor", AcceptedThroughSequence: &v}, nil
		}, StateDegraded, CodeAckInvalid},
		{"rejected-status", func(b coreclient.Batch) (coreclient.UploadAck, error) {
			v := b.LastSequence
			return coreclient.UploadAck{Status: "REJECTED", SensorIdentity: b.SensorID, AcceptedThroughSequence: &v}, nil
		}, StateDegraded, CodeAckInvalid},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			dir := t.TempDir()
			sp, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1024})
			if err != nil {
				t.Fatal(err)
			}
			defer func() { _ = sp.Close() }()
			appendRecord := func(s *spool.DiskSpool, n int) {
				t.Helper()
				if _, err := s.Append(spool.AppendRequest{Class: spool.ClassMetric, Type: "m",
					Payload: []byte(fmt.Sprintf(`{"n":%d}`, n)), CreatedAt: time.Now()}); err != nil {
					t.Fatal(err)
				}
			}
			appendRecord(sp, 1)
			config := cfg()
			config.StreamID = sp.StreamID()
			config.MaxAttempts = 1
			var frozen coreclient.Batch
			tr := &fakeTransport{fn: func(call int, b coreclient.Batch) (coreclient.UploadAck, error) {
				if call == 1 {
					v := b.LastSequence
					return coreclient.UploadAck{Status: "ACCEPTED", SensorIdentity: b.SensorID, AcceptedThroughSequence: &v}, nil
				}
				if call == 2 {
					frozen = b
				} else if b.FirstSequence != frozen.FirstSequence || b.LastSequence != frozen.LastSequence ||
					b.BatchID != frozen.BatchID || b.Checksum != frozen.Checksum || b.BootEpoch != frozen.BootEpoch {
					t.Fatalf("unaccepted frozen batch changed: before=%+v after=%+v", frozen, b)
				}
				return tc.reply(b)
			}}
			u, err := New(config, sp, tr)
			if err != nil {
				t.Fatal(err)
			}
			ok, err := u.RunOnce(context.Background())
			if !ok || err != nil {
				t.Fatalf("accepted prefix control: ok=%v err=%v", ok, err)
			}
			appendRecord(sp, 2)
			appendRecord(sp, 3)
			ok, err = u.RunOnce(context.Background())
			if ok || !isCode(err, tc.code) {
				t.Fatalf("failure must be visible and not ACK: ok=%v err=%v", ok, err)
			}
			if frozen.FirstSequence != 2 || frozen.LastSequence != 3 {
				t.Fatalf("wrong fixture window: %+v", frozen)
			}
			view, err := u.Snapshot()
			if err != nil || view.State != tc.state || view.LastErrorCode != tc.code ||
				view.AcknowledgedThrough != 1 || view.BacklogRecords != 2 {
				t.Fatalf("failure visibility/ACK/backlog: %+v err=%v", view, err)
			}
			stats, err := sp.Stats()
			if err != nil || stats.AckedThrough != 1 || stats.RecordCount != 2 {
				t.Fatalf("durable custody before restart: %+v err=%v", stats, err)
			}
			appendRecord(sp, 4)
			if err := sp.Close(); err != nil {
				t.Fatal(err)
			}
			reopened, err := spool.Open(spool.Config{Dir: dir, MaxRecordBytes: 1024})
			if err != nil {
				t.Fatal(err)
			}
			defer func() { _ = reopened.Close() }()
			config.StreamID = reopened.StreamID()
			u2, err := New(config, reopened, tr)
			if err != nil {
				t.Fatal(err)
			}
			ok, err = u2.RunOnce(context.Background())
			if ok || !isCode(err, tc.code) || tr.calls != 3 {
				t.Fatalf("blocked replay: ok=%v err=%v calls=%d", ok, err, tr.calls)
			}
			stats, err = reopened.Stats()
			if err != nil || stats.AckedThrough != 1 || stats.RecordCount != 3 {
				t.Fatalf("durable custody after restart: %+v err=%v", stats, err)
			}
			window, err := reopened.ReadOrReserveOutboundBatch(10, 1024)
			if err != nil || window.FirstSequence != 2 || window.LastSequence != 3 || len(window.Records) != 2 {
				t.Fatalf("frozen range not retained: %+v err=%v", window, err)
			}
			for i, record := range window.Records {
				if string(record.Payload) != fmt.Sprintf(`{"n":%d}`, i+2) {
					t.Fatalf("retained payload differs: %q", record.Payload)
				}
			}
		})
	}
}
