package spool

import (
	"os"
	"path/filepath"
	"testing"
)

func reopen(t *testing.T, s *DiskSpool) *DiskSpool {
	t.Helper()
	r, err := Open(Config{Dir: s.dir, MaxRecordBytes: 1024})
	if err != nil {
		t.Fatal(err)
	}
	r.space = s.space
	return r
}

func TestBindOwnerSameIdentityKeepsQueue(t *testing.T) {
	s := openTest(t, 1024)
	if r, err := s.BindOwner("a"); err != nil || r.Retired {
		t.Fatal(r, err)
	}
	add(t, s, `{"sensorId":"a","source":"text"}`)
	stream := s.StreamID()
	s = reopen(t, s)
	if r, err := s.BindOwner("a"); err != nil || r.Retired || s.StreamID() != stream {
		t.Fatal(r, err)
	}
	if st, _ := s.Stats(); st.RecordCount != 1 {
		t.Fatal("queue lost")
	}
}

func TestBindOwnerRetiresDrainedStream(t *testing.T) {
	s := openTest(t, 1024)
	_, _ = s.BindOwner("a")
	add(t, s, `{}`)
	if err := s.AcknowledgeThrough(1); err != nil {
		t.Fatal(err)
	}
	stream := s.StreamID()
	r, err := s.BindOwner("b")
	if err != nil || !r.Retired || r.Records != 0 || s.StreamID() == stream {
		t.Fatal(r, err)
	}
	if rec := add(t, s, `{}`); rec.Sequence != 1 {
		t.Fatalf("sequence %d", rec.Sequence)
	}
}

func TestBindOwnerDetectsForeignRecordWithoutOwnerFile(t *testing.T) {
	for _, payload := range []string{`{"sensorId":"old"}`, `{"source":{"sensorId":"old"}}`} {
		s := openTest(t, 1024)
		add(t, s, `{"noId":true}`)
		add(t, s, payload)
		if _, err := s.ReadOrReserveOutboundBatch(1, 1024); err != nil {
			t.Fatal(err)
		}
		r, err := s.BindOwner("new")
		if err != nil || !r.Retired || r.Records != 2 || r.PreviousSensorID != "old" {
			t.Fatal(r, err)
		}
		add(t, s, `{"sensorId":"new"}`)
		b, err := s.ReadOrReserveOutboundBatch(10, 4096)
		if err != nil || b.FirstSequence != 1 || len(b.Records) != 1 {
			t.Fatal(b, err)
		}
	}
}

func TestBindOwnerResumesInterruptedRetirement(t *testing.T) {
	for _, stage := range []string{"journal", "partial", "moved"} {
		s := openTest(t, 1024)
		add(t, s, `{}`)
		add(t, s, `{}`)
		old := s.StreamID()
		if err := writeOwner(s.dir, spoolOwner{SensorID: "a", RetiringStream: old, RetiringReason: "owner_changed"}); err != nil {
			t.Fatal(err)
		}
		target := filepath.Join(s.quarantineDir, supersededPrefix+old)
		_ = os.MkdirAll(target, 0750)
		switch stage {
		case "partial":
			_ = os.Rename(filepath.Join(s.dir, recordFileName(1)), filepath.Join(target, recordFileName(1)))
		case "moved":
			if err := s.moveStreamLocked(target, nil); err != nil {
				t.Fatal(err)
			}
		}
		s = reopen(t, s)
		r, err := s.BindOwner("b")
		if err != nil || !r.Retired || r.Records != 2 || s.StreamID() == old {
			t.Fatal(stage, r, err)
		}
		if rec := add(t, s, `{}`); rec.Sequence != 1 {
			t.Fatal(stage, rec.Sequence)
		}
		if r, err := reopen(t, s).BindOwner("b"); err != nil || r.Retired {
			t.Fatal(stage, r, err)
		}
	}
}

func TestBindOwnerFailsClosedOnCorruptOwner(t *testing.T) {
	s := openTest(t, 1024)
	_ = os.WriteFile(ownerPath(s.dir), []byte("{"), 0600)
	if _, err := s.BindOwner("a"); CodeOf(err) != CodeCorruption {
		t.Fatal(err)
	}
}
