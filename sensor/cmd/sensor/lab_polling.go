package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"slices"
	"strings"
	"time"

	"platform/sensor/internal/config"
	"platform/sensor/internal/coreclient"
	protocolicmp "platform/sensor/internal/protocol/icmp"
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
)

const (
	labPollRefresh     = 10 * time.Second
	labPollInterval    = 30 * time.Second
	labPollLease       = 20 * time.Second
	labPollMax         = 8
	labPollMaxVersion  = uint64(9007199254740991)
	labICMPSamples                 = 3
	labICMPTimeout                 = time.Second
	labICMPInterval                = 100 * time.Millisecond
	labICMPPayloadSize             = 32
	labHostResourceMaxWalkEntries  = 128
)

var (
	labPollUUID      = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)
	labInterfaceOIDs = []string{
		".1.3.6.1.2.1.2.2.1.8.1",
		".1.3.6.1.2.1.31.1.1.1.6.1",
		".1.3.6.1.2.1.31.1.1.1.10.1",
	}
	// SNMPv1 (RFC 1157/2576) has no Counter64 type, so query 32-bit IF-MIB counters instead.
	labV1InterfaceOIDs = []string{
		".1.3.6.1.2.1.2.2.1.8.1",
		".1.3.6.1.2.1.2.2.1.10.1",
		".1.3.6.1.2.1.2.2.1.16.1",
	}
	labHostResourceOIDs = []string{
		".1.3.6.1.2.1.25.3.3.1.2",
		".1.3.6.1.2.1.25.2.3.1.2",
		".1.3.6.1.2.1.25.2.3.1.5",
		".1.3.6.1.2.1.25.2.3.1.6",
	}
	labPollOIDs = append(append([]string(nil), labInterfaceOIDs...), labHostResourceOIDs...)
)

type labPollSubmitter interface {
	Submit(scheduler.Job) (scheduler.Submission, error)
}

type labPollRetirer interface {
	RetireAssignment(scheduler.AssignmentKey, uint64) error
	ForgetAssignmentFence(scheduler.AssignmentKey, uint64) error
}

type labPollState struct {
	assignment coreclient.PollAssignment
	next       time.Time
	submitted  bool
}

type labPoller struct {
	sensorID       string
	tenantID       string
	credentialFile string
	capabilities   []sensorruntime.Capability
	maxPayload     int
	fetch          func(context.Context) (*coreclient.PollAssignments, error)
	submit         labPollSubmitter
	retire         labPollRetirer
	logger         *slog.Logger
	assignments    map[scheduler.AssignmentKey]*labPollState
	lastRefresh    time.Time
	sequence       uint64
}

func labPollingFile(cfg *config.Config, getenv func(string) string) (string, bool, error) {
	switch getenv("PLATFORM_LAB_POLLING_ENABLED") {
	case "", "false":
		return "", false, nil
	case "true":
	default:
		return "", false, errors.New("PLATFORM_LAB_POLLING_ENABLED must be true or false")
	}
	if cfg.Environment != "poc-lab" || getenv("PLATFORM_ENV") != "poc-lab" {
		return "", false, errors.New("lab polling requires PLATFORM_ENV=poc-lab")
	}
	hasSNMP := slices.Contains(cfg.Runtime.EnabledCapabilities, sensorruntime.CapabilitySNMP)
	hasICMP := slices.Contains(cfg.Runtime.EnabledCapabilities, sensorruntime.CapabilityICMP)
	if cfg.Runtime.Role != sensorruntime.RoleNetwork || (!hasSNMP && !hasICMP) {
		return "", false, errors.New("lab polling requires the NETWORK role with SNMP or ICMP enabled")
	}
	file := getenv("PLATFORM_LAB_SNMP_COMMUNITY_FILE")
	if !hasSNMP && file == "" {
		return "", true, nil
	}
	if !filepath.IsAbs(file) {
		return "", false, errors.New("lab polling requires an absolute PLATFORM_LAB_SNMP_COMMUNITY_FILE")
	}
	if _, err := readLabSNMPCommunity(file); err != nil {
		return "", false, err
	}
	return file, true, nil
}

