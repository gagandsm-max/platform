package main

import "platform/sensor/internal/spool"

// bindSpoolOwner retires spool state written under an earlier enrolled
// identity. Static, operator-supplied identities keep their existing behavior.
func bindSpoolOwner(s *spool.DiskSpool, id startupIdentityOutcome) error {
	if !id.Managed {
		return nil
	}
	_, err := s.BindOwner(id.SensorID, "control", "batch-index", "stream-state", "acceptance-evidence", "agent-poison")
	return err
}
