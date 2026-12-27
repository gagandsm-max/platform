package discovery

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/spool"
	"regexp"
	"time"
)

const maxDiscoveryResultBytes = 1024 * 1024
const discoveryResultType = "discovery.result.v1"

var receiptUUID = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)
var receiptHash = regexp.MustCompile(`^[a-f0-9]{64}$`)

type pendingResult struct {
	Submission    coreclient.DiscoveryResultSubmission `json:"submission"`
	CorrelationID string                               `json:"correlationId"`
}

// The existing DiskSpool owns fsync, restart recovery, sequence accounting and 80% protection.
func NewDurableService(sensorID string, client CoreDiscoveryClient, executor *Executor, interval time.Duration, logger *slog.Logger, results *spool.DiskSpool) (*Service, error) {
	if results == nil {
		return nil, fmt.Errorf("DISCOVERY_RESULT_STORE_UNAVAILABLE")
	}
	service := NewService(sensorID, client, executor, interval, logger)
	service.results = results
	return service, nil
}
func (s *Service) retainResult(submission coreclient.DiscoveryResultSubmission, correlation string) error {
	if submission.Evidence == nil {
		submission.Evidence = []coreclient.DiscoveryEvidencePayload{}
	}
	payload, err := json.Marshal(pendingResult{submission, correlation})
	if err != nil || len(payload) > maxDiscoveryResultBytes {
		return fmt.Errorf("DISCOVERY_RESULT_BOUND_EXCEEDED")
	}
	_, err = s.results.Append(spool.AppendRequest{Class: spool.ClassOperational, Type: discoveryResultType, Payload: payload, CreatedAt: time.Now()})
	return err
}
func (s *Service) deliverPending(ctx context.Context) error {
	if s.results == nil {
		return nil
	}
	batch, err := s.results.ReadBatch(1, maxDiscoveryResultBytes)
	if err != nil {
		return err
	}
	if len(batch.Records) == 0 {
		return nil
	}
	record := batch.Records[0]
	if record.Type != discoveryResultType || record.Class != spool.ClassOperational {
		return fmt.Errorf("DISCOVERY_RESULT_STORE_IDENTITY_INVALID")
	}
	var pending pendingResult
	decoder := json.NewDecoder(bytes.NewReader(record.Payload))
	decoder.DisallowUnknownFields()
	decoder.UseNumber()
	if err = decoder.Decode(&pending); err != nil || pending.Submission.RequestID == "" || len(pending.Submission.RequestID) > 128 || pending.Submission.AssignmentVersion == 0 || pending.Submission.AssignmentVersion > 9007199254740991 {
		return fmt.Errorf("DISCOVERY_PENDING_RESULT_INVALID")
	}
	ack, err := s.client.SubmitDiscoveryResults(ctx, pending.Submission, pending.CorrelationID)
	if err != nil {
		return err
	}
	if ack.RequestID != pending.Submission.RequestID || ack.AssignmentVersion != pending.Submission.AssignmentVersion || ack.SensorIdentity != s.sensorID || !receiptUUID.MatchString(ack.ReceiptID) || !receiptHash.MatchString(ack.ResultSHA256) {
		return fmt.Errorf("DISCOVERY_ACK_IDENTITY_INVALID")
	}
	if ack.Status != "ACCEPTED" && ack.Status != "ALREADY_ACCEPTED" && ack.Status != "STALE_EVIDENCE_RECORDED" {
		return fmt.Errorf("DISCOVERY_ACK_INVALID")
	}
	// Only this durable, request/generation/Sensor-bound receipt releases this spool sequence.
	return s.results.AcknowledgeThrough(record.Sequence)
}
