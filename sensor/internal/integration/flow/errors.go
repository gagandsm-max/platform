package flowintegration

import (
	"errors"
	"fmt"
)

type ErrorCode string

const (
	CodeInvalidConfig      ErrorCode = "FLOW_INTEGRATION_INVALID_CONFIG"
	CodeResourceLimit      ErrorCode = "FLOW_INTEGRATION_RESOURCE_LIMIT"
	CodeStorageProtection  ErrorCode = "FLOW_INTEGRATION_STORAGE_PROTECTION"
	CodeStorageUnavailable ErrorCode = "FLOW_INTEGRATION_STORAGE_UNAVAILABLE"
	CodeStorageCorruption  ErrorCode = "FLOW_INTEGRATION_STORAGE_CORRUPTION"
	CodeExporterUnbound    ErrorCode = "FLOW_INTEGRATION_EXPORTER_UNBOUND"
	CodeExporterAmbiguous  ErrorCode = "FLOW_INTEGRATION_EXPORTER_AMBIGUOUS"
	CodeInternal           ErrorCode = "FLOW_INTEGRATION_INTERNAL"
	CodeDeadlineExceeded   ErrorCode = "FLOW_INTEGRATION_DEADLINE_EXCEEDED"
	CodeCancelled          ErrorCode = "FLOW_INTEGRATION_CANCELLED"
)

const (
	RecordTypeQuarantineUnbound   = "FLOW_QUARANTINE_UNBOUND"
	RecordTypeQuarantineAmbiguous = "FLOW_QUARANTINE_AMBIGUOUS"
)

type Error struct {
	Code    ErrorCode
	Message string
	Cause   error
}

func (e *Error) Error() string {
	if e == nil {
		return ""
	}
	if e.Cause == nil {
		return fmt.Sprintf("%s: %s", e.Code, e.Message)
	}
	return fmt.Sprintf("%s: %s: %v", e.Code, e.Message, e.Cause)
}

func (e *Error) Unwrap() error {
	if e == nil {
		return nil
	}
	return e.Cause
}

func CodeOf(err error) ErrorCode {
	var typed *Error
	if errors.As(err, &typed) {
		return typed.Code
	}
	return ""
}
