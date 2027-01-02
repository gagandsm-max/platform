package snmpintegration

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"platform/sensor/internal/observation"
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	"platform/sensor/internal/scheduler"
	"platform/sensor/internal/spool"
)

const durableRecordType = "SNMP_OBSERVATION_BATCH"

var _ scheduler.Executor = (*Executor)(nil)

type ErrorCode string

const (
	CodeInvalidConfig        ErrorCode = "SNMP_INTEGRATION_INVALID_CONFIG"
	CodeInvalidResult        ErrorCode = "SNMP_INTEGRATION_INVALID_RESULT"
	CodeResourceLimit        ErrorCode = "SNMP_INTEGRATION_RESOURCE_LIMIT"
	CodeStorageProtection    ErrorCode = "SNMP_INTEGRATION_STORAGE_PROTECTION"
	CodeStorageUnavailable   ErrorCode = "SNMP_INTEGRATION_STORAGE_UNAVAILABLE"
	CodeStorageCorruption    ErrorCode = "SNMP_INTEGRATION_STORAGE_CORRUPTION"
	CodeCancelled            ErrorCode = "SNMP_INTEGRATION_CANCELLED"
	CodeDeadline             ErrorCode = "SNMP_INTEGRATION_DEADLINE_EXCEEDED"
	CodeInvalidScope         ErrorCode = "SNMP_INTEGRATION_INVALID_SCOPE"
	CodeSecurityViolation    ErrorCode = "SNMP_INTEGRATION_SECURITY_VIOLATION"
	CodeConcurrencyLimit     ErrorCode = "SNMP_INTEGRATION_CONCURRENCY_LIMIT"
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
	return fmt.Sprintf("%s: %s", e.Code, e.Message)
}
func (e *Error) Unwrap() error {
	if e == nil {
		return nil
	}
	return e.Cause
}
func CodeOf(err error) ErrorCode {
	var target *Error
	if errors.As(err, &target) {
		return target.Code
	}
	return ""
}

type Config struct {
	SensorID             string
	MaxSNMPResultBytes   int
	MaxEnvelopeBytes     int
	MaxInFlightPerTarget int
	MaxTrackedSeries     int
	// AllowLoopbackTargets explicitly authorizes loopback destinations for
	// governed lab/local-simulator profiles. Link-local, multicast and
	// unspecified addresses remain prohibited regardless (SEC-SEN-002).
	AllowLoopbackTargets bool
}

func (c Config) validate() error {
	if len(c.SensorID) > 256 {
		return &Error{Code: CodeInvalidConfig, Message: "sensor ID exceeds configured integration bound"}
	}
	if c.MaxSNMPResultBytes <= 0 || c.MaxEnvelopeBytes <= 0 {
		return &Error{Code: CodeInvalidConfig, Message: "SNMP result and envelope bounds must be explicitly positive"}
	}
	if c.MaxInFlightPerTarget < 0 {
		return &Error{Code: CodeInvalidConfig, Message: "maximum in-flight per target must not be negative"}
	}
	if c.MaxTrackedSeries < 0 {
		return &Error{Code: CodeInvalidConfig, Message: "maximum tracked series must not be negative"}
	}
	return nil
}

type targetLimiter struct {
	mu          sync.Mutex
	inFlight    map[string]int
	maxInFlight int
}

func newTargetLimiter(max int) *targetLimiter {
	if max <= 0 {
		max = 2
	}
	return &targetLimiter{
		inFlight:    make(map[string]int),
		maxInFlight: max,
	}
}

