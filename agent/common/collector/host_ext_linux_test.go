//go:build linux

package collector

import (
	"context"
	"errors"
	"io"
	"os"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"
)

func TestParseNetSNMPRetransAndIPv4(t *testing.T) {
	in := "" +
		"Ip: Forwarding DefaultTTL InReceives InHdrErrors InAddrErrors ForwDatagrams InUnknownProtos InDiscards InDelivers OutRequests OutDiscards OutNoRoutes ReasmTimeout ReasmReqds ReasmOKs ReasmFails FragOKs FragFails FragCreates\n" +
		"Ip: 1 64 100 1 2 3 0 4 90 80 5 0 0 0 0 0 0 0 0\n" +
		"Tcp: RtoAlgorithm RtoMin RtoMax MaxConn ActiveOpens PassiveOpens AttemptFails EstabResets CurrEstab InSegs OutSegs RetransSegs InErrs OutRsts InCsumErrors\n" +
		"Tcp: 1 200 120000 -1 10 20 1 2 3 1000 2000 7 0 1 0\n"
	samples, err := parseNetSNMP(strings.NewReader(in))
	if err != nil {
		t.Fatal(err)
	}
	byKey := map[string]float64{}
	for _, s := range samples {
		byKey[s.MetricKey] = s.Value
	}
	if byKey["system.tcp.retrans_segs"] != 7 {
		t.Fatalf("retrans=%v samples=%+v", byKey["system.tcp.retrans_segs"], byKey)
	}
	if byKey["system.ip.v4.in_receives"] != 100 || byKey["system.ip.v4.out_requests"] != 80 {
		t.Fatalf("ipv4 mismatch: %+v", byKey)
	}
}

func TestExactCounterSampleRejectsFloat64Unsafe(t *testing.T) {
	if _, ok := exactCounterSample("system.tcp.retrans_segs", "count", float64ExactMax, nil); !ok {
		t.Fatal("2^53-1 must be representable")
	}
	if _, ok := exactCounterSample("system.tcp.retrans_segs", "count", float64ExactMax+1, nil); ok {
		t.Fatal("2^53 must be rejected under current float64 Sample contract")
	}
	if _, ok := exactCounterSample("system.tcp.retrans_segs", "count", 9007199254740993, nil); ok {
		t.Fatal("DEF-LNX-013 fixture must not emit rounded float64")
	}
}

func TestParseNetSNMPPrecisionLossObservable(t *testing.T) {
	huge := strconv.FormatUint(9007199254740993, 10)
	in := "" +
		"Tcp: RetransSegs InSegs\n" +
		"Tcp: " + huge + " 10\n"
	samples, err := parseNetSNMP(strings.NewReader(in))
	if err != nil {
		t.Fatal(err)
	}
	byKey := map[string]float64{}
	for _, s := range samples {
		byKey[s.MetricKey] = s.Value
	}
	if _, ok := byKey["system.tcp.retrans_segs"]; ok {
		t.Fatal("must not emit precision-losing retrans sample")
	}
	if byKey["system.tcp.in_segs"] != 10 {
		t.Fatalf("safe counter suppressed: %+v", byKey)
	}
	if byKey["system.tcp.counter_precision_loss"] != 1 {
		t.Fatalf("precision loss not observable: %+v", byKey)
	}
}

func TestHostIdentityCollectorOSReleaseAndUname(t *testing.T) {
	c := NewHostIdentityCollector()
	c.openOSRelease = func() (io.ReadCloser, error) {
		return io.NopCloser(strings.NewReader("ID=ubuntu\nVERSION_ID=\"24.04\"\nPRETTY_NAME=\"Ubuntu 24.04.5 LTS\"\n")), nil
	}
	c.uname = func(u *syscall.Utsname) error {
		copyInt8(u.Sysname[:], "Linux")
		copyInt8(u.Release[:], "6.8.0-147-generic")
		copyInt8(u.Machine[:], "x86_64")
		return nil
	}
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	foundOS, foundKernel := false, false
	for _, s := range samples {
		if s.MetricKey == "system.os.id" && s.Labels["id"] == "ubuntu" {
			foundOS = true
		}
		if s.MetricKey == "system.kernel.release" && s.Labels["release"] == "6.8.0-147-generic" {
			foundKernel = true
		}
	}
	if !foundOS || !foundKernel {
		t.Fatalf("identity samples missing: %+v", samples)
	}
}

