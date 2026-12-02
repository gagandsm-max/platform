//go:build linux

package collector

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"math"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	"platform/agent/common/telemetry"
)

// Engineering safety ceilings for Slice 2 scalar collectors — not customer sizing.
const (
	maxDiskIODevices    = 64
	maxNetInterfaces    = 64
	maxDeviceNameLen    = 64
	maxInterfaceNameLen = 64
	diskSectorBytes     = 512
	// Engineering safety ceilings for /proc scalar sources — not customer sizing.
	// Large multi-CPU / multi-NIC hosts need multi-MiB headroom; exceedances fail closed.
	procReadLimit  = 4 * 1024 * 1024
	procTokenLimit = 512 * 1024
	// Small bounded sources: PSI/meminfo/loadavg stay well under these values.
	psiReadLimit     = 16 * 1024
	meminfoReadLimit = 256 * 1024
	vmstatReadLimit  = 1024 * 1024
	mountsReadLimit  = 2 * 1024 * 1024
	snmpReadLimit    = 256 * 1024
	osReleaseLimit   = 16 * 1024
	unameReadLimit   = 4 * 1024
)

// -----------------------------------------------------------------------------
// Pressure (PSI) Collector
// -----------------------------------------------------------------------------

type PressureCollector struct{}

func NewPressureCollector() *PressureCollector { return &PressureCollector{} }

func (c *PressureCollector) Name() string { return "pressure" }

func (c *PressureCollector) Collect(ctx context.Context) ([]telemetry.Sample, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}

	var samples []telemetry.Sample
	for _, resource := range []string{"cpu", "memory", "io"} {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		default:
		}

		path := "/proc/pressure/" + resource
		f, err := os.Open(path)
		if err != nil {
			samples = append(samples, pressureAvailableSample(resource, false))
			continue
		}
		data, readErr := readBounded(f, psiReadLimit, "PSI")
		_ = f.Close()
		if readErr != nil {
			return nil, readErr
		}
		parsed, ok, parseErr := parsePSI(strings.NewReader(string(data)))
		if parseErr != nil {
			return nil, parseErr
		}
		if !ok {
			samples = append(samples, pressureAvailableSample(resource, false))
			continue
		}
		samples = append(samples, pressureSamples(resource, parsed)...)
		samples = append(samples, pressureAvailableSample(resource, true))
	}
	return samples, nil
}

type psiScope struct {
	avg10, avg60, avg300 float64
	total                uint64
	present              bool
}

type psiData struct {
	some, full psiScope
}

func parsePSI(r io.Reader) (psiData, bool, error) {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 0, 1024), procTokenLimit)
	var data psiData
	for scanner.Scan() {
		fields := strings.Fields(scanner.Text())
		if len(fields) < 5 {
			continue
		}
		scope := fields[0]
		avg10, ok10 := parsePSIField(fields, "avg10=")
		avg60, ok60 := parsePSIField(fields, "avg60=")
		avg300, ok300 := parsePSIField(fields, "avg300=")
		total, okTotal := parsePSITotal(fields, "total=")
		if !ok10 || !ok60 || !ok300 || !okTotal {
			continue
		}
		s := psiScope{avg10: avg10, avg60: avg60, avg300: avg300, total: total, present: true}
		switch scope {
		case "some":
			data.some = s
		case "full":
			data.full = s
		}
	}
	if err := scanner.Err(); err != nil {
		return psiData{}, false, fmt.Errorf("PSI_SCAN_FAILED: %w", err)
	}
	// Canonical requirement: at least one valid some/full scope.
	return data, data.some.present || data.full.present, nil
}

func parsePSIField(fields []string, prefix string) (float64, bool) {
	for _, f := range fields[1:] {
		if !strings.HasPrefix(f, prefix) {
			continue
		}
		v, err := strconv.ParseFloat(strings.TrimPrefix(f, prefix), 64)
		if err != nil {
			return 0, false
		}
		if math.IsNaN(v) || math.IsInf(v, 0) {
			return 0, false
		}
		return v, true
	}
	return 0, false
}

