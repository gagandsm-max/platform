package flow

import (
	"errors"
	"fmt"
)

// ErrorCode represents a stable, classified error code for flow collection and parsing.
// Invariants per Platform_10 §214, Platform_17 §13.9, and flow_telemetry SKILL:
//   - Parser errors MUST NOT become target or device DOWN assertions.
//   - Telemetry loss, sequence gaps, or malformed datagrams are evidence quality signals.
type ErrorCode string

const (
	CodeMalformedPacket            ErrorCode = "FLOW_MALFORMED_PACKET"
	CodeUnsupportedProtocolVersion ErrorCode = "FLOW_UNSUPPORTED_PROTOCOL_VERSION"
	CodeInvalidRecordCount         ErrorCode = "FLOW_INVALID_RECORD_COUNT"
	CodeRecordCountExceeded        ErrorCode = "FLOW_RECORD_COUNT_EXCEEDED"
	CodeTruncatedLength            ErrorCode = "FLOW_TRUNCATED_LENGTH"
	CodeTrailingBytes              ErrorCode = "FLOW_TRAILING_BYTES"
	CodeInvalidConfig              ErrorCode = "FLOW_INVALID_CONFIG"
	CodeResourceLimit              ErrorCode = "FLOW_RESOURCE_LIMIT"
	CodeExporterUnbound            ErrorCode = "FLOW_EXPORTER_UNBOUND"
	CodeExporterAmbiguous          ErrorCode = "FLOW_EXPORTER_AMBIGUOUS"
	CodeSequenceGap                ErrorCode = "FLOW_SEQUENCE_GAP"
	CodeDuplicateDatagram          ErrorCode = "FLOW_DUPLICATE_DATAGRAM"
	CodeSequenceDiscontinuity      ErrorCode = "FLOW_SEQUENCE_DISCONTINUITY"
)

// Error is a structured error containing a stable ErrorCode, descriptive message,
// and optional underlying cause.
type Error struct {
	Code    ErrorCode
	Message string
	Cause   error
}

func (e *Error) Error() string {
	if e == nil {
		return ""
	}
	if e.Cause != nil {
		return fmt.Sprintf("%s: %s (cause: %v)", e.Code, e.Message, e.Cause)
	}
	return fmt.Sprintf("%s: %s", e.Code, e.Message)
}

func (e *Error) Unwrap() error {
	if e == nil {
		return nil
	}
	return e.Cause
}

// CodeOf extracts the ErrorCode from an error if present.
func CodeOf(err error) ErrorCode {
	var target *Error
	if errors.As(err, &target) {
		return target.Code
	}
	return ""
}

// IsMalformed returns true if the error indicates a malformed or invalidly sized flow packet.
func IsMalformed(err error) bool {
	code := CodeOf(err)
	return code == CodeMalformedPacket ||
		code == CodeTruncatedLength ||
		code == CodeTrailingBytes ||
		code == CodeInvalidRecordCount ||
		code == CodeRecordCountExceeded
}

// IsVersionMismatch returns true if the error indicates an unsupported protocol version.
func IsVersionMismatch(err error) bool {
	return CodeOf(err) == CodeUnsupportedProtocolVersion
}

func fail(code ErrorCode, message string, cause error) error {
	return &Error{Code: code, Message: message, Cause: cause}
}