func readLabSNMPCommunity(path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", errors.New("SNMP credential file is unreadable")
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return "", errors.New("SNMP credential file must be a regular file")
	}
	if info.Mode().Perm()&0o077 != 0 {
		return "", errors.New("SNMP credential file must not grant group or other permissions")
	}
	data, err := io.ReadAll(io.LimitReader(f, 258))
	if err != nil {
		return "", errors.New("SNMP credential file is unreadable")
	}
	value := strings.TrimSuffix(string(data), "\n")
	value = strings.TrimSuffix(value, "\r")
	if len(value) == 0 || len(value) > 255 || strings.IndexFunc(value, func(r rune) bool {
		return r < 0x20 || r == 0x7f
	}) >= 0 {
		return "", errors.New("SNMP credential file content is invalid")
	}
	return value, nil
}

func labPollKey(a coreclient.PollAssignment) scheduler.AssignmentKey {
	prefix := "lab-poll:snmp:"
	if a.Protocol == "ICMP" {
		prefix = "lab-poll:icmp:"
	}
	return scheduler.AssignmentKey(prefix + a.EntityID)
}

func (p *labPoller) supportsProtocol(protocol string) bool {
	if len(p.capabilities) == 0 {
		return protocol == "SNMP" && p.credentialFile != ""
	}
	switch protocol {
	case "SNMP":
		return slices.Contains(p.capabilities, sensorruntime.CapabilitySNMP) && p.credentialFile != ""
	case "ICMP":
		return slices.Contains(p.capabilities, sensorruntime.CapabilityICMP)
	default:
		return false
	}
}

func validateLabPollAssignmentEntry(supports func(string) bool, a coreclient.PollAssignment) error {
	if !supports(a.Protocol) ||
		a.AssignmentVersion == 0 || a.AssignmentVersion > labPollMaxVersion ||
		a.IntervalSeconds != int(labPollInterval/time.Second) ||
		a.WindowStart.IsZero() || !a.WindowEnd.After(a.WindowStart) {
		return errors.New("polling assignment plan is invalid")
	}
	ip := net.ParseIP(a.Address)
	switch a.Protocol {
	case "SNMP":
		if a.Port < 1 || a.Port > 65535 || !slices.Equal(a.OIDs, labPollOIDs) {
			return errors.New("polling assignment plan is invalid")
		}
		switch a.AddressType {
		case "IPV4":
			if ip == nil || ip.To4() == nil || strings.Contains(a.Address, ":") {
				return errors.New("polling address is invalid")
			}
		case "IPV6":
			if ip == nil || !strings.Contains(a.Address, ":") {
				return errors.New("polling address is invalid")
			}
		case "FQDN":
			if ip != nil || len(a.Address) > 253 || !strings.Contains(a.Address, ".") {
				return errors.New("polling address is invalid")
			}
			for _, label := range strings.Split(a.Address, ".") {
				if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
					return errors.New("polling address is invalid")
				}
				for _, ch := range label {
					if !((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') ||
						(ch >= '0' && ch <= '9') || ch == '-') {
						return errors.New("polling address is invalid")
					}
				}
			}
		default:
			return errors.New("polling address type is invalid")
		}
	case "ICMP":
		if a.Port != 0 || len(a.OIDs) != 0 {
			return errors.New("ICMP polling assignment plan is invalid")
		}
		switch a.AddressType {
		case "IPV4":
			if ip == nil || ip.To4() == nil || strings.Contains(a.Address, ":") {
				return errors.New("ICMP polling address is invalid")
			}
		case "IPV6":
			if ip == nil || ip.To4() != nil || !strings.Contains(a.Address, ":") {
				return errors.New("ICMP polling address is invalid")
			}
		default:
			return errors.New("ICMP polling requires IPV4 or IPV6 address")
		}
		if ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified() || ip.IsLoopback() {
			return errors.New("ICMP polling target address is prohibited")
		}
	default:
		return errors.New("polling assignment protocol is unsupported")
	}
	return nil
}

