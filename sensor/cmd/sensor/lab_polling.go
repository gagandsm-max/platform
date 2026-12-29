package main

import (
	"context"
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
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
)

const (
	labPollRefresh    = 10 * time.Second
	labPollInterval   = 30 * time.Second
	labPollLease      = 20 * time.Second
	labPollMax        = 8
	labPollMaxVersion = uint64(9007199254740991)
)

var (
	labPollUUID = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)
	labPollOIDs = []string{
		".1.3.6.1.2.1.2.2.1.8.1",
		".1.3.6.1.2.1.31.1.1.1.6.1",
		".1.3.6.1.2.1.31.1.1.1.10.1",
	}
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
	if cfg.Runtime.Role != sensorruntime.RoleNetwork ||
		!slices.Contains(cfg.Runtime.EnabledCapabilities, sensorruntime.CapabilitySNMP) {
		return "", false, errors.New("lab polling requires the NETWORK role with SNMP enabled")
	}
	file := getenv("PLATFORM_LAB_SNMP_COMMUNITY_FILE")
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
	return scheduler.AssignmentKey("lab-poll:snmp:" + a.EntityID)
}

func validateLabPollAssignments(sensorID, tenantID string, response *coreclient.PollAssignments) error {
	if response == nil {
		return nil
	}
	if response.SchemaVersion != 1 || response.SensorID != sensorID ||
		!labPollUUID.MatchString(response.TenantID) ||
		(tenantID != "" && response.TenantID != tenantID) {
		return errors.New("polling response identity or schema mismatch")
	}
	if len(response.Assignments) > labPollMax {
		return errors.New("too many polling assignments")
	}
	entities := make(map[string]bool)
	grants := make(map[string]bool)
	for _, a := range response.Assignments {
		if a.SensorID != sensorID || !labPollUUID.MatchString(a.GrantID) ||
			!labPollUUID.MatchString(a.EntityID) || !labPollUUID.MatchString(a.EndpointID) {
			return errors.New("polling assignment identity is invalid")
		}
		if entities[a.EntityID] || grants[a.GrantID] {
			return errors.New("duplicate polling assignment")
		}
		entities[a.EntityID] = true
		grants[a.GrantID] = true
		if a.Protocol != "SNMP" || a.Port < 1 || a.Port > 65535 ||
			a.AssignmentVersion == 0 || a.AssignmentVersion > labPollMaxVersion ||
			a.IntervalSeconds != int(labPollInterval/time.Second) ||
			!slices.Equal(a.OIDs, labPollOIDs) ||
			a.WindowStart.IsZero() || !a.WindowEnd.After(a.WindowStart) {
			return errors.New("polling assignment plan is invalid")
		}
		ip := net.ParseIP(a.Address)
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
	}
	return nil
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
		if err == nil {
			err = validateLabPollAssignments(p.sensorID, p.tenantID, response)
		}
		if err != nil {
			// Fail closed: without a current authoritative response, stop polling.
			p.clear()
			p.logger.Warn("Lab polling refresh failed; polling assignments stopped",
				"error_code", "SENSOR_LAB_POLL_REFRESH_FAILED")
			return
		}
		if !p.apply(response) {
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

func (p *labPoller) submitOne(state *labPollState, key scheduler.AssignmentKey, now time.Time) {
	a := state.assignment
	community, err := readLabSNMPCommunity(p.credentialFile)
	if err != nil {
		p.logger.Warn("Lab polling credential unavailable",
			"error_code", "SENSOR_LAB_POLL_CREDENTIAL_UNAVAILABLE")
		return
	}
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
	requestTimeout := 2 * time.Second
	if timeout < requestTimeout {
		requestTimeout = timeout
	}
	p.sequence++
	jobID := fmt.Sprintf("%s-%d-%d", a.GrantID, now.UnixNano(), p.sequence)
	payload, err := protocolsnmp.EncodeSchedulerPayload(protocolsnmp.Request{
		Target:           a.Address,
		Port:             a.Port,
		Version:          protocolsnmp.Version2c,
		Credentials:      protocolsnmp.Credentials{Community: &protocolsnmp.CommunityCredentials{Community: protocolsnmp.Secret(community)}},
		OIDs:             append([]string(nil), labPollOIDs...),
		Operation:        protocolsnmp.OperationGet,
		Timeout:          requestTimeout,
		ExecutionTimeout: timeout,
		Retry:            protocolsnmp.RetryPolicy{MaxAttempts: 1},
		Limits: protocolsnmp.Limits{
			MaxOIDs: 3, MaxWalkEntries: 3, MaxBulkRepetitions: 1,
			MaxResults: 3, MaxResultBytes: 65536,
		},
		CorrelationID: jobID,
	})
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
		Kind:              protocolsnmp.SchedulerJobKind,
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