func (l *targetLimiter) TryAcquire(target string) bool {
	if l == nil || target == "" {
		return true
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	current := l.inFlight[target]
	if current >= l.maxInFlight {
		return false
	}
	l.inFlight[target] = current + 1
	return true
}

func (l *targetLimiter) Release(target string) {
	if l == nil || target == "" {
		return
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	current := l.inFlight[target]
	if current > 1 {
		l.inFlight[target] = current - 1
	} else {
		delete(l.inFlight, target)
	}
}

type hostLookupFunc func(ctx context.Context, host string) ([]net.IP, error)

type Executor struct {
	base           scheduler.Executor
	sink           observation.Sink
	cfg            Config
	component      *Component
	limiter        *targetLimiter
	counterTracker *CounterTracker
	// hostLookup is optional; production uses net.DefaultResolver. Tests inject
	// controlled fixtures so destination pinning does not depend on real DNS.
	hostLookup hostLookupFunc
}

func NewExecutor(base scheduler.Executor, sink observation.Sink, cfg Config) (*Executor, error) {
	if base == nil || sink == nil {
		return nil, &Error{Code: CodeInvalidConfig, Message: "low-level SNMP executor and observation sink are required"}
	}
	if err := cfg.validate(); err != nil {
		return nil, err
	}
	if sink.MaxPayloadBytes() <= 0 {
		return nil, &Error{Code: CodeInvalidConfig, Message: "observation sink must expose a positive payload bound"}
	}
	exec := &Executor{
		base:           base,
		sink:           sink,
		cfg:            cfg,
		limiter:        newTargetLimiter(cfg.MaxInFlightPerTarget),
		counterTracker: newCounterTracker(cfg.MaxTrackedSeries),
	}
	exec.component = newComponent(exec)
	return exec, nil
}

func (e *Executor) Component() *Component {
	if e == nil {
		return nil
	}
	return e.component
}

func (e *Executor) CounterTracker() *CounterTracker {
	if e == nil {
		return nil
	}
	return e.counterTracker
}

func (e *Executor) Execute(ctx context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
	if e == nil || e.base == nil || e.sink == nil || e.component == nil {
		return scheduler.ExecutionResult{}, scheduler.Permanent(&Error{Code: CodeInvalidConfig, Message: "SNMP integration executor is not initialized"})
	}
	if job.Class != scheduler.ClassNetworkPoll || job.Kind != protocolsnmp.SchedulerJobKind {
		err := &Error{Code: CodeInvalidConfig, Message: "SNMP integration requires NETWORK_POLL class and SNMP job kind"}
		return scheduler.ExecutionResult{}, scheduler.Permanent(err)
	}

	// 1. Mandatory Tenant and Device Scope Validation
	tenantID := strings.TrimSpace(string(job.TenantID))
	if tenantID == "" || len(tenantID) > 256 {
		err := &Error{Code: CodeInvalidScope, Message: "job tenant ID must be non-empty and <= 256 bytes"}
		e.component.recordScopeViolation(string(CodeInvalidScope))
		return scheduler.ExecutionResult{}, scheduler.Permanent(err)
	}
	entityID := strings.TrimSpace(string(job.EntityID))
	if entityID == "" || len(entityID) > 256 {
		err := &Error{Code: CodeInvalidScope, Message: "job entity ID must be non-empty and <= 256 bytes"}
		e.component.recordScopeViolation(string(CodeInvalidScope))
		return scheduler.ExecutionResult{}, scheduler.Permanent(err)
	}
	assignmentKey := strings.TrimSpace(string(job.AssignmentKey))
	if assignmentKey == "" || len(assignmentKey) > 256 {
		err := &Error{Code: CodeInvalidScope, Message: "job assignment key must be non-empty and <= 256 bytes"}
		e.component.recordScopeViolation(string(CodeInvalidScope))
		return scheduler.ExecutionResult{}, scheduler.Permanent(err)
	}
	if job.AssignmentVersion == 0 {
		err := &Error{Code: CodeInvalidScope, Message: "job assignment version must be greater than zero"}
		e.component.recordScopeViolation(string(CodeInvalidScope))
		return scheduler.ExecutionResult{}, scheduler.Permanent(err)
	}

	// 2. Mandatory Target Scope and Network Boundary Security (SEC-SEN-002).
	// Resolve once, authorize resolved addresses, and pin the dial target to an
	// explicitly permitted IP so GoSNMP cannot perform a second unbound lookup.
	target := extractTarget(job.Payload)
	pinnedTarget := target
	if target != "" {
		pinned, pinErr := e.authorizeAndPinTarget(ctx, target)
		if pinErr != nil {
			var sec *Error
			if !errors.As(pinErr, &sec) || sec == nil {
				sec = &Error{Code: CodeSecurityViolation, Message: pinErr.Error(), Cause: pinErr}
			}
			e.component.recordSecurityViolation(string(sec.Code))
			return scheduler.ExecutionResult{}, scheduler.Permanent(sec)
		}
		pinnedTarget = pinned
		if pinnedTarget != target {
			rewritten, rewriteErr := rewritePayloadTarget(job.Payload, pinnedTarget)
			if rewriteErr != nil {
				err := &Error{Code: CodeInvalidConfig, Message: "SNMP target could not be pinned for authorized execution", Cause: rewriteErr}
				e.component.recordFailure(string(err.Code), false)
				return scheduler.ExecutionResult{}, scheduler.Permanent(err)
			}
			job.Payload = rewritten
		}
	}

	// 3. Bounded Concurrency per Target IP (host-normalized; SEC-SEN-002)
	if pinnedTarget != "" && e.limiter != nil {
		limitKey := extractTargetHost(pinnedTarget)
		if limitKey == "" {
			limitKey = pinnedTarget
		}
		if !e.limiter.TryAcquire(limitKey) {
			err := &Error{Code: CodeConcurrencyLimit, Message: fmt.Sprintf("concurrency limit exceeded for target %q", pinnedTarget)}
			e.component.recordConcurrencyDrop(string(CodeConcurrencyLimit))
			return scheduler.ExecutionResult{}, scheduler.Transient(err)
		}
		defer e.limiter.Release(limitKey)
	}

	e.component.recordExecution()
	done := e.component.startInFlight()
	defer done()

	if err := contextError(ctx); err != nil {
		e.component.recordFailure(stableErrorCode(err), false)
		return scheduler.ExecutionResult{}, err
	}

	result, err := e.base.Execute(ctx, job)
	if err != nil {
		e.component.recordFailure(stableErrorCode(err), false)
		return scheduler.ExecutionResult{}, err
	}
	if len(result.Payload) == 0 || len(result.Payload) > e.cfg.MaxSNMPResultBytes {
		err := &Error{Code: CodeResourceLimit, Message: "normalized SNMP result is outside configured integration bounds"}
		e.component.recordFailure(string(err.Code), false)
		return scheduler.ExecutionResult{}, scheduler.Permanent(err)
	}
	decoded, err := decodeResult(result.Payload, e.cfg.MaxSNMPResultBytes)
	if err != nil {
		e.component.recordFailure(stableErrorCode(err), false)
		return scheduler.ExecutionResult{}, scheduler.Permanent(err)
	}

	// Every interface.
	fetched := decoded.Observations
	req, decErr := protocolsnmp.DecodeSchedulerPayload(job.Payload, max(1, len(job.Payload)))
	if decErr == nil && len(req.InterfaceColumns) > 0 {
		decoded.Observations = mergeObservations(decoded.Observations, e.collectInterfaceObservations(ctx, job, req),
			req.InterfaceColumns)
	}

	// 4. Bounded Counter Series Tracking and Exact Delta/Rate Derivation (BUILD-042 Integration)
	if e.counterTracker != nil {
		// Walked rows are left out: rates are internal statistics, and thousands of interface series
		// would overflow the bounded tracker and make every insert scan it.
		e.counterTracker.ProcessObservations(tenantID, entityID, fetched)
	}

	var hostObs []observationWire
	if decErr == nil && len(req.HostResourceOIDs) > 0 {
		hostObs = e.collectHostResourceObservations(ctx, job, req)
	}

	decoded, protocolPayload, err := applyHostResourcePercentages(decoded, hostObs...)
	if err != nil {
		mapped := &Error{Code: CodeInvalidResult, Message: "HOST-RESOURCES percentages could not be stored", Cause: err}
		e.component.recordFailure(string(mapped.Code), false)
		return scheduler.ExecutionResult{}, scheduler.Permanent(mapped)
	}

	envelope := buildEnvelope(e.cfg.SensorID, job, decoded, protocolPayload)
	encodedLimit := e.cfg.MaxEnvelopeBytes
	if sinkLimit := e.sink.MaxPayloadBytes(); sinkLimit < encodedLimit {
		encodedLimit = sinkLimit
	}
	if _, err := observation.EncodeBounded(ctx, envelope, encodedLimit); err != nil {
		mapped := mapObservationError(err)
		e.component.recordFailure(stableErrorCode(mapped), false)
		return scheduler.ExecutionResult{}, mapped
	}

	receipt, err := e.sink.Write(ctx, envelope)
	if err != nil {
		mapped := mapSinkError(err)
		e.component.recordFailure(stableErrorCode(mapped), true)
		return scheduler.ExecutionResult{}, mapped
	}
	e.component.recordSuccess()

	receiptPayload, err := json.Marshal(durableReceipt{
		SchemaVersion:    1,
		BatchID:          envelope.BatchID,
		SpoolSequence:    receipt.Sequence,
		RecordID:         receipt.RecordID,
		ObservationCount: len(decoded.Observations),
	})
	if err != nil {
		return scheduler.ExecutionResult{}, nil
	}
	return scheduler.ExecutionResult{Payload: receiptPayload}, nil
}

// authorizeAndPinTarget enforces SEC-SEN-002 destination policy and returns the
// exact host/IP string that subsequent SNMP execution must use. Hostnames are
// resolved once; mixed answers select the lexicographically first permitted IP
// (same contract as synthetic resolvePermittedDialHost). DNS failure, empty
// answers, and wholly prohibited resolutions fail closed before any dial.
func (e *Executor) authorizeAndPinTarget(ctx context.Context, target string) (string, error) {
	allowLoopback := false
	if e != nil {
		allowLoopback = e.cfg.AllowLoopbackTargets
	}
	host, port, hasPort := splitTargetHostPort(target)
	host = stripZone(host)
	if host == "" {
		return "", &Error{Code: CodeSecurityViolation, Message: "SNMP target host is empty after normalization"}
	}
	if ip := net.ParseIP(host); ip != nil {
		if prohibitedDestinationIP(ip, allowLoopback) {
			return "", &Error{Code: CodeSecurityViolation, Message: fmt.Sprintf("SNMP target %q violates network boundary security policy", target)}
		}
		return joinPinnedTarget(formatDialIP(ip), port, hasPort), nil
	}
	if !allowLoopback && prohibitedLoopbackHostname(host) {
		return "", &Error{Code: CodeSecurityViolation, Message: fmt.Sprintf("SNMP target %q violates network boundary security policy", target)}
	}

	lookupCtx := ctx
	if lookupCtx == nil {
		lookupCtx = context.Background()
	}
	lookupCtx, cancel := context.WithTimeout(lookupCtx, 2*time.Second)
	defer cancel()

	lookup := e.hostLookup
	if lookup == nil {
		lookup = func(c context.Context, h string) ([]net.IP, error) {
			return net.DefaultResolver.LookupIP(c, "ip", h)
		}
	}
	ips, err := lookup(lookupCtx, host)
	if err != nil {
		return "", &Error{Code: CodeSecurityViolation, Message: fmt.Sprintf("SNMP target %q DNS lookup failed; network execution denied", target), Cause: err}
	}
	if len(ips) == 0 {
		return "", &Error{Code: CodeSecurityViolation, Message: fmt.Sprintf("SNMP target %q resolved to no addresses; network execution denied", target)}
	}
	candidates := make([]string, 0, len(ips))
	for _, ip := range ips {
		if ip == nil || prohibitedDestinationIP(ip, allowLoopback) {
			continue
		}
		candidates = append(candidates, formatDialIP(ip))
	}
	if len(candidates) == 0 {
		return "", &Error{Code: CodeSecurityViolation, Message: fmt.Sprintf("SNMP target %q resolved only to prohibited destinations", target)}
	}
	sort.Strings(candidates)
	return joinPinnedTarget(candidates[0], port, hasPort), nil
}

// isProhibitedTarget remains for narrow unit coverage of classification-only paths.
func isProhibitedTarget(ctx context.Context, target string, allowLoopback bool) bool {
	e := &Executor{cfg: Config{AllowLoopbackTargets: allowLoopback}}
	_, err := e.authorizeAndPinTarget(ctx, target)
	return err != nil
}

func extractTargetHost(target string) string {
	host, _, _ := splitTargetHostPort(target)
	return stripZone(host)
}

func splitTargetHostPort(target string) (host, port string, hasPort bool) {
	clean := strings.TrimSpace(target)
	if clean == "" {
		return "", "", false
	}
	if h, p, err := net.SplitHostPort(clean); err == nil {
		return h, p, true
	}
	if strings.HasPrefix(clean, "[") && strings.HasSuffix(clean, "]") {
		return strings.TrimSuffix(strings.TrimPrefix(clean, "["), "]"), "", false
	}
	return clean, "", false
}

func stripZone(host string) string {
	if i := strings.LastIndex(host, "%"); i >= 0 {
		return host[:i]
	}
	return host
}

func joinPinnedTarget(host, port string, hasPort bool) string {
	if !hasPort || port == "" {
		return host
	}
	return net.JoinHostPort(host, port)
}

func formatDialIP(ip net.IP) string {
	if ip == nil {
		return ""
	}
	if v4 := ip.To4(); v4 != nil {
		return v4.String()
	}
	return ip.String()
}

func prohibitedLoopbackHostname(host string) bool {
	switch strings.ToLower(strings.TrimSpace(host)) {
	case "localhost", "localhost.localdomain", "ip6-localhost", "ip6-loopback":
		return true
	default:
		return false
	}
}

func prohibitedDestinationIP(ip net.IP, allowLoopback bool) bool {
	if ip == nil {
		return true
	}
	if v4 := ip.To4(); v4 != nil {
		ip = v4
	} else {
		ip = ip.To16()
	}
	if allowLoopback && ip.IsLoopback() {
		return false
	}
	return ip.IsLoopback() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified()
}

func rewritePayloadTarget(payload []byte, pinnedTarget string) ([]byte, error) {
	if len(payload) == 0 {
		return json.Marshal(map[string]string{"target": pinnedTarget})
	}
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(payload, &obj); err != nil {
		return nil, err
	}
	encoded, err := json.Marshal(pinnedTarget)
	if err != nil {
		return nil, err
	}
	obj["target"] = encoded
	return json.Marshal(obj)
}

func extractTarget(payload []byte) string {
	if len(payload) == 0 {
		return ""
	}
	var targetExtract struct {
		Target string `json:"target"`
	}
	_ = json.Unmarshal(payload, &targetExtract)
	return strings.TrimSpace(targetExtract.Target)
}

type durableReceipt struct {
	SchemaVersion    int    `json:"schemaVersion"`
	BatchID          string `json:"batchId"`
	SpoolSequence    uint64 `json:"spoolSequence"`
	RecordID         string `json:"recordId"`
	ObservationCount int    `json:"observationCount"`
}

type resultWire struct {
	SchemaVersion int                    `json:"schemaVersion"`
	Version       protocolsnmp.Version   `json:"version"`
	Operation     protocolsnmp.Operation `json:"operation"`
	CollectedAt   time.Time              `json:"collectedAt"`
	Observations  []observationWire      `json:"observations"`
}

type observationWire struct {
	OID         string                         `json:"oid"`
	SourceOID   string                         `json:"sourceOid"`
	BERType     uint8                          `json:"berType"`
	BERTypeName string                         `json:"berTypeName"`
	CollectedAt time.Time                      `json:"collectedAt"`
	Quality     protocolsnmp.Quality           `json:"quality"`
	Status      protocolsnmp.ObservationStatus `json:"status"`
	ErrorCode   protocolsnmp.ErrorCode         `json:"errorCode,omitempty"`
	Value       valueWire                      `json:"value"`
}

type valueWire struct {
	Kind      protocolsnmp.ValueKind `json:"kind"`
	Integer   *int64                 `json:"integer,omitempty"`
	Unsigned  *uint64                `json:"unsigned,omitempty"`
	Counter64 *string                `json:"counter64,omitempty"`
	Number    *float64               `json:"number,omitempty"`
	Bytes     []byte                 `json:"bytes,omitempty"`
	Text      *string                `json:"text,omitempty"`
	BitLength *int                   `json:"bitLength,omitempty"`
}

func decodeResult(payload []byte, maxBytes int) (resultWire, error) {
	if maxBytes <= 0 || len(payload) == 0 || len(payload) > maxBytes {
		return resultWire{}, &Error{Code: CodeResourceLimit, Message: "normalized SNMP result exceeds configured maximum"}
	}
	dec := json.NewDecoder(bytes.NewReader(payload))
	dec.DisallowUnknownFields()
	var result resultWire
	if err := dec.Decode(&result); err != nil {
		return resultWire{}, &Error{Code: CodeInvalidResult, Message: "normalized SNMP result is invalid", Cause: err}
	}
	var trailing any
	if err := dec.Decode(&trailing); !errors.Is(err, io.EOF) {
		return resultWire{}, &Error{Code: CodeInvalidResult, Message: "normalized SNMP result contains trailing data", Cause: err}
	}
	if result.SchemaVersion != protocolsnmp.ResultSchemaVersion {
		return resultWire{}, &Error{Code: CodeInvalidResult, Message: "unsupported normalized SNMP result schema version"}
	}
	if !validVersion(result.Version) || !validOperation(result.Operation) || result.CollectedAt.IsZero() {
		return resultWire{}, &Error{Code: CodeInvalidResult, Message: "normalized SNMP result has invalid required metadata"}
	}
	for _, obs := range result.Observations {
		if strings.TrimSpace(obs.OID) == "" || strings.TrimSpace(obs.SourceOID) == "" || obs.BERTypeName == "" || obs.CollectedAt.IsZero() || !validQuality(obs.Quality) || !validStatus(obs.Status) || !validValueKind(obs.Value.Kind) {
			return resultWire{}, &Error{Code: CodeInvalidResult, Message: "normalized SNMP observation has invalid required fields"}
		}
		if obs.Value.Counter64 != nil {
			if _, err := strconv.ParseUint(*obs.Value.Counter64, 10, 64); err != nil {
				return resultWire{}, &Error{Code: CodeInvalidResult, Message: "Counter64 value is not an exact unsigned decimal representation", Cause: err}
			}
		}
		if obs.Value.Kind == protocolsnmp.ValueCounter64 && obs.Value.Counter64 == nil {
			return resultWire{}, &Error{Code: CodeInvalidResult, Message: "Counter64 observation is missing exact decimal value"}
		}
	}
	return result, nil
}

func validVersion(v protocolsnmp.Version) bool {
	switch v {
	case protocolsnmp.Version1, protocolsnmp.Version2c, protocolsnmp.Version3:
		return true
	default:
		return false
	}
}

func validOperation(v protocolsnmp.Operation) bool {
	switch v {
	case protocolsnmp.OperationGet, protocolsnmp.OperationGetNext, protocolsnmp.OperationGetBulk, protocolsnmp.OperationWalk, protocolsnmp.OperationBulkWalk:
		return true
	default:
		return false
	}
}

func validQuality(v protocolsnmp.Quality) bool {
	switch v {
	case protocolsnmp.QualityGood, protocolsnmp.QualityDegraded, protocolsnmp.QualityUnknown:
		return true
	default:
		return false
	}
}

func validStatus(v protocolsnmp.ObservationStatus) bool {
	switch v {
	case protocolsnmp.ObservationValue, protocolsnmp.ObservationException:
		return true
	default:
		return false
	}
}

func validValueKind(v protocolsnmp.ValueKind) bool {
	switch v {
	case protocolsnmp.ValueInteger, protocolsnmp.ValueUnsigned, protocolsnmp.ValueCounter64, protocolsnmp.ValueOctets, protocolsnmp.ValueBitString, protocolsnmp.ValueOID, protocolsnmp.ValueIPAddress, protocolsnmp.ValueNull, protocolsnmp.ValueOpaque, protocolsnmp.ValueException:
		return true
	default:
		return false
	}
}

func buildEnvelope(sensorID string, job scheduler.Job, result resultWire, raw []byte) observation.Envelope {
	status := "COLLECTED"
	quality := "GOOD"
	for _, obs := range result.Observations {
		if obs.Status == protocolsnmp.ObservationException {
			status = "COLLECTED_WITH_EXCEPTIONS"
			if quality == "GOOD" {
				quality = "DEGRADED"
			}
		}
		if obs.Quality == protocolsnmp.QualityUnknown {
			quality = "UNKNOWN"
		} else if obs.Quality == protocolsnmp.QualityDegraded && quality == "GOOD" {
			quality = "DEGRADED"
		}
	}
	return observation.Envelope{
		SchemaVersion: observation.SchemaVersion,
		BatchID:       deterministicBatchID(job),
		RecordType:    durableRecordType,
		CollectedAt:   result.CollectedAt.UTC(),
		SensorID:      sensorID,
		TenantID:      string(job.TenantID),
		EntityID:      string(job.EntityID),
		Job: observation.JobCorrelation{
			JobID:             string(job.JobID),
			AssignmentKey:     string(job.AssignmentKey),
			AssignmentVersion: job.AssignmentVersion,
			Attempt:           job.Attempt,
		},
		Protocol:              "SNMP",
		ProtocolVersion:       string(result.Version),
		Operation:             string(result.Operation),
		Status:                status,
		Quality:               quality,
		ProtocolSchemaVersion: result.SchemaVersion,
		ProtocolPayload:       append(json.RawMessage(nil), raw...),
	}
}

func deterministicBatchID(job scheduler.Job) string {
	h := sha256.New()
	parts := []string{"snmp-observation-v1", string(job.TenantID), string(job.EntityID), string(job.AssignmentKey), string(job.JobID), strconv.FormatUint(job.AssignmentVersion, 10)}
	for _, part := range parts {
		_, _ = h.Write([]byte{0})
		_, _ = h.Write([]byte(part))
	}
	sum := h.Sum(nil)
	return "snmp-" + hex.EncodeToString(sum[:16])
}

func mapObservationError(err error) error {
	if err == nil {
		return nil
	}
	if errors.Is(err, context.Canceled) {
		return context.Canceled
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return context.DeadlineExceeded
	}
	switch observation.CodeOf(err) {
	case observation.CodeResourceLimit:
		return scheduler.Permanent(&Error{Code: CodeResourceLimit, Message: "observation envelope exceeds configured durable bound", Cause: err})
	case observation.CodeCancelled:
		return context.Canceled
	case observation.CodeDeadline:
		return context.DeadlineExceeded
	default:
		return scheduler.Permanent(&Error{Code: CodeInvalidResult, Message: "observation envelope is invalid", Cause: err})
	}
}

func mapSinkError(err error) error {
	if err == nil {
		return nil
	}
	if errors.Is(err, context.Canceled) {
		return context.Canceled
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return context.DeadlineExceeded
	}
	switch spool.CodeOf(err) {
	case spool.CodeProtection:
		return scheduler.Permanent(&Error{Code: CodeStorageProtection, Message: "Sensor storage protection prevents durable SNMP collection", Cause: err})
	case spool.CodeCorruption, spool.CodeSequence, spool.CodeUnsafePath:
		return scheduler.Permanent(&Error{Code: CodeStorageCorruption, Message: "durable Sensor spool is corrupt or unsafe", Cause: err})
	case spool.CodeClosed, spool.CodeInvalidConfig, spool.CodeInvalidRecord, spool.CodeIO:
		return scheduler.Permanent(&Error{Code: CodeStorageUnavailable, Message: "durable Sensor spool is unavailable", Cause: err})
	default:
		if observation.CodeOf(err) == observation.CodeResourceLimit {
			return scheduler.Permanent(&Error{Code: CodeResourceLimit, Message: "observation sink rejected encoded result bound", Cause: err})
		}
		return scheduler.Permanent(&Error{Code: CodeStorageUnavailable, Message: "durable Sensor observation write failed", Cause: err})
	}
}

func contextError(ctx context.Context) error {
	if ctx == nil {
		return scheduler.Permanent(&Error{Code: CodeInvalidConfig, Message: "context must not be nil"})
	}
	if err := ctx.Err(); err != nil {
		if errors.Is(err, context.DeadlineExceeded) {
			return context.DeadlineExceeded
		}
		return context.Canceled
	}
	return nil
}

func stableErrorCode(err error) string {
	if err == nil {
		return ""
	}
	var integ *Error
	if errors.As(err, &integ) {
		return string(integ.Code)
	}
	var snmpErr *protocolsnmp.Error
	if errors.As(err, &snmpErr) {
		return string(snmpErr.Code)
	}
	var spoolErr *spool.Error
	if errors.As(err, &spoolErr) {
		return string(spoolErr.Code)
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return string(CodeDeadline)
	}
	if errors.Is(err, context.Canceled) {
		return string(CodeCancelled)
	}
	if scheduler.IsCode(err, scheduler.CodeTransient) {
		return string(scheduler.CodeTransient)
	}
	if scheduler.IsCode(err, scheduler.CodePermanent) {
		return string(scheduler.CodePermanent)
	}
	return string(CodeInvalidResult)
}