func parsePSITotal(fields []string, prefix string) (uint64, bool) {
	for _, f := range fields[1:] {
		if !strings.HasPrefix(f, prefix) {
			continue
		}
		v, err := strconv.ParseUint(strings.TrimPrefix(f, prefix), 10, 64)
		if err != nil {
			return 0, false
		}
		return v, true
	}
	return 0, false
}

func pressureSamples(resource string, data psiData) []telemetry.Sample {
	var out []telemetry.Sample
	appendScope := func(scope string, s psiScope) {
		if !s.present {
			return
		}
		labels := map[string]string{"resource": resource, "scope": scope}
		out = append(out,
			telemetry.Sample{MetricKey: "system.pressure.avg10", Value: s.avg10, Unit: "%", Labels: labels},
			telemetry.Sample{MetricKey: "system.pressure.avg60", Value: s.avg60, Unit: "%", Labels: labels},
			telemetry.Sample{MetricKey: "system.pressure.avg300", Value: s.avg300, Unit: "%", Labels: labels},
			telemetry.Sample{MetricKey: "system.pressure.total", Value: float64(s.total), Unit: "us", Labels: labels},
		)
	}
	appendScope("some", data.some)
	appendScope("full", data.full)
	return out
}

func pressureAvailableSample(resource string, available bool) telemetry.Sample {
	v := 0.0
	if available {
		v = 1.0
	}
	return telemetry.Sample{
		MetricKey: "system.pressure.available",
		Value:     v,
		Unit:      "bool",
		Labels:    map[string]string{"resource": resource},
	}
}

// -----------------------------------------------------------------------------
// Disk I/O Collector
// -----------------------------------------------------------------------------

type DiskIOCollector struct {
	openDiskstats func() (io.ReadCloser, error)
}

func NewDiskIOCollector() *DiskIOCollector {
	return &DiskIOCollector{openDiskstats: func() (io.ReadCloser, error) { return os.Open("/proc/diskstats") }}
}

func (c *DiskIOCollector) Name() string { return "diskio" }

func (c *DiskIOCollector) Collect(ctx context.Context) ([]telemetry.Sample, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}

	open := c.openDiskstats
	if open == nil {
		open = func() (io.ReadCloser, error) { return os.Open("/proc/diskstats") }
	}
	f, err := open()
	if err != nil {
		return nil, fmt.Errorf("DISKSTATS_READ_FAILED: %w", err)
	}
	defer f.Close()

	data, err := readBounded(f, procReadLimit, "DISKSTATS")
	if err != nil {
		return nil, err
	}
	devices, invalidRows, err := parseDiskstatsWithQuality(strings.NewReader(string(data)))
	if err != nil {
		return nil, err
	}
	omittedDevices := len(devices) - maxDiskIODevices
	devices = selectDiskDevices(devices, maxDiskIODevices)

	var samples []telemetry.Sample
	if omittedDevices > 0 {
		samples = append(samples, invalidRowsQualitySample("system.disk.collection.truncated_devices", omittedDevices))
	}
	if invalidRows > 0 {
		samples = append(samples, invalidRowsQualitySample("system.disk.collection.invalid_rows", invalidRows))
	}
	for _, d := range devices {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		default:
		}
		samples = append(samples, diskIOSamples(d)...)
	}
	return samples, nil
}

type diskstatsDevice struct {
	name            string
	readsCompleted  uint64
	readSectors     uint64
	readTicks       uint64
	writesCompleted uint64
	writeSectors    uint64
	writeTicks      uint64
	ioInProgress    uint64
	ioTicks         uint64
	weightedTicks   uint64
}

func parseDiskstats(r io.Reader) ([]diskstatsDevice, error) {
	devices, _, err := parseDiskstatsWithQuality(r)
	return devices, err
}