func filterLabPollAssignmentsForPoller(sensorID, tenantID string, supports func(string) bool, response *coreclient.PollAssignments, logger *slog.Logger) (*coreclient.PollAssignments, error) {
	if response == nil {
		return nil, nil
	}
	if response.SchemaVersion != 1 || response.SensorID != sensorID ||
		!labPollUUID.MatchString(response.TenantID) ||
		(tenantID != "" && response.TenantID != tenantID) {
		return nil, errors.New("polling response identity or schema mismatch")
	}
	if len(response.Assignments) > labPollMax {
		return nil, errors.New("too many polling assignments")
	}
	entities := make(map[string]bool)
	grants := make(map[string]bool)
	filtered := make([]coreclient.PollAssignment, 0, len(response.Assignments))
	for _, a := range response.Assignments {
		if a.SensorID != sensorID || !labPollUUID.MatchString(a.GrantID) ||
			!labPollUUID.MatchString(a.EntityID) || !labPollUUID.MatchString(a.EndpointID) {
			return nil, errors.New("polling assignment identity is invalid")
		}
		if entities[a.EntityID] || grants[a.GrantID] {
			return nil, errors.New("duplicate polling assignment")
		}
		entities[a.EntityID] = true
		grants[a.GrantID] = true
		if err := validateLabPollAssignmentEntry(supports, a); err != nil {
			if logger != nil {
				logger.Warn("Lab polling assignment skipped",
					"error_code", "SENSOR_LAB_POLL_ASSIGNMENT_SKIPPED",
					"grant_id", a.GrantID, "entity_id", a.EntityID,
					"protocol", a.Protocol, "reason", err.Error())
			}
			continue
		}
		filtered = append(filtered, a)
	}
	return &coreclient.PollAssignments{
		SchemaVersion: response.SchemaVersion,
		TenantID:      response.TenantID,
		SensorID:      response.SensorID,
		Assignments:   filtered,
	}, nil
}

func validateLabPollAssignmentsForPoller(sensorID, tenantID string, supports func(string) bool, response *coreclient.PollAssignments) error {
	filtered, err := filterLabPollAssignmentsForPoller(sensorID, tenantID, supports, response, nil)
	if err != nil {
		return err
	}
	if filtered != nil && len(filtered.Assignments) != len(response.Assignments) {
		return errors.New("polling assignment plan is invalid")
	}
	return nil
}

func validateLabPollAssignments(sensorID, tenantID string, response *coreclient.PollAssignments) error {
	return validateLabPollAssignmentsForPoller(sensorID, tenantID, func(proto string) bool {
		return proto == "SNMP" || proto == "ICMP"
	}, response)
}

func (p *labPoller) remove(key scheduler.AssignmentKey) error {
	state, ok := p.assignments[key]
	if !ok {
		return nil
	}
	if state.submitted {
		if err := p.retire.RetireAssignment(key, state.assignment.AssignmentVersion); err != nil {
			return err
		}
		// Core issues a new, higher generation for every replacement grant.
		if err := p.retire.ForgetAssignmentFence(key, state.assignment.AssignmentVersion); err != nil {
			return err
		}
	}
	delete(p.assignments, key)
	return nil
}

func (p *labPoller) clear() {
	for key := range p.assignments {
		if err := p.remove(key); err != nil {
			p.logger.Error("Lab polling assignment retirement failed",
				"error_code", "SENSOR_LAB_POLL_RETIRE_FAILED")
		}
	}
}

