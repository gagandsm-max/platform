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
	"sync"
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
	// 500 devices, each with SNMP and companion ICMP. Core enforces the same bound.
	devicePollMaxEntries = 1000
	// New assignments beyond this many are spread over their interval instead of starting together.
	devicePollBurst = 16
	// How long polling continues on the last assignments while Core is temporarily unreachable.
	devicePollGrace     = 15 * time.Minute
	devicePollResolvers = 16
)

type devicePollResult int

const (
	devicePollDone devicePollResult = iota
	devicePollRetry
	devicePollBusy
)

type devicePollState struct {
	assignment coreclient.PollAssignment
	next       time.Time
	submitted  bool

	// Resolved ICMP target for a host name, refreshed in the background.
	resolved   string
	ipVersion  int
	resolvedAt time.Time
	resolving  bool
}

type devicePollResolution struct {
	state     *devicePollState
	target    string
	ipVersion int
	err       error
	at        time.Time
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
	lastSuccess  time.Time
	lastBusyLog  time.Time
	sequence     uint64
	maxTracked   int

	resolve      func(context.Context, coreclient.PollAssignment) (string, int, error)
	resolveMu    sync.Mutex
	resolutions  []devicePollResolution
	resolving    int
	resolveGroup sync.WaitGroup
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
					"entity_id", a.EntityID)
			}
			continue
		}
		if err := validateDevicePollAssignment(supports, a); err != nil {
			if logger != nil {
				logger.Warn("Ignoring invalid device polling assignment",
					"error_code", "SENSOR_DEVICE_POLL_ASSIGNMENT_INVALID",
					"entity_id", a.EntityID)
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
		// A rejected first job may have left nothing to retire; a full table must not block removal.
		if err := p.retire.RetireAssignment(key, state.assignment.AssignmentVersion); err != nil &&
			!scheduler.IsCode(err, scheduler.CodeTrackingCapacity) {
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

func (p *devicePoller) apply(response *coreclient.PollAssignments, now time.Time) bool {
	next := make(map[scheduler.AssignmentKey]coreclient.PollAssignment)
	if response != nil {
		p.tenantID = response.TenantID
		assignments := response.Assignments
		if p.maxTracked > 0 && len(assignments) > p.maxTracked {
			// Core lists the oldest first, so the same assignments keep running.
			assignments = assignments[:p.maxTracked]
			if p.logger != nil {
				p.logger.Error("Device polling assignments exceed the scheduler's tracked assignment limit; the newest are not polled",
					"error_code", "SENSOR_DEVICE_POLL_CAPACITY_EXCEEDED")
			}
		}
		for _, a := range assignments {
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
	var added []scheduler.AssignmentKey
	for key := range next {
		if _, exists := p.assignments[key]; !exists {
			added = append(added, key)
		}
	}
	slices.Sort(added)
	for i, key := range added {
		state := &devicePollState{assignment: next[key]}
		if len(added) > devicePollBurst {
			interval := time.Duration(state.assignment.IntervalSeconds) * time.Second
			state.next = now.Add(interval * time.Duration(i) / time.Duration(len(added)))
		}
		p.assignments[key] = state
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
		if err != nil && (coreclient.IsTransient(err) || coreclient.IsCode(err, coreclient.CodeDeadlineExceeded)) &&
			!p.lastSuccess.IsZero() && now.Sub(p.lastSuccess) < devicePollGrace {
			if p.logger != nil {
				p.logger.Warn("Device polling refresh failed; continuing with the last assignments",
					"error_code", "SENSOR_DEVICE_POLL_REFRESH_STALE")
			}
			p.submitDue(ctx, now)
			return
		}
		var filtered *coreclient.PollAssignments
		if err == nil {
			filtered, err = filterDevicePollAssignments(p.sensorID, p.tenantID, p.supportsProtocol, response, p.logger)
		}
		if err != nil {
			p.lastSuccess = time.Time{}
			p.clear()
			if p.logger != nil {
				p.logger.Warn("Device polling refresh failed; active polling jobs cleared",
					"error_code", "SENSOR_DEVICE_POLL_REFRESH_FAILED")
			}
			return
		}
		if !p.apply(filtered, now) {
			p.lastSuccess = time.Time{}
			p.clear()
			return
		}
		p.lastSuccess = now
	}
	p.submitDue(ctx, now)
}

func (p *devicePoller) submitDue(ctx context.Context, now time.Time) {
	p.collectResolutions()
	var due []scheduler.AssignmentKey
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
		due = append(due, key)
	}
	// Longest waiting first, so a full scheduler delays devices evenly.
	slices.SortFunc(due, func(x, y scheduler.AssignmentKey) int {
		if c := p.assignments[x].next.Compare(p.assignments[y].next); c != 0 {
			return c
		}
		return strings.Compare(string(x), string(y))
	})
	for _, key := range due {
		state := p.assignments[key]
		switch p.submitOne(ctx, state, key, now) {
		case devicePollRetry:
			continue
		case devicePollBusy:
			// Leave this and later jobs due, to be tried again on the next tick.
			if p.logger != nil && now.Sub(p.lastBusyLog) >= time.Minute {
				p.lastBusyLog = now
				p.logger.Warn("Device polling is behind; the scheduler is full",
					"error_code", "SENSOR_DEVICE_POLL_BACKLOG", "entity_id", state.assignment.EntityID)
			}
			return
		}
		interval := time.Duration(state.assignment.IntervalSeconds) * time.Second
		// Keep the original phase so spread assignments stay spread.
		if state.next.IsZero() || now.Sub(state.next) >= interval {
			state.next = now.Add(interval)
		} else {
			state.next = state.next.Add(interval)
		}
	}
}

func (p *devicePoller) collectResolutions() {
	p.resolveMu.Lock()
	done := p.resolutions
	p.resolutions = nil
	p.resolveMu.Unlock()
	for _, r := range done {
		p.resolving--
		s := r.state
		s.resolving = false
		s.resolved, s.ipVersion, s.resolvedAt = r.target, r.ipVersion, r.at
		if r.err != nil {
			s.resolved = ""
			s.next = r.at.Add(time.Duration(s.assignment.IntervalSeconds) * time.Second)
			if p.logger != nil {
				p.logger.Warn("ICMP target resolution failed",
					"error_code", "SENSOR_DEVICE_POLL_TARGET_UNRESOLVED", "entity_id", s.assignment.EntityID)
			}
		}
	}
}

// icmpTarget resolves host names off the polling loop, so slow DNS delays only those devices.
func (p *devicePoller) icmpTarget(ctx context.Context, s *devicePollState, now time.Time) (string, int, bool) {
	if s.assignment.AddressType != "FQDN" {
		target, version, err := resolveICMPTarget(ctx, s.assignment)
		return target, version, err == nil
	}
	interval := time.Duration(s.assignment.IntervalSeconds) * time.Second
	if s.resolved != "" && now.Sub(s.resolvedAt) < interval/2 {
		return s.resolved, s.ipVersion, true
	}
	if !s.resolving && p.resolving < devicePollResolvers {
		s.resolving = true
		p.resolving++
		resolve := p.resolve
		if resolve == nil {
			resolve = resolveICMPTarget
		}
		a := s.assignment
		p.resolveGroup.Add(1)
		go func() {
			defer p.resolveGroup.Done()
			target, version, err := resolve(ctx, a)
			p.resolveMu.Lock()
			p.resolutions = append(p.resolutions, devicePollResolution{s, target, version, err, now})
			p.resolveMu.Unlock()
		}()
	}
	return "", 0, false
}

func (p *devicePoller) submitOne(ctx context.Context, state *devicePollState, key scheduler.AssignmentKey, now time.Time) devicePollResult {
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
		return devicePollDone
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
					"entity_id", a.EntityID)
			}
			return devicePollDone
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
			InterfaceColumns: interfaceColumns(oids),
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
		icmpTarget, ipVersion, ok := p.icmpTarget(ctx, state, now)
		if !ok {
			return devicePollRetry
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
		return devicePollDone
	}

	if err != nil || len(payload) > p.maxPayload {
		if p.logger != nil {
			p.logger.Warn("Device polling payload rejected",
				"error_code", "SENSOR_DEVICE_POLL_PAYLOAD_INVALID", "entity_id", a.EntityID)
		}
		return devicePollDone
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
	if scheduler.IsCode(err, scheduler.CodeQueueFull) || scheduler.IsCode(err, scheduler.CodeTrackingCapacity) {
		return devicePollBusy
	}
	if err != nil {
		if p.logger != nil {
			p.logger.Warn("Device polling job was not admitted",
				"error_code", "SENSOR_DEVICE_POLL_SUBMIT_FAILED", "entity_id", a.EntityID)
		}
		return devicePollDone
	}
	if p.logger != nil {
		p.logger.Debug("Device polling job submitted",
			"event_code", "SENSOR_DEVICE_POLL_SUBMITTED",
			"entity_id", a.EntityID, "correlation_id", jobID)
	}
	return devicePollDone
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
	defer p.resolveGroup.Wait()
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

// interfaceColumns turns the plan's first-interface objects into the columns to read for all of them.
func interfaceColumns(oids []string) []string {
	columns := make([]string, len(oids))
	for i, oid := range oids {
		columns[i] = strings.TrimSuffix(oid, ".1")
	}
	return columns
}
