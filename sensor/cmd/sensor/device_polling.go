package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"reflect"
	"slices"
	"strings"
	"time"

	"platform/sensor/internal/coreclient"
	protocolicmp "platform/sensor/internal/protocol/icmp"
	protocolsnmp "platform/sensor/internal/protocol/snmp"
	sensorruntime "platform/sensor/internal/runtime"
	"platform/sensor/internal/scheduler"
)

const (
	devicePollRefresh     = 10 * time.Second
	devicePollMinInterval = 10
	devicePollMaxInterval = 86400
	devicePollMaxEntries  = 256
)

type devicePollState struct {
	assignment coreclient.PollAssignment
	next       time.Time
	submitted  bool
}

type devicePoller struct {
	sensorID     string
	tenantID     string
	capabilities []sensorruntime.Capability
	maxPayload   int
	fetch        func(context.Context) (*coreclient.PollAssignments, error)
	submit       labPollSubmitter
	retire       labPollRetirer
	logger       *slog.Logger
	assignments  map[scheduler.AssignmentKey]*devicePollState
	lastRefresh  time.Time
	sequence     uint64
}

func hasPollCapability(capabilities []sensorruntime.Capability) bool {
	return slices.Contains(capabilities, sensorruntime.CapabilitySNMP) ||
		slices.Contains(capabilities, sensorruntime.CapabilityICMP)
}

func devicePollKey(a coreclient.PollAssignment) scheduler.AssignmentKey {
	prefix := "device-poll:snmp:"
	if a.Protocol == "ICMP" {
		prefix = "device-poll:icmp:"
	}
	return scheduler.AssignmentKey(prefix + a.EntityID)
}

func (p *devicePoller) supportsProtocol(protocol string) bool {
	if len(p.capabilities) == 0 {
		return protocol == "SNMP" || protocol == "ICMP"
	}
	switch protocol {
	case "SNMP":
		return slices.Contains(p.capabilities, sensorruntime.CapabilitySNMP)
	case "ICMP":
		return slices.Contains(p.capabilities, sensorruntime.CapabilityICMP)
	default:
		return false
	}
}

func validateDevicePollAssignment(supports func(string) bool, a coreclient.PollAssignment) error {
	if !supports(a.Protocol) ||
		a.AssignmentVersion == 0 || a.AssignmentVersion > labPollMaxVersion ||
		a.IntervalSeconds < devicePollMinInterval || a.IntervalSeconds > devicePollMaxInterval ||
		a.WindowStart.IsZero() || !a.WindowEnd.After(a.WindowStart) {
		return errors.New("device polling assignment plan is invalid")
	}
	ip := net.ParseIP(a.Address)
	switch a.Protocol {
	case "SNMP":
		if a.Port < 1 || a.Port > 65535 || !slices.Equal(a.OIDs, labPollOIDs) {
			return errors.New("SNMP polling assignment plan is invalid")
		}
		if a.SNMPCredentials == nil {
			return errors.New("SNMP polling credentials are required")
		}
		if _, _, err := mapSNMPCredentials(a.SNMPCredentials); err != nil {
			return err
		}
		switch a.AddressType {
		case "IPV4":
			if ip == nil || ip.To4() == nil || strings.Contains(a.Address, ":") {
				return errors.New("polling IPv4 address is invalid")
			}
		case "IPV6":
			if ip == nil || !strings.Contains(a.Address, ":") {
				return errors.New("polling IPv6 address is invalid")
			}
		case "FQDN":
			if !isValidPollFQDN(a.Address, ip) {
				return errors.New("polling FQDN is invalid")
			}
		default:
			return errors.New("polling address type is invalid")
		}
		if ip != nil && isProhibitedPollIP(ip) {
			return errors.New("SNMP polling target address is prohibited")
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
		case "FQDN":
			if !isValidPollFQDN(a.Address, ip) {
				return errors.New("ICMP polling FQDN is invalid")
			}
		default:
			return errors.New("ICMP polling requires IPV4, IPV6, or FQDN address")
		}
		if ip != nil && isProhibitedPollIP(ip) {
			return errors.New("ICMP polling target address is prohibited")
		}
	default:
		return errors.New("polling assignment protocol is unsupported")
	}
	return nil
}

