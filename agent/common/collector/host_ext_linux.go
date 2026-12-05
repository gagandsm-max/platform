//go:build linux

package collector

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"os"
	"strconv"
	"strings"
	"syscall"
	"time"

	"platform/agent/common/telemetry"
)

// float64ExactMax is the largest consecutive integer representable in IEEE-754
// binary64. Cumulative counters above this lose precision if coerced to float64
// before derivation (PASSING_PARAMETERS §2 / DEF-LNX-013).
const float64ExactMax = uint64(1<<53) - 1 // 9007199254740991

func exactCounterSample(metricKey, unit string, raw uint64, labels map[string]string) (telemetry.Sample, bool) {
	if raw > float64ExactMax {
		return telemetry.Sample{}, false
	}
	return telemetry.Sample{MetricKey: metricKey, Value: float64(raw), Unit: unit, Labels: labels}, true
}

// -----------------------------------------------------------------------------
// TCP / IP host protocol evidence (/proc/net/snmp, /proc/net/snmp6)
// -----------------------------------------------------------------------------

type TCPCollector struct {
	openSNMP  func() (io.ReadCloser, error)
	openSNMP6 func() (io.ReadCloser, error)
}

func NewTCPCollector() *TCPCollector {
	return &TCPCollector{
		openSNMP:  func() (io.ReadCloser, error) { return os.Open("/proc/net/snmp") },
		openSNMP6: func() (io.ReadCloser, error) { return os.Open("/proc/net/snmp6") },
	}
}

func (c *TCPCollector) Name() string { return "tcp" }

func (c *TCPCollector) Collect(ctx context.Context) ([]telemetry.Sample, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}

	var samples []telemetry.Sample

	openSNMP := c.openSNMP
	if openSNMP == nil {
		openSNMP = func() (io.ReadCloser, error) { return os.Open("/proc/net/snmp") }
	}
	f, err := openSNMP()
	if err != nil {
		samples = append(samples, telemetry.Sample{MetricKey: "system.tcp.available", Value: 0, Unit: "bool"})
	} else {
		data, readErr := readBounded(f, snmpReadLimit, "NETSNMP")
		_ = f.Close()
		if readErr != nil {
			return nil, readErr
		}
		parsed, parseErr := parseNetSNMP(strings.NewReader(string(data)))
		if parseErr != nil {
			return nil, parseErr
		}
		samples = append(samples, parsed...)
		samples = append(samples, telemetry.Sample{MetricKey: "system.tcp.available", Value: 1, Unit: "bool"})
	}

	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}

	openSNMP6 := c.openSNMP6
	if openSNMP6 == nil {
		openSNMP6 = func() (io.ReadCloser, error) { return os.Open("/proc/net/snmp6") }
	}
	f6, err := openSNMP6()
	if err != nil {
		samples = append(samples, telemetry.Sample{MetricKey: "system.ip.v6.available", Value: 0, Unit: "bool"})
		return samples, nil
	}
	data6, readErr := readBounded(f6, snmpReadLimit, "NETSNMP6")
	_ = f6.Close()
	if readErr != nil {
		return nil, readErr
	}
	parsed6, parseErr := parseNetSNMP6(strings.NewReader(string(data6)))
	if parseErr != nil {
		return nil, parseErr
	}
	samples = append(samples, parsed6...)
	samples = append(samples, telemetry.Sample{MetricKey: "system.ip.v6.available", Value: 1, Unit: "bool"})
	return samples, nil
}

