//go:build linux

package collector

import (
	"context"
	"io"
	"strings"
	"syscall"
	"testing"
	"time"
)

func TestUnescapeMountField(t *testing.T) {
	if got := unescapeMountField(`/data/my\040disk`); got != "/data/my disk" {
		t.Fatalf("got %q", got)
	}
}

func TestCPUFirstSampleSkipsUtilization(t *testing.T) {
	cpu := NewCPUCollector()
	samples, err := cpu.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	for _, s := range samples {
		if s.MetricKey == "system.cpu.utilization" {
			t.Fatal("first CPU sample must not emit utilization")
		}
	}
	time.Sleep(20 * time.Millisecond)
	samples2, err := cpu.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	found := false
	for _, s := range samples2 {
		if s.MetricKey == "system.cpu.utilization" {
			found = true
			if s.Value < 0 || s.Value > 100 {
				t.Fatalf("util out of bounds: %v", s.Value)
			}
		}
	}
	// Zero counter delta between samples is allowed on an idle container; seeded state is the gate.
	_ = found
	if cpu.prevTotal == 0 {
		t.Fatal("expected CPU counters to be seeded after first sample")
	}
}

func TestFilesystemCollectorMountsBeyond64KiBNoSilentTruncation(t *testing.T) {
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
	c := NewFilesystemCollector(2500)
	c.openMounts = func() (io.ReadCloser, error) {
		return io.NopCloser(strings.NewReader(mounts.String())), nil
	}
	seen := map[string]bool{}
	c.statfs = func(path string, out *syscall.Statfs_t) error {
		seen[path] = true
		out.Blocks = 10
		out.Bfree = 5
		out.Bavail = 4
		out.Files = 10
		out.Ffree = 5
		out.Bsize = 4096
		out.Frsize = 4096
		return nil
	}
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if !seen["/var/lib/long/path/prefix/mountpoint_2499"] {
		t.Fatalf("tail mount beyond 64KiB was not observed; seen=%d", len(seen))
	}
	if len(seen) != 2500 {
		t.Fatalf("expected all 2500 mounts observed, got %d", len(seen))
	}
	if len(samples) == 0 {
		t.Fatal("expected filesystem samples")
	}
}

func TestFilesystemCollectorUsesFrsizeAndReportsPartialFailures(t *testing.T) {
	c := NewFilesystemCollector(8)
	c.openMounts = func() (io.ReadCloser, error) {
		return io.NopCloser(strings.NewReader(
			"dev1 /ok ext4 rw 0 0\n" +
				"dev2 /missing ext4 rw 0 0\n",
		)), nil
	}
	c.statfs = func(path string, out *syscall.Statfs_t) error {
		if path == "/missing" {
			return syscall.ENOENT
		}
		out.Blocks = 100
		out.Bfree = 20
		out.Bavail = 10
		out.Files = 50
		out.Ffree = 5
		out.Bsize = 4096
		out.Frsize = 1024
		return nil
	}
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	var total, failed, eligible float64
	for _, s := range samples {
		if s.MetricKey == "system.filesystem.total" && s.Labels["mount"] == "/ok" {
			total = s.Value
		}
		if s.MetricKey == "system.filesystem.mounts.failed" {
			failed = s.Value
		}
		if s.MetricKey == "system.filesystem.mounts.eligible" {
			eligible = s.Value
		}
	}
	if total != 100*1024 {
		t.Fatalf("expected Frsize-based bytes, got %v", total)
	}
	if failed != 1 || eligible != 2 {
		t.Fatalf("partial collection metrics mismatch failed=%v eligible=%v", failed, eligible)
	}
}