func TestTimeSyncCollectorMarkerAndAdjtimex(t *testing.T) {
	c := NewTimeSyncCollector()
	c.statTimesyncMarker = func() (os.FileInfo, error) {
		return fakeFileInfo{mod: time.Unix(1_700_000_000, 0).UTC()}, nil
	}
	c.now = func() time.Time { return time.Unix(1_700_000_010, 0).UTC() }
	c.adjtimex = func(tx *syscall.Timex) (int, error) {
		tx.Maxerror = 2500_000 // 2500 ms in us
		tx.Status = 1
		return 0, nil
	}
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	byKey := map[string]float64{}
	for _, s := range samples {
		byKey[s.MetricKey] = s.Value
	}
	if byKey["system.time.sync.age_ms"] != 10000 {
		t.Fatalf("age=%v", byKey["system.time.sync.age_ms"])
	}
	if byKey["system.time.clock_max_error_ms"] != 2500 {
		t.Fatalf("maxerr=%v", byKey["system.time.clock_max_error_ms"])
	}
	if byKey["system.time.synchronized"] != 1 {
		t.Fatalf("sync=%v", byKey["system.time.synchronized"])
	}
}

func TestTCPCollectorOpenFailureIsObservable(t *testing.T) {
	c := NewTCPCollector()
	c.openSNMP = func() (io.ReadCloser, error) { return nil, os.ErrNotExist }
	c.openSNMP6 = func() (io.ReadCloser, error) { return nil, os.ErrPermission }
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	byKey := map[string]float64{}
	for _, s := range samples {
		byKey[s.MetricKey] = s.Value
	}
	if byKey["system.tcp.available"] != 0 || byKey["system.ip.v6.available"] != 0 {
		t.Fatalf("%+v", byKey)
	}
}

type fakeFileInfo struct{ mod time.Time }

func (f fakeFileInfo) Name() string       { return "synchronized" }
func (f fakeFileInfo) Size() int64        { return 0 }
func (f fakeFileInfo) Mode() os.FileMode  { return 0 }
func (f fakeFileInfo) ModTime() time.Time { return f.mod }
func (f fakeFileInfo) IsDir() bool        { return false }
func (f fakeFileInfo) Sys() any           { return nil }

func copyInt8(dst []int8, s string) {
	for i := 0; i < len(dst); i++ {
		dst[i] = 0
	}
	for i := 0; i < len(s) && i < len(dst)-1; i++ {
		dst[i] = int8(s[i])
	}
}

func TestParsePSIScannerErrorPropagates(t *testing.T) {
	_, ok, err := parsePSI(&errReader{})
	if err == nil || ok {
		t.Fatalf("expected scanner/read failure, ok=%v err=%v", ok, err)
	}
	if !strings.Contains(err.Error(), "PSI_SCAN_FAILED") && !strings.Contains(err.Error(), "boom") {
		// bufio may wrap; ensure non-nil failure path.
		t.Fatalf("unexpected err=%v", err)
	}
}

func TestCPUCollectorOpenFailureIsExplicit(t *testing.T) {
	c := NewCPUCollector()
	c.openStat = func() (io.ReadCloser, error) { return nil, errors.New("permission denied") }
	_, err := c.Collect(context.Background())
	if err == nil || !strings.Contains(err.Error(), "PROCSTAT_OPEN_FAILED") {
		t.Fatalf("expected open failure, got %v", err)
	}
}