func parseDiskstatsWithQuality(r io.Reader) ([]diskstatsDevice, int, error) {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 0, 1024), procTokenLimit)
	var out []diskstatsDevice
	invalidRows := 0
	for scanner.Scan() {
		fields := strings.Fields(scanner.Text())
		// Blank lines are harmless. Nonblank rows without a usable identity
		// remain malformed source evidence, rather than a successful empty poll.
		if len(fields) == 0 {
			continue
		}
		if len(fields) < 3 {
			invalidRows++
			continue
		}
		name := fields[2]
		if len(name) > maxDeviceNameLen {
			invalidRows++
			continue
		}
		if !isEmittableBlockDevice(name) {
			continue
		}
		// major minor name + at least 11 I/O fields (through weighted time).
		if len(fields) < 14 {
			invalidRows++
			continue
		}
		vals := make([]uint64, 11)
		ok := true
		for i := 0; i < 11; i++ {
			v, err := strconv.ParseUint(fields[3+i], 10, 64)
			if err != nil {
				ok = false
				break
			}
			vals[i] = v
		}
		if !ok {
			invalidRows++
			continue
		}
		out = append(out, diskstatsDevice{
			name:            name,
			readsCompleted:  vals[0],
			readSectors:     vals[2],
			readTicks:       vals[3],
			writesCompleted: vals[4],
			writeSectors:    vals[6],
			writeTicks:      vals[7],
			ioInProgress:    vals[8],
			ioTicks:         vals[9],
			weightedTicks:   vals[10],
		})
	}
	if err := scanner.Err(); err != nil {
		return nil, 0, fmt.Errorf("DISKSTATS_SCAN_FAILED: %w", err)
	}
	return out, invalidRows, nil
}

func isEmittableBlockDevice(name string) bool {
	if name == "" || len(name) > maxDeviceNameLen {
		return false
	}
	// Unambiguous kernel pseudo devices only — no invented topology ownership.
	if strings.HasPrefix(name, "loop") || strings.HasPrefix(name, "ram") || strings.HasPrefix(name, "fd") {
		return false
	}
	return true
}

func selectDiskDevices(in []diskstatsDevice, limit int) []diskstatsDevice {
	if limit <= 0 {
		limit = maxDiskIODevices
	}
	sort.Slice(in, func(i, j int) bool { return in[i].name < in[j].name })
	if len(in) > limit {
		in = in[:limit]
	}
	return in
}

func diskIOSamples(d diskstatsDevice) []telemetry.Sample {
	labels := map[string]string{"device": d.name}
	var samples []telemetry.Sample
	var precisionLoss, overflow int
	appendCounter64 := func(key, unit string, raw uint64) {
		samples = append(samples, exactCounter64Sample(key, unit, raw, labels))
	}
	appendCounter64("system.disk.read.operations", "count", d.readsCompleted)
	appendCounter64("system.disk.write.operations", "count", d.writesCompleted)
	appendCounter64("system.disk.read.time", "ms", d.readTicks)
	appendCounter64("system.disk.write.time", "ms", d.writeTicks)
	if s, ok := exactCounterSample("system.disk.io.in_progress", "count", d.ioInProgress, labels); ok {
		samples = append(samples, s)
	} else {
		precisionLoss++
	}
	appendCounter64("system.disk.io.time", "ms", d.ioTicks)
	appendCounter64("system.disk.io.weighted_time", "ms", d.weightedTicks)
	if bytes, ok := sectorsToBytesUint(d.readSectors); ok {
		appendCounter64("system.disk.read.bytes", "bytes", bytes)
	} else {
		overflow++
	}
	if bytes, ok := sectorsToBytesUint(d.writeSectors); ok {
		appendCounter64("system.disk.write.bytes", "bytes", bytes)
	} else {
		overflow++
	}
	if precisionLoss > 0 {
		samples = append(samples, telemetry.Sample{
			MetricKey: "system.disk.counter_precision_loss",
			Value:     float64(precisionLoss),
			Unit:      "count",
			Labels:    labels,
		})
	}
	if overflow > 0 {
		samples = append(samples, telemetry.Sample{
			MetricKey: "system.disk.counter_overflow",
			Value:     float64(overflow),
			Unit:      "count",
			Labels:    labels,
		})
	}
	return samples
}

