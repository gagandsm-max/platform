//go:build linux

package collector

import (
	"context"
	"os"
	"testing"
)

func TestThermalCollectorPartialFailuresObservable(t *testing.T) {
	c := NewThermalCollector()
	c.listZones = func() ([]string, error) {
		return []string{"/sys/class/thermal/thermal_zone0", "/sys/class/thermal/thermal_zone1"}, nil
	}
	c.readTemp = func(zonePath string) (int64, error) {
		if zonePath == "/sys/class/thermal/thermal_zone1" {
			return 0, os.ErrPermission
		}
		return 45100, nil
	}
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	byKey := map[string]float64{}
	var temp float64
	for _, s := range samples {
		byKey[s.MetricKey] = s.Value
		if s.MetricKey == "system.thermal.zone.temp_c" {
			temp = s.Value
		}
	}
	if temp != 45.1 {
		t.Fatalf("temp=%v", temp)
	}
	if byKey["system.thermal.available"] != 1 || byKey["system.thermal.zones.failed"] != 1 {
		t.Fatalf("%+v", byKey)
	}
}

func TestThermalCollectorUnavailableTree(t *testing.T) {
	c := NewThermalCollector()
	c.listZones = func() ([]string, error) { return nil, os.ErrNotExist }
	samples, err := c.Collect(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if len(samples) != 1 || samples[0].MetricKey != "system.thermal.available" || samples[0].Value != 0 {
		t.Fatalf("%+v", samples)
	}
}