func (p *labPoller) tick(ctx context.Context, now time.Time) {
	if ctx.Err() != nil {
		return
	}
	if p.lastRefresh.IsZero() || !now.Before(p.lastRefresh.Add(labPollRefresh)) {
		p.lastRefresh = now
		fetchCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
		response, err := p.fetch(fetchCtx)
		cancel()
		if ctx.Err() != nil {
			return
		}
		var filtered *coreclient.PollAssignments
		if err == nil {
			filtered, err = filterLabPollAssignmentsForPoller(p.sensorID, p.tenantID, p.supportsProtocol, response, p.logger)
		}
		if err != nil {
			// Fail closed: without a current authoritative response, stop polling.
			p.clear()
			p.logger.Warn("Lab polling refresh failed; polling assignments stopped",
				"error_code", "SENSOR_LAB_POLL_REFRESH_FAILED")
			return
		}
		if !p.apply(filtered) {
			p.clear()
			return
		}
	}

	for key, state := range p.assignments {
		a := state.assignment
		if !now.Before(a.WindowEnd) {
			if err := p.remove(key); err != nil {
				p.logger.Error("Lab polling assignment retirement failed",
					"error_code", "SENSOR_LAB_POLL_RETIRE_FAILED")
			}
			continue
		}
		if now.Before(a.WindowStart) || now.Before(state.next) {
			continue
		}
		state.next = now.Add(labPollInterval)
		p.submitOne(state, key, now)
	}
}

func (p *labPoller) apply(response *coreclient.PollAssignments) bool {
	next := make(map[scheduler.AssignmentKey]coreclient.PollAssignment)
	if response != nil {
		p.tenantID = response.TenantID
		for _, a := range response.Assignments {
			next[labPollKey(a)] = a
		}
	}
	for key, state := range p.assignments {
		a, exists := next[key]
		if exists && reflect.DeepEqual(state.assignment, a) {
			continue
		}
		if exists && a.AssignmentVersion <= state.assignment.AssignmentVersion {
			p.logger.Warn("Lab polling received a stale or conflicting assignment",
				"error_code", "SENSOR_LAB_POLL_STALE_ASSIGNMENT")
			return false
		}
		if err := p.remove(key); err != nil {
			p.logger.Error("Lab polling assignment retirement failed",
				"error_code", "SENSOR_LAB_POLL_RETIRE_FAILED")
			return false
		}
	}
	for key, a := range next {
		if _, exists := p.assignments[key]; !exists {
			p.assignments[key] = &labPollState{assignment: a}
		}
	}
	return true
}

type labICMPPayload struct {
	SchemaVersion          int    `json:"schemaVersion"`
	Target                 string `json:"target"`
	IPVersion              int    `json:"ipVersion"`
	Samples                int    `json:"samples"`
	TimeoutMillis          int64  `json:"timeoutMillis"`
	IntervalMillis         int64  `json:"intervalMillis"`
	PayloadBytes           int    `json:"payloadBytes"`
	ExecutionTimeoutMillis int64  `json:"executionTimeoutMillis"`
}

