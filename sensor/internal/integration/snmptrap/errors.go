package snmptrap

import (
	"errors"
	"fmt"
)

type ErrorCode string

const (
	CodeInvalidConfig      ErrorCode = "SNMP_TRAP_INVALID_CONFIG"
	CodeResourceLimit      ErrorCode = "SNMP_TRAP_RESOURCE_LIMIT"
	CodeStorageProtection  ErrorCode = "SNMP_TRAP_STORAGE_PROTECTION"
	CodeStorageUnavailable ErrorCode = "SNMP_TRAP_STORAGE_UNAVAILABLE"
	CodeStorageCorruption  ErrorCode = "SNMP_TRAP_STORAGE_CORRUPTION"
	CodeSourceUnbound      ErrorCode = "SNMP_TRAP_SOURCE_UNBOUND"
	CodeSourceAmbiguous    ErrorCode = "SNMP_TRAP_SOURCE_AMBIGUOUS"
	CodeMalformed          ErrorCode = "SNMP_TRAP_MALFORMED"
	CodeInternal           ErrorCode = "SNMP_TRAP_INTERNAL"
	CodeCancelled          ErrorCode = "SNMP_TRAP_CANCELLED"
)

const (
	RecordTypeV2cTrap             = "SNMP_V2C_TRAP"
	RecordTypeQuarantineUnbound   = "SNMP_TRAP_QUARANTINE_UNBOUND"
	RecordTypeQuarantineAmbiguous = "SNMP_TRAP_QUARANTINE_AMBIGUOUS"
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