func parseNetSNMP(r io.Reader) ([]telemetry.Sample, error) {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 0, 1024), procTokenLimit)
	var header []string
	var samples []telemetry.Sample
	var precisionLoss int

	for scanner.Scan() {
		fields := strings.Fields(scanner.Text())
		if len(fields) < 2 {
			continue
		}
		proto := strings.TrimSuffix(fields[0], ":")
		if proto != "Tcp" && proto != "Ip" {
			header = nil
			continue
		}
		if looksLikeSNMPHeader(fields[1:]) {
			header = fields[1:]
			continue
		}
		if header == nil || len(fields)-1 != len(header) {
			header = nil
			continue
		}
		for i, name := range header {
			val, err := strconv.ParseUint(fields[i+1], 10, 64)
			if err != nil {
				continue
			}
			metric, ok := snmpMetric(proto, name)
			if !ok {
				continue
			}
			if s, ok := exactCounterSample(metric, "count", val, nil); ok {
				samples = append(samples, s)
			} else {
				precisionLoss++
			}
		}
		header = nil
	}
	if err := scanner.Err(); err != nil {
		return nil, fmt.Errorf("NETSNMP_SCAN_FAILED: %w", err)
	}
	if precisionLoss > 0 {
		samples = append(samples, telemetry.Sample{
			MetricKey: "system.tcp.counter_precision_loss",
			Value:     float64(precisionLoss),
			Unit:      "count",
		})
	}
	return samples, nil
}

func looksLikeSNMPHeader(fields []string) bool {
	for _, f := range fields {
		if _, err := strconv.ParseUint(f, 10, 64); err == nil {
			return false
		}
	}
	return true
}

func snmpMetric(proto, name string) (string, bool) {
	switch proto {
	case "Tcp":
		switch name {
		case "RetransSegs":
			return "system.tcp.retrans_segs", true
		case "InSegs":
			return "system.tcp.in_segs", true
		case "OutSegs":
			return "system.tcp.out_segs", true
		case "InErrs":
			return "system.tcp.in_errs", true
		case "OutRsts":
			return "system.tcp.out_rsts", true
		case "CurrEstab":
			return "system.tcp.curr_estab", true
		case "ActiveOpens":
			return "system.tcp.active_opens", true
		case "PassiveOpens":
			return "system.tcp.passive_opens", true
		case "AttemptFails":
			return "system.tcp.attempt_fails", true
		case "EstabResets":
			return "system.tcp.estab_resets", true
		}
	case "Ip":
		switch name {
		case "InReceives":
			return "system.ip.v4.in_receives", true
		case "InDelivers":
			return "system.ip.v4.in_delivers", true
		case "OutRequests":
			return "system.ip.v4.out_requests", true
		case "InDiscards":
			return "system.ip.v4.in_discards", true
		case "OutDiscards":
			return "system.ip.v4.out_discards", true
		case "InAddrErrors":
			return "system.ip.v4.in_addr_errors", true
		case "InHdrErrors":
			return "system.ip.v4.in_hdr_errors", true
		case "ForwDatagrams":
			return "system.ip.v4.forward_datagrams", true
		}
	}
	return "", false
}

func parseNetSNMP6(r io.Reader) ([]telemetry.Sample, error) {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 0, 1024), procTokenLimit)
	var samples []telemetry.Sample
	var precisionLoss int
	wanted := map[string]string{
		"Ip6InReceives":  "system.ip.v6.in_receives",
		"Ip6InDelivers":  "system.ip.v6.in_delivers",
		"Ip6OutRequests": "system.ip.v6.out_requests",
		"Ip6InDiscards":  "system.ip.v6.in_discards",
		"Ip6OutDiscards": "system.ip.v6.out_discards",
		"Ip6InHdrErrors": "system.ip.v6.in_hdr_errors",
		"Ip6InAddrErrors": "system.ip.v6.in_addr_errors",
	}
	for scanner.Scan() {
		fields := strings.Fields(scanner.Text())
		if len(fields) < 2 {
			continue
		}
		metric, ok := wanted[fields[0]]
		if !ok {
			continue
		}
		val, err := strconv.ParseUint(fields[1], 10, 64)
		if err != nil {
			continue
		}
		if s, ok := exactCounterSample(metric, "count", val, nil); ok {
			samples = append(samples, s)
		} else {
			precisionLoss++
		}
	}
	if err := scanner.Err(); err != nil {
		return nil, fmt.Errorf("NETSNMP6_SCAN_FAILED: %w", err)
	}
	if precisionLoss > 0 {
		samples = append(samples, telemetry.Sample{
			MetricKey: "system.ip.v6.counter_precision_loss",
			Value:     float64(precisionLoss),
			Unit:      "count",
		})
	}
	return samples, nil
}

