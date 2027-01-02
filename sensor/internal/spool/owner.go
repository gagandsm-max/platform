package spool

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

const (
	ownerFileName         = "spool-owner.json"
	supersededPrefix      = "superseded-"
	supersededManifest    = "manifest.json"
	unknownOwner          = "unknown"
	maxLoggedRecordTypes  = 8
	CodeOwnerSuperseded   = "SPOOL_OWNER_SUPERSEDED"
	ownerDispositionValue = "quarantined_not_uploaded"
)

// spoolOwner binds the spool stream to one enrolled Sensor ID. Core keys its
// sequence watermark by Sensor and stream and requires a new pair to start at 1.
type spoolOwner struct {
	SensorID string `json:"sensorId"`
	// RetiringStream is the journal for an interrupted retirement.
	RetiringStream string `json:"retiringStream,omitempty"`
	RetiringReason string `json:"retiringReason,omitempty"`
}

// OwnerRetirement describes a superseded stream moved to quarantine.
type OwnerRetirement struct {
	Retired          bool
	PreviousSensorID string
	PreviousStreamID string
	StreamID         string
	QuarantineDir    string
	Records          int
	RecordTypes      map[string]int
	Reason           string
	RetiredAt        time.Time
}

func ownerPath(dir string) string { return filepath.Join(dir, ownerFileName) }

func readOwner(dir string) (spoolOwner, bool, error) {
	path := ownerPath(dir)
	info, err := os.Lstat(path)
	if os.IsNotExist(err) {
		return spoolOwner{}, false, nil
	}
	if err != nil {
		return spoolOwner{}, false, newError(CodeIO, "failed to inspect spool owner", err)
	}
	if !info.Mode().IsRegular() || info.Size() > 4096 {
		return spoolOwner{}, false, newError(CodeCorruption, "spool owner file is invalid", nil)
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return spoolOwner{}, false, newError(CodeIO, "failed to read spool owner", err)
	}
	var o spoolOwner
	if err := json.Unmarshal(raw, &o); err != nil || o.SensorID == "" {
		return spoolOwner{}, false, newError(CodeCorruption, "spool owner file is malformed", err)
	}
	if o.RetiringStream != "" && (!strings.HasPrefix(o.RetiringStream, "stream-") || filepath.Base(o.RetiringStream) != o.RetiringStream) {
		return spoolOwner{}, false, newError(CodeCorruption, "spool owner journal is malformed", nil)
	}
	return o, true, nil
}

func writeOwner(dir string, o spoolOwner) error {
	raw, err := json.Marshal(o)
	if err != nil {
		return newError(CodeIO, "failed to encode spool owner", err)
	}
	return atomicWriteFile(ownerPath(dir), raw, 0640)
}

// RecordOwnerIfUnset durably notes which Sensor ID produced the existing spool
// contents. Call it before enrolling so a crash after enrollment cannot hide
// the change. An empty sensorID marks the contents as belonging to no known
// identity. A spool directory that does not exist yet is left alone.
func RecordOwnerIfUnset(dir, sensorID string) error {
	dir = filepath.Clean(strings.TrimSpace(dir))
	if !filepath.IsAbs(dir) {
		return newError(CodeInvalidConfig, "spool directory must be absolute", nil)
	}
	if _, err := os.Lstat(filepath.Join(dir, streamIDFileName)); os.IsNotExist(err) {
		return nil
	} else if err != nil {
		return newError(CodeIO, "failed to inspect spool stream identity", err)
	}
	if _, ok, err := readOwner(dir); err != nil || ok {
		return err
	}
	if sensorID == "" {
		sensorID = unknownOwner
	}
	return writeOwner(dir, spoolOwner{SensorID: sensorID})
}

func claimedSensorID(payload []byte) string {
	var claim struct {
		SensorID json.RawMessage `json:"sensorId"`
		Source   json.RawMessage `json:"source"`
	}
	if json.Unmarshal(payload, &claim) != nil {
		return ""
	}
	var id string
	if json.Unmarshal(claim.SensorID, &id) == nil && strings.TrimSpace(id) != "" {
		return strings.TrimSpace(id)
	}
	var source struct {
		SensorID string `json:"sensorId"`
	}
	if json.Unmarshal(claim.Source, &source) == nil {
		return strings.TrimSpace(source.SensorID)
	}
	return ""
}