func sectorsToBytesUint(sectors uint64) (uint64, bool) {
	if sectors > (^uint64(0))/diskSectorBytes {
		return 0, false
	}
	return sectors * diskSectorBytes, true
}

// -----------------------------------------------------------------------------
// Network Collector
// -----------------------------------------------------------------------------

type NetCollector struct {
	// operstateReader is overridable in tests; defaults to sysfs operstate.
	operstateReader func(iface string) string
	openNetDev      func() (io.ReadCloser, error)
}

func NewNetCollector() *NetCollector {
	return &NetCollector{
		operstateReader: readOperstate,
		openNetDev:      func() (io.ReadCloser, error) { return os.Open("/proc/net/dev") },
	}
}

func (c *NetCollector) Name() string { return "net" }

func (c *NetCollector) Collect(ctx context.Context) ([]telemetry.Sample, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}

	open := c.openNetDev
	if open == nil {
		open = func() (io.ReadCloser, error) { return os.Open("/proc/net/dev") }
	}
	f, err := open()
	if err != nil {
		return nil, fmt.Errorf("NETDEV_READ_FAILED: %w", err)
	}
	defer f.Close()

	data, err := readBounded(f, procReadLimit, "NETDEV")
	if err != nil {
		return nil, err
	}
	ifaces, invalidRows, err := parseNetDevWithQuality(strings.NewReader(string(data)))
	if err != nil {
		return nil, err
	}
	omittedInterfaces := len(ifaces) - maxNetInterfaces
	ifaces = selectNetInterfaces(ifaces, maxNetInterfaces)

	reader := c.operstateReader
	if reader == nil {
		reader = readOperstate
	}

	var samples []telemetry.Sample
	if omittedInterfaces > 0 {
		samples = append(samples, invalidRowsQualitySample("system.network.collection.truncated_interfaces", omittedInterfaces))
	}
	if invalidRows > 0 {
		samples = append(samples, invalidRowsQualitySample("system.network.collection.invalid_rows", invalidRows))
	}
	for _, iface := range ifaces {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		default:
		}
		samples = append(samples, netCounterSamples(iface)...)
		samples = append(samples, netStateSample(iface.name, reader(iface.name)))
	}
	return samples, nil
}

type netDevIface struct {
	name      string
	rxBytes   uint64
	rxPackets uint64
	rxErrors  uint64
	rxDropped uint64
	txBytes   uint64
	txPackets uint64
	txErrors  uint64
	txDropped uint64
}

func parseNetDev(r io.Reader) ([]netDevIface, error) {
	ifaces, _, err := parseNetDevWithQuality(r)
	return ifaces, err
}

func parseNetDevWithQuality(r io.Reader) ([]netDevIface, int, error) {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 0, 1024), procTokenLimit)
	var out []netDevIface
	invalidRows := 0
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" || isNetDevHeader(line) {
			continue
		}
		// "eth0: 1 2 3 ..." — split name from counters.
		colon := strings.IndexByte(line, ':')
		if colon <= 0 {
			invalidRows++
			continue
		}
		name := strings.TrimSpace(line[:colon])
		if name == "" || len(name) > maxInterfaceNameLen {
			invalidRows++
			continue
		}
		if !isEmittableInterface(name) {
			continue
		}
		fields := strings.Fields(line[colon+1:])
		if len(fields) < 16 {
			invalidRows++
			continue
		}
		vals := make([]uint64, 16)
		ok := true
		for i := 0; i < 16; i++ {
			v, err := strconv.ParseUint(fields[i], 10, 64)
			if err != nil {
				ok = false
				break
			}
			vals[i] = v
		}
		if !ok {
			invalidRows++
			continue
		}
		out = append(out, netDevIface{
			name:      name,
			rxBytes:   vals[0],
			rxPackets: vals[1],
			rxErrors:  vals[2],
			rxDropped: vals[3],
			txBytes:   vals[8],
			txPackets: vals[9],
			txErrors:  vals[10],
			txDropped: vals[11],
		})
	}
	if err := scanner.Err(); err != nil {
		return nil, 0, fmt.Errorf("NETDEV_SCAN_FAILED: %w", err)
	}
	return out, invalidRows, nil
}

