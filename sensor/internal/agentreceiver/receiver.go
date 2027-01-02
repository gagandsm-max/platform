package agentreceiver

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"unicode/utf8"

	"platform/sensor/internal/runtime"
)

const (
	EndpointPath     = "/api/v1/agent/telemetry"
	maxSensorIDBytes = 128
)

type Config struct {
	SensorID        string
	SensorRole      runtime.Role
	MaxBodyBytes    int64
	MaxBatchRecords int
	MaxRecordBytes  int
}

func IsRoleEligible(role runtime.Role) bool {
	return runtime.RoleAllows(role, runtime.CapabilityAgentIngress)
}

func RoleFromSensorType(sensorType string) runtime.Role {
	switch strings.ToUpper(strings.TrimSpace(sensorType)) {
	case "INFRASTRUCTURE", "INFRA":
		return runtime.RoleInfrastructure
	case "COMBINED":
		return runtime.RoleCombined
	case "NETWORK":
		return runtime.RoleNetwork
	case "STREAMING_EVENT", "STREAMING":
		return runtime.RoleStreamingEvent
	case "SYNTHETIC":
		return runtime.RoleSynthetic
	case "CLOUD_API", "CLOUD":
		return runtime.RoleCloudAPI
	default:
		return runtime.Role(strings.ToUpper(strings.TrimSpace(sensorType)))
	}
}

type Receiver struct {
	cfg        Config
	identity   AgentIdentityVerifier
	authorizer AssignmentAuthorizer
	sink       AcceptanceSink
	replay     *ReplayTracker
	metrics    *ReceiverMetrics
	logger     *slog.Logger
}

func NewReceiver(cfg Config, identity AgentIdentityVerifier, authorizer AssignmentAuthorizer, sink AcceptanceSink, logger *slog.Logger) (*Receiver, error) {
	if !IsRoleEligible(cfg.SensorRole) {
		return nil, fmt.Errorf("%s: sensor role %q does not allow capability %s", ErrCodeRoleIneligible, cfg.SensorRole, runtime.CapabilityAgentIngress)
	}
	sensorID := strings.TrimSpace(cfg.SensorID)
	if sensorID == "" {
		return nil, errors.New("ERR_INVALID_CONFIG: SensorID must not be empty")
	}
	if utf8.RuneCountInString(sensorID) > maxSensorIDBytes || len(sensorID) > maxSensorIDBytes {
		return nil, fmt.Errorf("ERR_INVALID_CONFIG: SensorID length exceeds maximum of %d", maxSensorIDBytes)
	}
	cfg.SensorID = sensorID
	if cfg.MaxBodyBytes <= 0 {
		cfg.MaxBodyBytes = DefaultMaxBodyBytes
	}
	if cfg.MaxBatchRecords <= 0 {
		cfg.MaxBatchRecords = DefaultMaxRecords
	}
	if cfg.MaxRecordBytes <= 0 {
		cfg.MaxRecordBytes = DefaultMaxRecordBytes
	}
	if identity == nil {
		identity = NewFailClosedIdentityVerifier()
	}
	if authorizer == nil {
		authorizer = NewFailClosedAuthorizer()
	}
	if sink == nil {
		sink = NewFailClosedAcceptanceSink()
	}
	if logger == nil {
		logger = slog.Default()
	}
	return &Receiver{cfg: cfg, identity: identity, authorizer: authorizer, sink: sink, replay: NewReplayTracker(5000), metrics: NewReceiverMetrics(), logger: logger}, nil
}

func (rcv *Receiver) Metrics() *ReceiverMetrics     { return rcv.metrics }
func (rcv *Receiver) ReplayTracker() *ReplayTracker { return rcv.replay }