// BindOwner ties this spool to sensorID before any producer or uploader runs.
// When the spool was written under another ID, or a pending record claims
// another ID, every pending record of every type, the frozen outbound window,
// the sequence state and the named companion entries move to
// quarantine/superseded-<old stream>. A new stream then starts at sequence 1.
// Moved records are kept on disk and are never uploaded.
func (s *DiskSpool) BindOwner(sensorID string, companions ...string) (OwnerRetirement, error) {
	sensorID = strings.TrimSpace(sensorID)
	if sensorID == "" || len(sensorID) > 256 {
		return OwnerRetirement{}, newError(CodeInvalidConfig, "spool owner is required", nil)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return OwnerRetirement{}, newError(CodeClosed, "spool is closed", nil)
	}
	owner, bound, err := readOwner(s.dir)
	if err != nil {
		return OwnerRetirement{}, err
	}
	if owner.RetiringStream == "" {
		reason, previous := "", owner.SensorID
		if bound && owner.SensorID != sensorID {
			reason = "owner_changed"
		} else {
			seqs, err := s.pendingSequencesLocked()
			if err != nil {
				return OwnerRetirement{}, err
			}
			for _, seq := range seqs {
				rec, err := s.readRecordFileLocked(filepath.Join(s.dir, recordFileName(seq)), seq)
				if err != nil {
					return OwnerRetirement{}, err
				}
				if claimed := claimedSensorID(rec.Payload); claimed != "" && claimed != sensorID {
					reason, previous = "record_identity_mismatch", claimed
					if len(previous) > 256 {
						previous = unknownOwner
					}
					break
				}
			}
		}
		if reason == "" {
			if bound {
				return OwnerRetirement{}, nil
			}
			return OwnerRetirement{}, writeOwner(s.dir, spoolOwner{SensorID: sensorID})
		}
		if s.state.NextSequence == 1 && !s.anyPresentLocked(companions) {
			// Nothing was ever queued, so the unused stream is still valid.
			return OwnerRetirement{}, writeOwner(s.dir, spoolOwner{SensorID: sensorID})
		}
		owner = spoolOwner{SensorID: previous, RetiringStream: s.streamID, RetiringReason: reason}
		if err := writeOwner(s.dir, owner); err != nil {
			return OwnerRetirement{}, err
		}
	}

	target := filepath.Join(s.quarantineDir, supersededPrefix+owner.RetiringStream)
	if err := ensureDirSecure(target, 0750); err != nil {
		return OwnerRetirement{}, err
	}
	if owner.RetiringStream == s.streamID {
		if err := s.moveStreamLocked(target, companions); err != nil {
			return OwnerRetirement{}, err
		}
		s.state = diskState{SchemaVersion: stateSchemaVersion, NextSequence: 1}
		if err := s.persistStateLocked(); err != nil {
			return OwnerRetirement{}, err
		}
		if err := s.loadOrCreateStreamID(); err != nil {
			return OwnerRetirement{}, err
		}
		s.degraded, s.cleanupUnresolved = false, false
	}

	result := OwnerRetirement{
		Retired: true, PreviousSensorID: owner.SensorID, PreviousStreamID: owner.RetiringStream,
		StreamID: s.streamID, QuarantineDir: filepath.Join(quarantineDirName, filepath.Base(target)),
		RecordTypes: map[string]int{}, Reason: owner.RetiringReason, RetiredAt: time.Now().UTC(),
	}
	entries, err := os.ReadDir(target)
	if err != nil {
		return OwnerRetirement{}, newError(CodeIO, "failed to list retired spool", err)
	}
	for _, e := range entries {
		seq, ok := parseRecordFileName(e.Name())
		if !ok {
			continue
		}
		result.Records++
		kind := "unreadable"
		if rec, err := s.readRecordFileLocked(filepath.Join(target, e.Name()), seq); err == nil {
			kind = rec.Type
		}
		result.RecordTypes[kind]++
	}
	manifest, err := json.Marshal(result)
	if err != nil {
		return OwnerRetirement{}, newError(CodeIO, "failed to encode retirement manifest", err)
	}
	if err := atomicWriteFile(filepath.Join(target, supersededManifest), manifest, 0640); err != nil {
		return OwnerRetirement{}, err
	}
	if err := writeOwner(s.dir, spoolOwner{SensorID: sensorID}); err != nil {
		return OwnerRetirement{}, err
	}
	if s.logger != nil {
		s.logger.Warn("Sensor identity changed; records queued under the previous identity were quarantined and will not be uploaded",
			"event_code", CodeOwnerSuperseded,
			"safe_context", map[string]any{
				"spool_type":          string(s.kind),
				"reason":              result.Reason,
				"previous_sensor_id":  result.PreviousSensorID,
				"previous_stream_id":  result.PreviousStreamID,
				"stream_id":           result.StreamID,
				"quarantined_records": result.Records,
				"record_types":        summarizeTypes(result.RecordTypes),
				"quarantine_dir":      result.QuarantineDir,
				"disposition":         ownerDispositionValue,
			})
	}
	return result, nil
}

func (s *DiskSpool) anyPresentLocked(names []string) bool {
	for _, name := range names {
		entries, err := os.ReadDir(filepath.Join(s.dir, name))
		if err == nil && len(entries) > 0 {
			return true
		}
	}
	return false
}

func (s *DiskSpool) moveStreamLocked(target string, companions []string) error {
	entries, err := os.ReadDir(s.dir)
	if err != nil {
		return newError(CodeIO, "failed to list spool records", err)
	}
	names := []string{outboundWindowFileName}
	for _, e := range entries {
		if _, ok := parseRecordFileName(e.Name()); ok {
			names = append(names, e.Name())
		}
	}
	names = append(names, companions...)
	// The stream identity moves last: while it remains, the move is unfinished.
	names = append(names, stateFileName, streamIDFileName)
	for _, name := range names {
		if name == "" || filepath.Base(name) != name {
			return newError(CodeInvalidConfig, "companion entry must be a plain name", nil)
		}
		if name == streamIDFileName {
			if err := syncDir(target); err != nil {
				return err
			}
		}
		if err := os.Rename(filepath.Join(s.dir, name), filepath.Join(target, name)); err != nil && !os.IsNotExist(err) {
			return newError(CodeIO, "failed to move superseded spool entry", err)
		}
	}
	if err := syncDir(target); err != nil {
		return err
	}
	return syncDir(s.dir)
}

func summarizeTypes(types map[string]int) string {
	keys := make([]string, 0, len(types))
	for k := range types {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	var parts []string
	size := 0
	for i, k := range keys {
		part := fmt.Sprintf("%s=%d", k, types[k])
		if i == maxLoggedRecordTypes || size+len(part) > 240 {
			parts = append(parts, "...")
			break
		}
		parts = append(parts, part)
		size += len(part) + 1
	}
	return strings.Join(parts, ",")
}