// -----------------------------------------------------------------------------
// Host OS / kernel identity
// -----------------------------------------------------------------------------

type HostIdentityCollector struct {
	openOSRelease func() (io.ReadCloser, error)
	uname         func(*syscall.Utsname) error
}

func NewHostIdentityCollector() *HostIdentityCollector {
	return &HostIdentityCollector{
		openOSRelease: func() (io.ReadCloser, error) { return os.Open("/etc/os-release") },
		uname:         syscall.Uname,
	}
}

func (c *HostIdentityCollector) Name() string { return "hostidentity" }

func (c *HostIdentityCollector) Collect(ctx context.Context) ([]telemetry.Sample, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}

	var samples []telemetry.Sample

	openOS := c.openOSRelease
	if openOS == nil {
		openOS = func() (io.ReadCloser, error) { return os.Open("/etc/os-release") }
	}
	f, err := openOS()
	if err != nil {
		samples = append(samples, telemetry.Sample{MetricKey: "system.os.release.available", Value: 0, Unit: "bool"})
	} else {
		data, readErr := readBounded(f, osReleaseLimit, "OSRELEASE")
		_ = f.Close()
		if readErr != nil {
			return nil, readErr
		}
		id, version, pretty := parseOSRelease(string(data))
		if id != "" {
			samples = append(samples, telemetry.Sample{
				MetricKey: "system.os.id",
				Value:     1,
				Unit:      "identity",
				Labels:    map[string]string{"id": truncateLabel(id)},
			})
		}
		if version != "" {
			samples = append(samples, telemetry.Sample{
				MetricKey: "system.os.version",
				Value:     1,
				Unit:      "identity",
				Labels:    map[string]string{"version": truncateLabel(version)},
			})
		}
		if pretty != "" {
			samples = append(samples, telemetry.Sample{
				MetricKey: "system.os.pretty_name",
				Value:     1,
				Unit:      "identity",
				Labels:    map[string]string{"name": truncateLabel(pretty)},
			})
		}
		avail := 0.0
		if id != "" || version != "" || pretty != "" {
			avail = 1
		}
		samples = append(samples, telemetry.Sample{MetricKey: "system.os.release.available", Value: avail, Unit: "bool"})
	}

	unameFn := c.uname
	if unameFn == nil {
		unameFn = syscall.Uname
	}
	var uts syscall.Utsname
	if err := unameFn(&uts); err != nil {
		samples = append(samples, telemetry.Sample{MetricKey: "system.kernel.available", Value: 0, Unit: "bool"})
		return samples, nil
	}
	release := utsString(uts.Release[:])
	sysname := utsString(uts.Sysname[:])
	machine := utsString(uts.Machine[:])
	if release != "" {
		samples = append(samples, telemetry.Sample{
			MetricKey: "system.kernel.release",
			Value:     1,
			Unit:      "identity",
			Labels:    map[string]string{"release": truncateLabel(release)},
		})
	}
	if sysname != "" {
		samples = append(samples, telemetry.Sample{
			MetricKey: "system.kernel.sysname",
			Value:     1,
			Unit:      "identity",
			Labels:    map[string]string{"sysname": truncateLabel(sysname)},
		})
	}
	if machine != "" {
		samples = append(samples, telemetry.Sample{
			MetricKey: "system.kernel.machine",
			Value:     1,
			Unit:      "identity",
			Labels:    map[string]string{"machine": truncateLabel(machine)},
		})
	}
	samples = append(samples, telemetry.Sample{MetricKey: "system.kernel.available", Value: 1, Unit: "bool"})
	return samples, nil
}

func parseOSRelease(in string) (id, version, pretty string) {
	for _, line := range strings.Split(in, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		key, val, ok := strings.Cut(line, "=")
		if !ok {
			continue
		}
		val = strings.Trim(val, `"'`)
		switch key {
		case "ID":
			id = val
		case "VERSION_ID":
			version = val
		case "PRETTY_NAME":
			pretty = val
		}
	}
	return id, version, pretty
}