func (rcv *Receiver) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != EndpointPath {
		http.NotFound(w, r)
		return
	}
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		rcv.writeJSONError(w, http.StatusMethodNotAllowed, "ERR_METHOD_NOT_ALLOWED", "Method must be POST")
		return
	}
	if !isApplicationJSON(r.Header.Get("Content-Type")) {
		rcv.metrics.MalformedBatches.Add(1)
		rcv.writeJSONError(w, http.StatusUnsupportedMediaType, ErrCodeMalformedJSON, "Content-Type must be application/json")
		return
	}
	if !IsRoleEligible(rcv.cfg.SensorRole) {
		rcv.metrics.RoleIneligibleErrors.Add(1)
		rcv.writeJSONError(w, http.StatusForbidden, ErrCodeRoleIneligible, "Sensor role is not eligible for agent ingress")
		return
	}

	_, verifiedChain, err := requireVerifiedClientLeaf(r.TLS)
	if err != nil {
		rcv.metrics.AuthFailures.Add(1)
		code := ErrCodeAuthRequired
		if strings.Contains(err.Error(), ErrCodeAuthInvalid) {
			code = ErrCodeAuthInvalid
		}
		rcv.writeJSONError(w, http.StatusUnauthorized, code, "Client certificate is required for mutual TLS authentication")
		return
	}

	authAgent, err := rcv.identity.VerifyPeerIdentity(verifiedChain)
	if err != nil || strings.TrimSpace(authAgent.FingerprintSHA256) == "" {
		rcv.metrics.AuthFailures.Add(1)
		code := ErrCodeAuthInvalid
		rcv.logger.Warn("Peer identity verification failed",
			"event_code", code,
			"safe_context", map[string]any{
				"remote_addr":  r.RemoteAddr,
				"reason_class": "peer_identity_verification_failed",
			})
		rcv.writeJSONError(w, http.StatusUnauthorized, code, "Client certificate identity could not be verified")
		return
	}

	limitedBody := http.MaxBytesReader(w, r.Body, rcv.cfg.MaxBodyBytes)
	dec := json.NewDecoder(limitedBody)
	dec.DisallowUnknownFields()
	var env DeliveryEnvelope
	if err := dec.Decode(&env); err != nil {
		var maxBytesErr *http.MaxBytesError
		if errors.As(err, &maxBytesErr) {
			rcv.metrics.MalformedBatches.Add(1)
			rcv.writeJSONError(w, http.StatusRequestEntityTooLarge, ErrCodeRequestTooLarge, fmt.Sprintf("Request body exceeds maximum size limit of %d bytes", rcv.cfg.MaxBodyBytes))
			return
		}
		if errors.Is(err, io.EOF) {
			rcv.metrics.MalformedBatches.Add(1)
			rcv.writeJSONError(w, http.StatusBadRequest, ErrCodeEmptyBody, "Request body is empty")
			return
		}
		rcv.metrics.MalformedBatches.Add(1)
		rcv.writeJSONError(w, http.StatusBadRequest, ErrCodeMalformedJSON, "Malformed JSON payload")
		return
	}
	if err := dec.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		rcv.metrics.MalformedBatches.Add(1)
		rcv.writeJSONError(w, http.StatusBadRequest, ErrCodeMalformedJSON, "Extraneous data after JSON body")
		return
	}
	if valErr := ValidateEnvelope(&env, rcv.cfg.MaxBatchRecords, rcv.cfg.MaxRecordBytes); valErr != nil {
		if valErr.Code == ErrCodeRecordChecksumMismatch {
			rcv.metrics.ChecksumFailures.Add(1)
		} else {
			rcv.metrics.MalformedBatches.Add(1)
		}
		rcv.writeJSONError(w, http.StatusBadRequest, valErr.Code, valErr.Message)
		return
	}

	hostID, consistent := claimedHostID(env.Records)
	if !consistent && len(env.Records) > 1 {
		// Core rejects such a batch and settles only single records, so accepting it would stall the queue.
		rcv.metrics.MalformedBatches.Add(1)
		rcv.writeJSONError(w, http.StatusForbidden, ErrCodeHostIDConflict, "Every record of a delivery must name the same host")
		return
	}
	authAgent.HostID, authAgent.RecordCount = hostID, len(env.Records)
	assignCtx, err := rcv.authorizer.Authorize(r.Context(), authAgent, rcv.cfg.SensorID)
	if err != nil {
		if authErr, ok := AsAuthorizerError(err); ok && authErr.IsTransient() {
			rcv.metrics.AuthorityTransientErrors.Add(1)
			rcv.logger.Warn("Agent authority temporarily unavailable",
				"event_code", ErrCodeAgentAuthorityUnavailable,
				"safe_context", map[string]any{"reason_class": "authority_transient"})
			rcv.writeJSONError(w, http.StatusServiceUnavailable, ErrCodeAgentAuthorityUnavailable, "Agent authority temporarily unavailable")
			return
		}
		rcv.metrics.AuthorityDefinitiveDenials.Add(1)
		code := ErrCodeAgentNotAssigned
		if authErr, ok := AsAuthorizerError(err); ok && strings.TrimSpace(authErr.Code) != "" {
			code = authErr.Code
		}
		rcv.logger.Warn("Agent delivery denied by assignment authorizer",
			"event_code", code,
			"safe_context", map[string]any{"reason_class": "authority_definitive"})
		rcv.writeJSONError(w, http.StatusForbidden, code, "Agent is not assigned to this Infrastructure Sensor")
		return
	}
	if !assignCtx.Assigned {
		rcv.metrics.AuthorityDefinitiveDenials.Add(1)
		rcv.metrics.AssignmentDenials.Add(1)
		rcv.logger.Warn("Agent delivery denied by assignment authorizer",
			"agent_id", authAgent.AgentID,
			"event_code", ErrCodeAgentNotAssigned,
			"safe_context", map[string]any{"reason_class": "authority_definitive"})
		rcv.writeJSONError(w, http.StatusForbidden, ErrCodeAgentNotAssigned, "Agent is not assigned to this Infrastructure Sensor")
		return
	}
	if err := validateAssignmentContext(assignCtx, authAgent, rcv.cfg.SensorID); err != nil {
		rcv.metrics.AuthorityDefinitiveDenials.Add(1)
		rcv.metrics.AssignmentDenials.Add(1)
		rcv.writeJSONError(w, http.StatusForbidden, ErrCodeAgentNotAssigned, "Assignment context is inconsistent with authenticated delivery")
		return
	}
	authAgent.AgentID = assignCtx.AgentID

	// Agent IDs are case-sensitive canonical resource identifiers (V005).
	if strings.TrimSpace(env.AgentID) != assignCtx.AgentID {
		rcv.metrics.AuthFailures.Add(1)
		rcv.logger.Warn("Agent identity spoofing attempt detected",
			"event_code", ErrCodeAuthIdentityMismatch,
			"safe_context", map[string]any{
				"assigned_agent_id": assignCtx.AgentID,
				"claimed_agent_id":  env.AgentID,
				"remote_addr":       r.RemoteAddr,
				"reason_class":      "claim_mismatch",
			})
		rcv.writeJSONError(w, http.StatusForbidden, ErrCodeAuthIdentityMismatch, "Claimed agentId does not match authenticated assignment")
		return
	}
	if claim := strings.TrimSpace(env.TenantID); claim != "" && !strings.EqualFold(claim, assignCtx.TenantID) {
		rcv.metrics.AssignmentDenials.Add(1)
		rcv.writeJSONError(w, http.StatusForbidden, ErrCodeAgentNotAssigned, "Payload tenant claim does not match authoritative assignment")
		return
	}
	payloadSite := strings.TrimSpace(env.SiteID)
	authSite := strings.TrimSpace(assignCtx.SiteID)
	if payloadSite != "" && authSite == "" {
		rcv.metrics.AssignmentDenials.Add(1)
		rcv.writeJSONError(w, http.StatusForbidden, ErrCodeAgentNotAssigned, "Payload site claim is not authorized by assignment")
		return
	}
	if payloadSite != "" && authSite != "" && !strings.EqualFold(payloadSite, authSite) {
		rcv.metrics.AssignmentDenials.Add(1)
		rcv.writeJSONError(w, http.StatusForbidden, ErrCodeAgentNotAssigned, "Payload site claim does not match authoritative assignment")
		return
	}

	env.AgentID = assignCtx.AgentID
	env.TenantID = assignCtx.TenantID
	env.SiteID = assignCtx.SiteID
	env.ReceivingSensorID = assignCtx.SensorID
	env.AssignmentGeneration = assignCtx.Generation

	replayID := ReplayIdentity{
		TenantID:      assignCtx.TenantID,
		AgentID:       assignCtx.AgentID,
		AgentStreamID: env.AgentStreamID,
		BatchID:       env.BatchID,
	}
	batchChecksum := ComputeBatchChecksum(env.Records)
	repDecision, cachedAck := rcv.replay.Check(replayID, env.FirstSequence, env.LastSequence, batchChecksum)
	if repDecision == ReplayExact {
		rcv.metrics.ReplayExactHits.Add(1)
		rcv.writeJSON(w, http.StatusOK, cachedAck)
		return
	}
	if repDecision == ReplayConflict {
		rcv.metrics.ReplayConflicts.Add(1)
		rcv.writeJSONError(w, http.StatusConflict, ErrCodeReplayConflict, "Batch ID was previously processed with conflicting contents or sequence range")
		return
	}

	logContext := map[string]any{
		"batch_id":       env.BatchID,
		"schema_version": env.SchemaVersion,
	}
	if env.SchemaVersion == SchemaVersionV2 && env.AgentStreamID != "" {
		logContext["agent_stream_id"] = env.AgentStreamID
	}

	result, err := rcv.sink.AcceptBatch(r.Context(), env)
	if err != nil {
		if IsDurableReplayConflict(err) {
			rcv.metrics.ReplayConflicts.Add(1)
			rcv.writeJSONError(w, http.StatusConflict, ErrCodeReplayConflict, "Agent sequence range was previously accepted with conflicting contents")
			return
		}
		if IsStreamStaleOrFenced(err) {
			rcv.metrics.ReplayConflicts.Add(1)
			logContext["reason_class"] = "stale_or_fenced"
			rcv.logger.Warn("Agent stream stale or fenced",
				"agent_id", assignCtx.AgentID,
				"event_code", ErrCodeStreamStaleOrFenced,
				"safe_context", logContext)
			rcv.writeJSONError(w, http.StatusConflict, ErrCodeStreamStaleOrFenced, "Agent stream is stale or fenced")
			return
		}
		if IsAssignmentGenerationStale(err) {
			rcv.metrics.AssignmentGenerationStale.Add(1)
			logContext["reason_class"] = "assignment_generation_stale"
			rcv.logger.Warn("Agent assignment generation stale",
				"agent_id", assignCtx.AgentID,
				"event_code", ErrCodeAssignmentGenerationStale,
				"safe_context", logContext)
			rcv.writeJSONError(w, http.StatusConflict, ErrCodeAssignmentGenerationStale, "Agent assignment generation is stale relative to durable local fence")
			return
		}
		if IsLegacyStreamClosed(err) {
			rcv.metrics.ReplayConflicts.Add(1)
			logContext["reason_class"] = "legacy_stream_closed"
			rcv.logger.Warn("Legacy agent stream closed",
				"agent_id", assignCtx.AgentID,
				"event_code", ErrCodeLegacyStreamClosed,
				"safe_context", logContext)
			rcv.writeJSONError(w, http.StatusConflict, ErrCodeLegacyStreamClosed, "Legacy v1 agent stream is closed")
			return
		}
		if strings.Contains(err.Error(), ErrCodeStreamOwnerCorrupt) {
			logContext["reason_class"] = "lineage_integrity_corrupt"
			rcv.logger.Error("Agent stream lineage owner state is corrupt",
				"agent_id", assignCtx.AgentID,
				"event_code", ErrCodeStreamOwnerCorrupt,
				"safe_context", logContext)
			rcv.writeJSONError(w, http.StatusConflict, ErrCodeStreamOwnerCorrupt, "Agent stream lineage state is corrupt")
			return
		}
		rcv.metrics.SinkFailures.Add(1)
		logContext["reason_class"] = "sink_failure"
		rcv.logger.Error("Acceptance sink refused or failed to process batch",
			"agent_id", assignCtx.AgentID,
			"event_code", ErrCodeSinkFailed,
			"safe_context", logContext)
		rcv.writeJSONError(w, http.StatusServiceUnavailable, ErrCodeSinkFailed, "Sensor acceptance sink unavailable")
		return
	}
	if result.AcceptedThrough < env.FirstSequence || result.AcceptedThrough > env.LastSequence {
		rcv.metrics.SinkFailures.Add(1)
		rcv.writeJSONError(w, http.StatusInternalServerError, ErrCodeInternalError, "Acceptance sink returned watermark outside submitted sequence range")
		return
	}
	ack := DeliveryAck{Status: "ACCEPTED", AcceptedThroughSequence: result.AcceptedThrough, AgentID: assignCtx.AgentID, BatchID: env.BatchID, CorrelationID: env.CorrelationID}
	rcv.replay.Record(replayID, env.FirstSequence, env.LastSequence, batchChecksum, ack)
	rcv.metrics.AcceptedBatches.Add(1)
	rcv.metrics.AcceptedRecords.Add(int64(len(env.Records)))
	rcv.metrics.LastAckedSequence.Store(result.AcceptedThrough)
	rcv.writeJSON(w, http.StatusOK, ack)
}