func isNetDevHeader(line string) bool {
	if strings.Contains(line, ":") {
		return false
	}
	// Only the supported kernel header rows are ignorable. A malformed row
	// sharing a header prefix must not conceal incomplete source coverage.
	canonical := strings.Join(strings.Fields(line), " ")
	return canonical == "Inter-| Receive | Transmit" || canonical == "face |bytes packets errs drop fifo frame compressed multicast|bytes packets errs drop fifo colls carrier compressed"
}

func invalidRowsQualitySample(metricKey string, count int) telemetry.Sample {
	return telemetry.Sample{
		MetricKey: metricKey,
		Value:     float64(count),
		Unit:      "count",
		Labels:    map[string]string{"quality": "PARTIAL"},
	}
}

func isEmittableInterface(name string) bool {
	if name == "" || len(name) > maxInterfaceNameLen {
		return false
	}
	// Exclude loopback to avoid non-NIC noise (deterministic).
	if name == "lo" {
		return false
	}
	return true
}

func selectNetInterfaces(in []netDevIface, limit int) []netDevIface {
	if limit <= 0 {
		limit = maxNetInterfaces
	}
	sort.Slice(in, func(i, j int) bool { return in[i].name < in[j].name })
	if len(in) > limit {
		in = in[:limit]
	}
	return in
}

func netCounterSamples(iface netDevIface) []telemetry.Sample {
	labels := map[string]string{"interface": iface.name}
	var samples []telemetry.Sample
	appendCounter64 := func(key, unit string, raw uint64) {
		samples = append(samples, exactCounter64Sample(key, unit, raw, labels))
	}
	appendCounter64("system.network.rx.bytes", "bytes", iface.rxBytes)
	appendCounter64("system.network.tx.bytes", "bytes", iface.txBytes)
	appendCounter64("system.network.rx.packets", "count", iface.rxPackets)
	appendCounter64("system.network.tx.packets", "count", iface.txPackets)
	appendCounter64("system.network.rx.errors", "count", iface.rxErrors)
	appendCounter64("system.network.tx.errors", "count", iface.txErrors)
	appendCounter64("system.network.rx.dropped", "count", iface.rxDropped)
	appendCounter64("system.network.tx.dropped", "count", iface.txDropped)
	return samples
}

func exactCounter64Sample(metricKey, unit string, raw uint64, labels map[string]string) telemetry.Sample {
	value := raw
	return telemetry.Sample{MetricKey: metricKey, Counter64: &value, Unit: unit, Labels: labels}
}

func netStateSample(iface, rawState string) telemetry.Sample {
	return telemetry.Sample{
		MetricKey: "system.network.interface.state",
		Value:     1,
		Unit:      "state",
		Labels: map[string]string{
			"interface": iface,
			"state":     normalizeOperstate(rawState),
		},
	}
}

const operstateReadLimit = 64

func readOperstate(iface string) string {
	// Bound path to sysfs class/net only; reject traversal via name checks already applied.
	path := filepath.Join("/sys/class/net", iface, "operstate")
	if !strings.HasPrefix(path, "/sys/class/net/") {
		return ""
	}
	f, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer f.Close()
	return readBoundedTrimmed(f, operstateReadLimit)
}

