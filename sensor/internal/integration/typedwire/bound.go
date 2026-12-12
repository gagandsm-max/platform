// Package typedwire bounds typed evidence using the existing spool wire contract.
package typedwire

import (
	"encoding/json"
	"fmt"
	"platform/sensor/internal/spool"
	"strings"
	"time"
)

// MaxRecordBytes is Core's existing serialized-record limit, not a payload limit.
const MaxRecordBytes = 512 * 1024

// MaximumRecordSize encodes the same Record as DiskSpool.Append, reserving its
// longest admitted sequence, fixed-width ID/checksum, and longest valid UTC
// timestamp. Append normalizes CreatedAt to UTC. Payload's base64 expansion and
// JSON escaping of the exact class/type are therefore included without guessing
// an inner-payload allowance. Existing queued records are never changed.
func MaximumRecordSize(req spool.AppendRequest) (int, error) {
	if _, err := json.Marshal(req.CreatedAt.UTC()); err != nil {
		return 0, err
	}
	checksum := strings.Repeat("f", 64)
	rec := spool.Record{SchemaVersion: 1, Sequence: spool.MaxSafeSequence,
		ID:    fmt.Sprintf("rec-%020d-%s", spool.MaxSafeSequence, checksum[:16]),
		Class: req.Class, Type: req.Type,
		CreatedAt:     time.Date(9999, 12, 31, 23, 59, 59, 999999999, time.UTC),
		ContentLength: len(req.Payload), Checksum: checksum, Payload: req.Payload}
	encoded, err := json.Marshal(rec)
	return len(encoded), err
}