func isApplicationJSON(ct string) bool {
	ct = strings.TrimSpace(strings.ToLower(ct))
	if ct == "" {
		return false
	}
	mediaType, _, _ := strings.Cut(ct, ";")
	return strings.TrimSpace(mediaType) == "application/json"
}

func requireVerifiedClientLeaf(tlsState *tls.ConnectionState) (*x509.Certificate, []*x509.Certificate, error) {
	if tlsState == nil {
		return nil, nil, errors.New(ErrCodeAuthRequired + ": TLS connection state is missing")
	}
	if len(tlsState.PeerCertificates) == 0 || tlsState.PeerCertificates[0] == nil {
		return nil, nil, errors.New(ErrCodeAuthRequired + ": peer certificate is missing")
	}
	if len(tlsState.VerifiedChains) == 0 || len(tlsState.VerifiedChains[0]) == 0 || tlsState.VerifiedChains[0][0] == nil {
		return nil, nil, errors.New(ErrCodeAuthInvalid + ": verified client certificate chain is required")
	}
	chain := tlsState.VerifiedChains[0]
	return chain[0], chain, nil
}

func validateAssignmentContext(assignCtx AssignmentContext, authAgent AuthenticatedAgentIdentity, receivingSensorID string) error {
	if !assignCtx.Assigned {
		return errors.New("assignment not authorized")
	}
	if assignCtx.Generation < 1 || assignCtx.Generation > MAX_SAFE_SEQUENCE {
		return errors.New("assignment generation must be in 1..MAX_SAFE_SEQUENCE")
	}
	if strings.TrimSpace(assignCtx.TenantID) == "" {
		return errors.New("assignment tenant is empty")
	}
	authoritativeAgentID := strings.TrimSpace(assignCtx.AgentID)
	if authoritativeAgentID == "" {
		return errors.New("assignment agent is empty")
	}
	if id := strings.TrimSpace(authAgent.AgentID); id != "" && id != authoritativeAgentID {
		return errors.New("assignment agent does not match authenticated agent")
	}
	if strings.TrimSpace(assignCtx.SensorID) != strings.TrimSpace(receivingSensorID) {
		return errors.New("assignment sensor does not match receiving sensor")
	}
	return nil
}