// readBoundedTrimmed reads at most limit bytes from r (via LimitReader) and returns
// the trimmed string. Unreadable/empty input yields "" (normalized to unknown).
func readBoundedTrimmed(r io.Reader, limit int64) string {
	if limit <= 0 {
		return ""
	}
	b, err := io.ReadAll(io.LimitReader(r, limit))
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

func normalizeOperstate(raw string) string {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "up":
		return "up"
	case "down":
		return "down"
	case "unknown":
		return "unknown"
	case "dormant":
		return "dormant"
	case "lowerlayerdown":
		return "lowerlayerdown"
	case "testing":
		return "testing"
	case "notpresent":
		return "notpresent"
	case "":
		return "unknown"
	default:
		return "other"
	}
}

// -----------------------------------------------------------------------------
// OS Facts Collector
// -----------------------------------------------------------------------------

type OSFactsCollector struct{}

func NewOSFactsCollector() *OSFactsCollector { return &OSFactsCollector{} }

func (c *OSFactsCollector) Name() string { return "osfacts" }

func (c *OSFactsCollector) Collect(ctx context.Context) ([]telemetry.Sample, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}

	f, err := os.Open("/proc/stat")
	if err != nil {
		return nil, fmt.Errorf("PROCSTAT_READ_FAILED: %w", err)
	}
	defer f.Close()

	data, err := readBounded(f, procReadLimit, "PROCSTAT")
	if err != nil {
		return nil, err
	}
	facts, ok, err := parseOSFacts(strings.NewReader(string(data)))
	if err != nil {
		return nil, err
	}
	if !ok {
		return nil, fmt.Errorf("PROCSTAT_PARSE_FAILED: required osfacts fields missing")
	}
	return osfactsSamples(facts), nil
}

type osFacts struct {
	btime        uint64
	hasBtime     bool
	procsRunning uint64
	hasRunning   bool
	procsBlocked uint64
	hasBlocked   bool
}

func parseOSFacts(r io.Reader) (osFacts, bool, error) {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 0, 1024), procTokenLimit)
	var facts osFacts
	for scanner.Scan() {
		fields := strings.Fields(scanner.Text())
		if len(fields) < 2 {
			continue
		}
		val, err := strconv.ParseUint(fields[1], 10, 64)
		if err != nil {
			continue
		}
		switch fields[0] {
		case "btime":
			facts.btime = val
			facts.hasBtime = true
		case "procs_running":
			facts.procsRunning = val
			facts.hasRunning = true
		case "procs_blocked":
			facts.procsBlocked = val
			facts.hasBlocked = true
		}
	}
	if err := scanner.Err(); err != nil {
		return osFacts{}, false, fmt.Errorf("PROCSTAT_SCAN_FAILED: %w", err)
	}
	return facts, facts.hasBtime && facts.hasRunning && facts.hasBlocked, nil
}

func readBounded(r io.Reader, limit int64, resource string) ([]byte, error) {
	if limit <= 0 {
		return nil, fmt.Errorf("%s_LIMIT_INVALID: %d", resource, limit)
	}
	data, err := io.ReadAll(io.LimitReader(r, limit+1))
	if err != nil {
		return nil, fmt.Errorf("%s_READ_FAILED: %w", resource, err)
	}
	if int64(len(data)) > limit {
		return nil, fmt.Errorf("%s_INPUT_LIMIT_EXCEEDED: %d>%d", resource, len(data), limit)
	}
	return data, nil
}

func osfactsSamples(facts osFacts) []telemetry.Sample {
	return []telemetry.Sample{
		{MetricKey: "system.boot.time", Value: float64(facts.btime), Unit: "s"},
		{MetricKey: "system.processes.running", Value: float64(facts.procsRunning), Unit: "count"},
		{MetricKey: "system.processes.blocked", Value: float64(facts.procsBlocked), Unit: "count"},
	}
}