func utsString(b []int8) string {
	buf := make([]byte, 0, len(b))
	for _, c := range b {
		if c == 0 {
			break
		}
		buf = append(buf, byte(c))
	}
	return string(buf)
}

func truncateLabel(v string) string {
	const max = 128
	if len(v) <= max {
		return v
	}
	return v[:max]
}

// -----------------------------------------------------------------------------
// Time synchronization quality evidence
// -----------------------------------------------------------------------------

type TimeSyncCollector struct {
	statTimesyncMarker func() (os.FileInfo, error)
	now                func() time.Time
	adjtimex           func(*syscall.Timex) (int, error)
}

func NewTimeSyncCollector() *TimeSyncCollector {
	return &TimeSyncCollector{
		statTimesyncMarker: func() (os.FileInfo, error) {
			return os.Stat("/run/systemd/timesync/synchronized")
		},
		now:      time.Now,
		adjtimex: syscall.Adjtimex,
	}
}

func (c *TimeSyncCollector) Name() string { return "timesync" }

func (c *TimeSyncCollector) Collect(ctx context.Context) ([]telemetry.Sample, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}

	var samples []telemetry.Sample

	statFn := c.statTimesyncMarker
	if statFn == nil {
		statFn = func() (os.FileInfo, error) { return os.Stat("/run/systemd/timesync/synchronized") }
	}
	nowFn := c.now
	if nowFn == nil {
		nowFn = time.Now
	}
	fi, err := statFn()
	if err != nil {
		samples = append(samples, telemetry.Sample{MetricKey: "system.time.sync.marker_available", Value: 0, Unit: "bool"})
	} else {
		ageMs := nowFn().UTC().Sub(fi.ModTime().UTC()).Milliseconds()
		if ageMs < 0 {
			ageMs = 0
		}
		// Agent-ingress qualified sync age bound from PASSING_PARAMETERS: 0..300000.
		if ageMs > 300000 {
			ageMs = 300000
		}
		samples = append(samples,
			telemetry.Sample{MetricKey: "system.time.sync.marker_available", Value: 1, Unit: "bool"},
			telemetry.Sample{MetricKey: "system.time.sync.age_ms", Value: float64(ageMs), Unit: "ms"},
		)
	}

	adj := c.adjtimex
	if adj == nil {
		adj = syscall.Adjtimex
	}
	var timex syscall.Timex
	state, err := adj(&timex)
	if err != nil {
		samples = append(samples, telemetry.Sample{MetricKey: "system.time.adjtimex.available", Value: 0, Unit: "bool"})
		return samples, nil
	}
	// maxerror is microseconds in timex; convert to ms with checked bound.
	maxErrMs := timex.Maxerror / 1000
	if maxErrMs < 0 {
		maxErrMs = 0
	}
	if maxErrMs > 5000 {
		// Preserve evidence but clamp to qualified ingress contract upper bound for the gauge.
		maxErrMs = 5000
	}
	synchronized := 0.0
	if state >= 0 && state <= 4 {
		// Linux TIME_OK, TIME_INS, TIME_DEL, TIME_OOP and TIME_WAIT (0..4)
		// are synchronized/leap-second states. TIME_ERROR (5) and unknown
		// states must not become healthy merely because the syscall succeeded.
		synchronized = 1
	}
	samples = append(samples,
		telemetry.Sample{MetricKey: "system.time.adjtimex.available", Value: 1, Unit: "bool"},
		telemetry.Sample{MetricKey: "system.time.clock_max_error_ms", Value: float64(maxErrMs), Unit: "ms"},
		telemetry.Sample{MetricKey: "system.time.synchronized", Value: synchronized, Unit: "bool"},
		telemetry.Sample{MetricKey: "system.time.adjtimex.status", Value: float64(timex.Status), Unit: "bitmask"},
	)
	return samples, nil
}