func (rcv *Receiver) writeJSONError(w http.ResponseWriter, status int, code, message string) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(ErrorResponse{Status: "ERROR", Code: code, Message: message})
}

func (rcv *Receiver) writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

// claimedHostID reads the delivery's host ID the way Core will: from each record's payload, or from
// its first observation when the payload has none. It is inconsistent when hosts disagree, or when a
// record names none although the delivery holds Agent collections or names a host elsewhere.
func claimedHostID(records []DeliveryRecord) (string, bool) {
	found, missing, collections := "", false, false
	for _, record := range records {
		payload := payloadObject(record.Payload)
		_, isCollection := payload["observations"]
		collections = collections || isCollection
		var observations []json.RawMessage
		_ = json.Unmarshal(payload["observations"], &observations)
		host := jsonText(payload["hostId"])
		if host == "" && len(observations) > 0 {
			host = jsonText(jsonObject(observations[0])["hostId"])
		}
		if host == "" {
			missing = true
			continue
		}
		if found != "" && host != found {
			return "", false
		}
		for _, observation := range observations {
			if observed := jsonText(jsonObject(observation)["hostId"]); observed != "" && observed != host {
				return "", false
			}
		}
		found = host
	}
	return found, !missing || (found == "" && !collections)
}

// payloadObject accepts the two forms Core accepts: an object, or a string holding one.
func payloadObject(raw json.RawMessage) map[string]json.RawMessage {
	var text string
	if json.Unmarshal(raw, &text) == nil {
		raw = json.RawMessage(text)
	}
	return jsonObject(raw)
}

// jsonObject keeps keys case sensitive, unlike decoding into a struct.
func jsonObject(raw json.RawMessage) map[string]json.RawMessage {
	var object map[string]json.RawMessage
	_ = json.Unmarshal(raw, &object)
	return object
}

// jsonText matches Core's text reading of a scalar value.
func jsonText(raw json.RawMessage) string {
	var text string
	if json.Unmarshal(raw, &text) == nil {
		return strings.TrimSpace(text)
	}
	value := strings.TrimSpace(string(raw))
	if value == "null" || strings.HasPrefix(value, "{") || strings.HasPrefix(value, "[") {
		return ""
	}
	return value
}
