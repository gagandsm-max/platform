package spool

import (
	"log/slog"
	"path/filepath"
	"time"
)

// CheckStorageUsage reports filesystem utilisation for health/readiness.
// It is a constant-time inspection of already-known spool state plus capacity:
// closed, degraded, and unresolved acknowledged-file cleanup fail closed with
// stable spool error codes. Capacity values remain truthful when available.
// This path does not scan records, quarantine, reconcile, clear fault latches,
// or latch a persistent integrity fault merely because a capacity query failed.
func (s *DiskSpool) CheckStorageUsage() (float64, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st, spaceErr := s.space(0)
	pct := st.usedPct
	if s.closed {
		return pct, newError(CodeClosed, "spool is closed", nil)
	}
	if s.degraded {
		// Degraded covers IO/cleanup/corruption latches; do not assert a precise
		// corruption cause from health when the latch alone cannot establish it.
		return pct, newError(CodeIO, "spool storage integrity is degraded", nil)
	}
	if s.cleanupUnresolved {
		return pct, newError(CodeIO, "acknowledged spool cleanup remains unresolved", nil)
	}
	return pct, spaceErr
}
func NewDiskSpool(dir string, watermarkPercent int, logger *slog.Logger) (*DiskSpool, error) {
	if watermarkPercent != storageWatermarkPercent {
		return nil, newError(CodeInvalidConfig, "Sensor storage watermark is fixed at 80% and cannot be overridden", nil)
	}
	return Open(Config{Dir: dir, MaxRecordBytes: 1024 * 1024, Logger: logger})
}
func (s *DiskSpool) Write(item *SpoolItem) error {
	if item == nil {
		return newError(CodeInvalidRecord, "spool item is nil", nil)
	}
	_, err := s.Append(AppendRequest{Class: ClassOperational, Type: item.Type, Payload: append([]byte(nil), item.Payload...), CreatedAt: time.Unix(item.Timestamp, 0)})
	return err
}
func (s *DiskSpool) ListPendingFiles(limit int) ([]string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if limit <= 0 {
		return nil, newError(CodeInvalidConfig, "limit must be greater than zero", nil)
	}
	seqs, err := s.pendingSequencesLocked()
	if err != nil {
		return nil, err
	}
	if len(seqs) > limit {
		seqs = seqs[:limit]
	}
	out := make([]string, 0, len(seqs))
	for _, seq := range seqs {
		out = append(out, filepath.Join(s.dir, recordFileName(seq)))
	}
	return out, nil
}
func (s *DiskSpool) Remove(string) error {
	return newError(CodeUnsafeLegacyAPI, "path-based spool deletion is disabled; acknowledge an authoritative sequence watermark instead", nil)
}

// StorageCapacity reports actual physical filesystem occupancy without scanning,
// deleting, reclaiming or acknowledging any spool records. Unknown/integrity-failed
// storage never becomes a positive provisioning observation.
func (s *DiskSpool) StorageCapacity() (totalBytes int64, usedBytes int64, err error) {
    s.mu.Lock()
    defer s.mu.Unlock()
    if s.closed { return 0, 0, newError(CodeClosed, "spool is closed", nil) }
    if s.degraded || s.cleanupUnresolved { return 0, 0, newError(CodeIO, "spool storage integrity is unresolved", nil) }
    st, err := s.space(0)
    if err != nil { return 0, 0, newError(CodeIO, "filesystem capacity unavailable", err) }
    const maxSigned = uint64(1<<63-1)
    if st.totalBytes == 0 || st.totalBytes > maxSigned || st.usedBytes > st.totalBytes {
        return 0, 0, newError(CodeIO, "filesystem capacity is inconsistent", nil)
    }
    return int64(st.totalBytes), int64(st.usedBytes), nil
}