func (p *labPoller) submitOne(state *labPollState, key scheduler.AssignmentKey, now time.Time) {
	a := state.assignment
	lease := now.Add(labPollLease)
	if a.WindowEnd.Before(lease) {
		lease = a.WindowEnd
	}
	timeout := 10 * time.Second
	if remaining := lease.Sub(now); remaining < timeout {
		timeout = remaining.Truncate(time.Millisecond)
	}
	if timeout <= 0 {
		return
	}

	var (
		jobKind scheduler.JobKind
		payload []byte
		err     error
	)
	p.sequence++
	jobID := fmt.Sprintf("%s-%d-%d", a.GrantID, now.UnixNano(), p.sequence)

	switch a.Protocol {
	case "SNMP":
		community, credErr := readLabSNMPCommunity(p.credentialFile)
		if credErr != nil {
			p.logger.Warn("Lab polling credential unavailable",
				"error_code", "SENSOR_LAB_POLL_CREDENTIAL_UNAVAILABLE")
			return
		}
		requestTimeout := 2 * time.Second
		if timeout < requestTimeout {
			requestTimeout = timeout
		}
		jobKind = protocolsnmp.SchedulerJobKind
		payload, err = protocolsnmp.EncodeSchedulerPayload(protocolsnmp.Request{
			Target:           a.Address,
			Port:             a.Port,
			Version:          protocolsnmp.Version2c,
			Credentials:      protocolsnmp.Credentials{Community: &protocolsnmp.CommunityCredentials{Community: protocolsnmp.Secret(community)}},
			OIDs:             append([]string(nil), labInterfaceOIDs...),
			HostResourceOIDs: append([]string(nil), labHostResourceOIDs...),
			Operation:        protocolsnmp.OperationGet,
			Timeout:          requestTimeout,
			ExecutionTimeout: timeout,
			Retry:            protocolsnmp.RetryPolicy{MaxAttempts: 1},
			Limits: protocolsnmp.Limits{
				MaxOIDs: len(labInterfaceOIDs), MaxWalkEntries: labHostResourceMaxWalkEntries, MaxBulkRepetitions: 1,
				MaxResults: labHostResourceMaxWalkEntries, MaxResultBytes: 65536,
			},
			CorrelationID: jobID,
		})
	case "ICMP":
		ipVersion := 4
		if a.AddressType == "IPV6" {
			ipVersion = 6
		}
		samples := labICMPSamples
		sampleTimeout := labICMPTimeout
		interval := labICMPInterval
		if sampleTimeout*time.Duration(samples) > timeout {
			sampleTimeout = timeout / time.Duration(samples)
			if sampleTimeout <= 0 {
				samples = 1
				sampleTimeout = timeout
			}
			interval = 0
		} else if time.Duration(samples)*sampleTimeout+time.Duration(samples-1)*interval > timeout {
			interval = 0
		}
		jobKind = protocolicmp.JobKind
		payload, err = json.Marshal(labICMPPayload{
			SchemaVersion:          1,
			Target:                 a.Address,
			IPVersion:              ipVersion,
			Samples:                samples,
			TimeoutMillis:          sampleTimeout.Milliseconds(),
			IntervalMillis:         interval.Milliseconds(),
			PayloadBytes:           labICMPPayloadSize,
			ExecutionTimeoutMillis: timeout.Milliseconds(),
		})
	default:
		p.logger.Warn("Lab polling protocol unsupported",
			"error_code", "SENSOR_LAB_POLL_PAYLOAD_INVALID", "grant_id", a.GrantID)
		return
	}
	if err != nil || len(payload) > p.maxPayload {
		p.logger.Warn("Lab polling payload rejected",
			"error_code", "SENSOR_LAB_POLL_PAYLOAD_INVALID", "grant_id", a.GrantID)
		return
	}
	// The scheduler can retain assignment tracking even when it rejects a job.
	// Mark the attempt so removal always retires any scheduler state.
	state.submitted = true
	_, err = p.submit.Submit(scheduler.Job{
		JobID:             scheduler.JobID(jobID),
		AssignmentKey:     key,
		TenantID:          scheduler.TenantID(p.tenantID),
		EntityID:          scheduler.EntityID(a.EntityID),
		Kind:              jobKind,
		Class:             scheduler.ClassNetworkPoll,
		AssignmentVersion: a.AssignmentVersion,
		LeaseExpiresAt:    lease,
		Timeout:           timeout,
		Payload:           payload,
	})
	if err != nil {
		p.logger.Warn("Lab polling job was not admitted",
			"error_code", "SENSOR_LAB_POLL_SUBMIT_FAILED", "grant_id", a.GrantID)
		return
	}
	p.logger.Info("Lab polling job submitted",
		"event_code", "SENSOR_LAB_POLL_SUBMITTED",
		"grant_id", a.GrantID, "entity_id", a.EntityID, "correlation_id", jobID)
}

func (p *labPoller) run(ctx context.Context) {
	defer p.clear()
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	p.tick(ctx, time.Now())
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			p.tick(ctx, time.Now())
		}
	}
}