func TestMountsAndVmstatNoSilentTruncation(t *testing.T) {
	// Reproduce Antigravity residual: >100550 byte mounts input must not silently truncate.
	var mounts strings.Builder
	for i := 0; i < 2500; i++ {
		mounts.WriteString("/dev/mapper/vg0-lv")
		mounts.WriteString(itoa(i))
		mounts.WriteString(" /var/lib/long/path/prefix/mountpoint_")
		mounts.WriteString(itoa(i))
		mounts.WriteString(" ext4 rw,relatime,errors=remount-ro 0 0\n")
	}
	if mounts.Len() <= 100550 {
		t.Fatalf("fixture too small: %d", mounts.Len())
	}
	data, err := readBounded(strings.NewReader(mounts.String()), mountsReadLimit, "MOUNTS")
	if err != nil {
		t.Fatal(err)
	}
	if len(data) != mounts.Len() {
		t.Fatalf("silent truncation: got %d want %d", len(data), mounts.Len())
	}
	if !strings.Contains(string(data), "/var/lib/long/path/prefix/mountpoint_2499") {
		t.Fatal("tail mount lost")
	}

	var vm strings.Builder
	for i := 0; i < 4000; i++ {
		vm.WriteString("nr_field_with_a_longer_prefix_name_")
		vm.WriteString(itoa(i))
		vm.WriteString(" ")
		vm.WriteString(itoa(i))
		vm.WriteString("\n")
	}
	if vm.Len() <= 64*1024 {
		t.Fatalf("vmstat fixture too small: %d", vm.Len())
	}
	vmData, err := readBounded(strings.NewReader(vm.String()), vmstatReadLimit, "VMSTAT")
	if err != nil {
		t.Fatal(err)
	}
	if len(vmData) != vm.Len() {
		t.Fatalf("vmstat silent truncation: got %d want %d", len(vmData), vm.Len())
	}
	samples, err := parseVmstatSamples(strings.NewReader(string(vmData) + "\npgfault 9\n"))
	if err != nil {
		t.Fatal(err)
	}
	if len(samples) != 1 || samples[0].Value != 9 {
		t.Fatalf("expected pgfault after large vmstat: %+v", samples)
	}
}

func TestInputExceedingAdmittedBoundsFailsClosed(t *testing.T) {
	huge := strings.Repeat("x", int(mountsReadLimit)+1)
	if _, err := readBounded(strings.NewReader(huge), mountsReadLimit, "MOUNTS"); err == nil || !strings.Contains(err.Error(), "INPUT_LIMIT_EXCEEDED") {
		t.Fatalf("expected bound failure, got %v", err)
	}
}

// PR382-D02: syscall success does not imply synchronized clock state.
func TestTimeSyncCollectorKernelStates(t *testing.T) {
	for _, tc := range []struct {
		name                    string
		state                   int
		err                     error
		available, synchronized float64
	}{
		{"TIME_OK", 0, nil, 1, 1}, {"TIME_INS", 1, nil, 1, 1},
		{"TIME_DEL", 2, nil, 1, 1}, {"TIME_OOP", 3, nil, 1, 1},
		{"TIME_WAIT", 4, nil, 1, 1}, {"TIME_ERROR", 5, nil, 1, 0},
		{"unknown", 6, nil, 1, 0}, {"negative", -1, nil, 1, 0},
		{"unavailable", -1, syscall.EPERM, 0, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c := NewTimeSyncCollector()
			c.statTimesyncMarker = func() (os.FileInfo, error) { return nil, os.ErrNotExist }
			c.adjtimex = func(tx *syscall.Timex) (int, error) { return tc.state, tc.err }
			samples, err := c.Collect(context.Background())
			if err != nil {
				t.Fatal(err)
			}
			byKey := map[string]float64{}
			for _, s := range samples {
				byKey[s.MetricKey] = s.Value
			}
			if byKey["system.time.adjtimex.available"] != tc.available {
				t.Fatalf("availability: %+v", byKey)
			}
			synchronized, present := byKey["system.time.synchronized"]
			if tc.err != nil {
				if present {
					t.Fatal("unavailable syscall fabricated synchronization evidence")
				}
				return
			}
			if !present || synchronized != tc.synchronized {
				t.Fatalf("state=%d synchronized=%v present=%v want=%v", tc.state, synchronized, present, tc.synchronized)
			}
		})
	}
}
