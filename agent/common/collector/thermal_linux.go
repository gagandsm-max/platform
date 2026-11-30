//go:build linux

package collector

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"platform/agent/common/telemetry"
)

const (
	maxThermalZones = 32
	thermalReadLimit = 4 * 1024
)

// ThermalCollector emits bounded zone temperature evidence from sysfs.
// Unavailable/permission-denied thermal trees are explicit quality, not host DOWN.
type ThermalCollector struct {
	listZones func() ([]string, error)
	readTemp  func(zonePath string) (int64, error)
}

func NewThermalCollector() *ThermalCollector {
	return &ThermalCollector{
		listZones: listThermalZones,
		readTemp:  readThermalMilliC,
	}
}

func (c *ThermalCollector) Name() string { return "thermal" }

func (c *ThermalCollector) Collect(ctx context.Context) ([]telemetry.Sample, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	default:
	}

	list := c.listZones
	if list == nil {
		list = listThermalZones
	}
	zones, err := list()
	if err != nil {
		if os.IsNotExist(err) || os.IsPermission(err) {
			return []telemetry.Sample{{MetricKey: "system.thermal.available", Value: 0, Unit: "bool"}}, nil
		}
		return nil, fmt.Errorf("THERMAL_LIST_FAILED: %w", err)
	}
	if len(zones) == 0 {
		return []telemetry.Sample{{MetricKey: "system.thermal.available", Value: 0, Unit: "bool"}}, nil
	}

	readTemp := c.readTemp
	if readTemp == nil {
		readTemp = readThermalMilliC
	}

	var samples []telemetry.Sample
	failed := 0
	emitted := 0
	for _, zone := range zones {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		default:
		}
		if emitted >= maxThermalZones {
			break
		}
		name := filepath.Base(zone)
		if len(name) > 64 {
			continue
		}
		milliC, err := readTemp(zone)
		if err != nil {
			failed++
			continue
		}
		samples = append(samples, telemetry.Sample{
			MetricKey: "system.thermal.zone.temp_c",
			Value:     float64(milliC) / 1000.0,
			Unit:      "C",
			Labels:    map[string]string{"zone": name},
		})
		emitted++
	}
	avail := 0.0
	if emitted > 0 {
		avail = 1
	}
	samples = append(samples, telemetry.Sample{MetricKey: "system.thermal.available", Value: avail, Unit: "bool"})
	if failed > 0 {
		samples = append(samples, telemetry.Sample{
			MetricKey: "system.thermal.zones.failed",
			Value:     float64(failed),
			Unit:      "count",
		})
	}
	samples = append(samples, telemetry.Sample{
		MetricKey: "system.thermal.zones.emitted",
		Value:     float64(emitted),
		Unit:      "count",
	})
	return samples, nil
}

func listThermalZones() ([]string, error) {
	entries, err := os.ReadDir("/sys/class/thermal")
	if err != nil {
		return nil, err
	}
	var out []string
	for _, e := range entries {
		name := e.Name()
		if !strings.HasPrefix(name, "thermal_zone") {
			continue
		}
		out = append(out, filepath.Join("/sys/class/thermal", name))
		if len(out) >= maxThermalZones*2 { // scan bound before selection
			break
		}
	}
	return out, nil
}

func readThermalMilliC(zonePath string) (int64, error) {
	path := filepath.Join(zonePath, "temp")
	if !strings.HasPrefix(path, "/sys/class/thermal/") {
		return 0, fmt.Errorf("THERMAL_PATH_INVALID")
	}
	f, err := os.Open(path)
	if err != nil {
		return 0, err
	}
	defer f.Close()
	data, err := readBounded(f, thermalReadLimit, "THERMAL")
	if err != nil {
		return 0, err
	}
	v, err := strconv.ParseInt(strings.TrimSpace(string(data)), 10, 64)
	if err != nil {
		return 0, err
	}
	return v, nil
}