func isValidPollFQDN(host string, parsed net.IP) bool {
	if parsed != nil || len(host) > 253 || !strings.Contains(host, ".") {
		return false
	}
	for _, label := range strings.Split(host, ".") {
		if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for _, ch := range label {
			if !((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') ||
				(ch >= '0' && ch <= '9') || ch == '-') {
				return false
			}
		}
	}
	return true
}

func isProhibitedPollIP(ip net.IP) bool {
	return ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified() || ip.IsLoopback()
}

func mapSNMPCredentials(c *coreclient.PollSNMPCredentials) (protocolsnmp.Version, protocolsnmp.Credentials, error) {
	if c == nil {
		return "", protocolsnmp.Credentials{}, errors.New("missing SNMP credentials")
	}
	switch c.Version {
	case "v1":
		if string(c.Community) == "" {
			return "", protocolsnmp.Credentials{}, errors.New("SNMPv1 community is empty")
		}
		return protocolsnmp.Version1, protocolsnmp.Credentials{
			Community: &protocolsnmp.CommunityCredentials{Community: c.Community},
		}, nil
	case "v2c":
		if string(c.Community) == "" {
			return "", protocolsnmp.Credentials{}, errors.New("SNMPv2c community is empty")
		}
		return protocolsnmp.Version2c, protocolsnmp.Credentials{
			Community: &protocolsnmp.CommunityCredentials{Community: c.Community},
		}, nil
	case "v3":
		if strings.TrimSpace(c.Username) == "" {
			return "", protocolsnmp.Credentials{}, errors.New("SNMPv3 username is required")
		}
		var sec protocolsnmp.SecurityLevel
		switch c.SecurityLevel {
		case "noAuthNoPriv":
			sec = protocolsnmp.SecurityNoAuthNoPriv
		case "authNoPriv":
			sec = protocolsnmp.SecurityAuthNoPriv
		case "authPriv":
			sec = protocolsnmp.SecurityAuthPriv
		default:
			return "", protocolsnmp.Credentials{}, errors.New("unsupported SNMPv3 security level")
		}
		authAlg, err := mapSNMPAuthAlg(c.AuthProtocol)
		if err != nil && sec != protocolsnmp.SecurityNoAuthNoPriv {
			return "", protocolsnmp.Credentials{}, err
		}
		privAlg, err := mapSNMPPrivAlg(c.PrivProtocol)
		if err != nil && sec == protocolsnmp.SecurityAuthPriv {
			return "", protocolsnmp.Credentials{}, err
		}
		return protocolsnmp.Version3, protocolsnmp.Credentials{
			V3: &protocolsnmp.V3Credentials{
				Username:        c.Username,
				SecurityLevel:   sec,
				AuthProtocol:    authAlg,
				AuthSecret:      c.AuthPassword,
				PrivacyProtocol: privAlg,
				PrivacySecret:   c.PrivPassword,
			},
		}, nil
	default:
		return "", protocolsnmp.Credentials{}, errors.New("unsupported SNMP version")
	}
}

func mapSNMPAuthAlg(raw string) (protocolsnmp.AuthProtocol, error) {
	switch strings.ToUpper(strings.TrimSpace(raw)) {
	case "", "NONE":
		return protocolsnmp.AuthNone, nil
	case "MD5":
		return protocolsnmp.AuthMD5, nil
	case "SHA1", "SHA":
		return protocolsnmp.AuthSHA1, nil
	case "SHA256":
		return protocolsnmp.AuthSHA256, nil
	case "SHA512":
		return protocolsnmp.AuthSHA512, nil
	default:
		return "", errors.New("unsupported SNMPv3 auth protocol")
	}
}

func mapSNMPPrivAlg(raw string) (protocolsnmp.PrivacyProtocol, error) {
	switch strings.ToUpper(strings.TrimSpace(raw)) {
	case "", "NONE":
		return protocolsnmp.PrivacyNone, nil
	case "DES":
		return protocolsnmp.PrivacyDES, nil
	case "AES128", "AES":
		return protocolsnmp.PrivacyAES, nil
	case "AES256":
		return protocolsnmp.PrivacyAES256, nil
	default:
		return "", errors.New("unsupported SNMPv3 privacy protocol")
	}
}

func filterDevicePollAssignments(
	sensorID, tenantID string,
	supports func(string) bool,
	response *coreclient.PollAssignments,
	logger *slog.Logger,
) (*coreclient.PollAssignments, error) {
	if response == nil {
		return nil, nil
	}
	if response.SchemaVersion != 1 || response.SensorID != sensorID ||
		!labPollUUID.MatchString(response.TenantID) ||
		(tenantID != "" && response.TenantID != tenantID) {
		return nil, errors.New("device polling response identity or schema mismatch")
	}
	if len(response.Assignments) > devicePollMaxEntries {
		return nil, errors.New("too many device polling assignments")
	}
	seen := make(map[scheduler.AssignmentKey]struct{}, len(response.Assignments))
	valid := make([]coreclient.PollAssignment, 0, len(response.Assignments))
	for _, a := range response.Assignments {
		if a.SensorID != sensorID ||
			!labPollUUID.MatchString(a.GrantID) ||
			!labPollUUID.MatchString(a.EntityID) ||
			!labPollUUID.MatchString(a.EndpointID) {
			return nil, errors.New("device polling assignment identity is invalid")
		}
		if !supports(a.Protocol) {
			if logger != nil {
				logger.Warn("Ignoring device polling assignment for unsupported protocol",
					"error_code", "SENSOR_DEVICE_POLL_UNSUPPORTED_PROTOCOL",
					"grant_id", a.GrantID)
			}
			continue
		}
		if err := validateDevicePollAssignment(supports, a); err != nil {
			if logger != nil {
				logger.Warn("Ignoring invalid device polling assignment",
					"error_code", "SENSOR_DEVICE_POLL_ASSIGNMENT_INVALID",
					"grant_id", a.GrantID)
			}
			continue
		}
		key := devicePollKey(a)
		if _, dup := seen[key]; dup {
			return nil, errors.New("duplicate device polling assignment for entity and protocol")
		}
		seen[key] = struct{}{}
		valid = append(valid, a)
	}
	return &coreclient.PollAssignments{
		SchemaVersion: response.SchemaVersion,
		TenantID:      response.TenantID,
		SensorID:      response.SensorID,
		Assignments:   valid,
	}, nil
}

func (p *devicePoller) remove(key scheduler.AssignmentKey) error {
	state, exists := p.assignments[key]
	if !exists {
		return nil
	}
	if state.submitted && p.retire != nil {
		if err := p.retire.RetireAssignment(key, state.assignment.AssignmentVersion); err != nil {
			return err
		}
		if err := p.retire.ForgetAssignmentFence(key, state.assignment.AssignmentVersion); err != nil {
			return err
		}
	}
	delete(p.assignments, key)
	return nil
}

func (p *devicePoller) clear() {
	for key := range p.assignments {
		if err := p.remove(key); err != nil && p.logger != nil {
			p.logger.Error("Device polling assignment retirement failed",
				"error_code", "SENSOR_DEVICE_POLL_RETIRE_FAILED")
		}
	}
}

func (p *devicePoller) apply(response *coreclient.PollAssignments) bool {
	next := make(map[scheduler.AssignmentKey]coreclient.PollAssignment)
	if response != nil {
		p.tenantID = response.TenantID
		for _, a := range response.Assignments {
			next[devicePollKey(a)] = a
		}
	}
	for key, state := range p.assignments {
		a, exists := next[key]
		if exists && reflect.DeepEqual(state.assignment, a) {
			continue
		}
		if err := p.remove(key); err != nil {
			if p.logger != nil {
				p.logger.Error("Device polling assignment retirement failed",
					"error_code", "SENSOR_DEVICE_POLL_RETIRE_FAILED")
			}
			return false
		}
	}
	for key, a := range next {
		if _, exists := p.assignments[key]; !exists {
			p.assignments[key] = &devicePollState{assignment: a}
		}
	}
	return true
}

func (p *devicePoller) tick(ctx context.Context, now time.Time) {
	if ctx.Err() != nil {
		return
	}
	if p.lastRefresh.IsZero() || !now.Before(p.lastRefresh.Add(devicePollRefresh)) {
		p.lastRefresh = now
		fetchCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
		response, err := p.fetch(fetchCtx)
		cancel()
		if ctx.Err() != nil {
			return
		}
		var filtered *coreclient.PollAssignments
		if err == nil {
			filtered, err = filterDevicePollAssignments(p.sensorID, p.tenantID, p.supportsProtocol, response, p.logger)
		}
		if err != nil {
			p.clear()
			if p.logger != nil {
				p.logger.Warn("Device polling refresh failed; active polling jobs cleared",
					"error_code", "SENSOR_DEVICE_POLL_REFRESH_FAILED")
			}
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
			if err := p.remove(key); err != nil && p.logger != nil {
				p.logger.Error("Device polling assignment retirement failed",
					"error_code", "SENSOR_DEVICE_POLL_RETIRE_FAILED")
			}
			continue
		}
		if now.Before(a.WindowStart) || now.Before(state.next) {
			continue
		}
		state.next = now.Add(time.Duration(a.IntervalSeconds) * time.Second)
		p.submitOne(ctx, state, key, now)
	}
}

func (p *devicePoller) submitOne(ctx context.Context, state *devicePollState, key scheduler.AssignmentKey, now time.Time) {
	a := state.assignment
	leaseDuration := labPollLease
	if half := time.Duration(a.IntervalSeconds) * time.Second / 2; half > 5*time.Second && half < leaseDuration {
		leaseDuration = half
	}
	lease := now.Add(leaseDuration)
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
		version, creds, credErr := mapSNMPCredentials(a.SNMPCredentials)
		if credErr != nil {
			if p.logger != nil {
				p.logger.Warn("Device polling credentials unavailable",
					"error_code", "SENSOR_DEVICE_POLL_CREDENTIAL_INVALID",
					"grant_id", a.GrantID)
			}
			return
		}
		requestTimeout := 2 * time.Second
		if timeout < requestTimeout {
			requestTimeout = timeout
		}
		oids := labInterfaceOIDs
		if version == protocolsnmp.Version1 {
			oids = labV1InterfaceOIDs
		}
		jobKind = protocolsnmp.SchedulerJobKind
		payload, err = protocolsnmp.EncodeSchedulerPayload(protocolsnmp.Request{
			Target:           a.Address,
			Port:             a.Port,
			Version:          version,
			Credentials:      creds,
			OIDs:             append([]string(nil), oids...),
			HostResourceOIDs: append([]string(nil), labHostResourceOIDs...),
			Operation:        protocolsnmp.OperationGet,
			Timeout:          requestTimeout,
			ExecutionTimeout: timeout,
			Retry:            protocolsnmp.RetryPolicy{MaxAttempts: 1},
			Limits: protocolsnmp.Limits{
				MaxOIDs: len(oids), MaxWalkEntries: labHostResourceMaxWalkEntries, MaxBulkRepetitions: 1,
				MaxResults: labHostResourceMaxWalkEntries, MaxResultBytes: 65536,
			},
			CorrelationID: jobID,
		})
	case "ICMP":
		icmpTarget, ipVersion, resolveErr := resolveICMPTarget(ctx, a)
		if resolveErr != nil {
			if p.logger != nil {
				p.logger.Warn("ICMP target resolution failed",
					"error_code", "SENSOR_DEVICE_POLL_TARGET_UNRESOLVED",
					"grant_id", a.GrantID)
			}
			return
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
			Target:                 icmpTarget,
			IPVersion:              ipVersion,
			Samples:                samples,
			TimeoutMillis:          sampleTimeout.Milliseconds(),
			IntervalMillis:         interval.Milliseconds(),
			PayloadBytes:           labICMPPayloadSize,
			ExecutionTimeoutMillis: timeout.Milliseconds(),
		})
	default:
		return
	}

	if err != nil || len(payload) > p.maxPayload {
		if p.logger != nil {
			p.logger.Warn("Device polling payload rejected",
				"error_code", "SENSOR_DEVICE_POLL_PAYLOAD_INVALID", "grant_id", a.GrantID)
		}
		return
	}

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
		if p.logger != nil {
			p.logger.Warn("Device polling job was not admitted",
				"error_code", "SENSOR_DEVICE_POLL_SUBMIT_FAILED", "grant_id", a.GrantID)
		}
		return
	}
	if p.logger != nil {
		p.logger.Info("Device polling job submitted",
			"event_code", "SENSOR_DEVICE_POLL_SUBMITTED",
			"grant_id", a.GrantID, "entity_id", a.EntityID, "correlation_id", jobID)
	}
}

func resolveICMPTarget(ctx context.Context, a coreclient.PollAssignment) (string, int, error) {
	switch a.AddressType {
	case "IPV4":
		return a.Address, 4, nil
	case "IPV6":
		return a.Address, 6, nil
	case "FQDN":
		lookupCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
		defer cancel()
		addrs, err := net.DefaultResolver.LookupIPAddr(lookupCtx, a.Address)
		if err != nil {
			return "", 0, err
		}
		for _, addr := range addrs {
			if ip4 := addr.IP.To4(); ip4 != nil && !isProhibitedPollIP(ip4) {
				return ip4.String(), 4, nil
			}
		}
		for _, addr := range addrs {
			if addr.IP != nil && addr.IP.To4() == nil && !isProhibitedPollIP(addr.IP) {
				return addr.IP.String(), 6, nil
			}
		}
		return "", 0, errors.New("FQDN did not resolve to a permitted ICMP IP address")
	default:
		return "", 0, errors.New("unsupported ICMP address type")
	}
}

func (p *devicePoller) run(ctx context.Context) {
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
