// Package sshmon monitors Linux servers over SSH, without an agent on the server.
package sshmon

import (
	"errors"
	"regexp"
	"strconv"
	"strings"

	"platform/sensor/internal/coreclient"
)

const maxMeasurements = 500

var (
	// serviceName matches Core's rule. It matters here too: the name becomes part of a remote command.
	serviceName = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9@_.:-]{0,127}$`)
	labelValue  = regexp.MustCompile(`^[A-Za-z0-9@_.:/ -]{1,128}$`)

	errIncomplete = errors.New("SSHMON_OUTPUT_INCOMPLETE")
)

// command builds the fixed read-only script. It needs a POSIX shell, /proc, df and, for services,
// systemctl. Only validated unit names are inserted.
func command(services []string) (string, error) {
	var b strings.Builder
	b.WriteString("export LC_ALL=C; echo @@stat; head -n1 /proc/stat; sleep 1; head -n1 /proc/stat; " +
		"echo @@mem; cat /proc/meminfo; echo @@df; df -P -k 2>/dev/null; echo @@net; cat /proc/net/dev; echo @@svc; ")
	for _, service := range services {
		if !serviceName.MatchString(service) {
			return "", errors.New("SSHMON_INVALID_REQUEST")
		}
		b.WriteString("echo '" + service + "' \"$(systemctl is-active -- '" + service + "' 2>/dev/null)\"; ")
	}
	b.WriteString("echo @@end")
	return b.String(), nil
}

// parse turns the script output into measurements. Output without the end marker is rejected.
func parse(output string) ([]coreclient.SSHMeasurement, error) {
	sections := map[string][]string{}
	section, complete := "", false
	for _, line := range strings.Split(output, "\n") {
		if name, ok := strings.CutPrefix(line, "@@"); ok {
			section, complete = name, name == "end"
			continue
		}
		sections[section] = append(sections[section], line)
	}
	if !complete {
		return nil, errIncomplete
	}
	var out []coreclient.SSHMeasurement
	gauge := func(metric, label string, value float64) {
		out = append(out, coreclient.SSHMeasurement{Metric: metric, Label: label, Value: &value})
	}

	cpu, ok := cpuUtilization(sections["stat"])
	memory, memoryOK := memoryUtilization(sections["mem"])
	if !ok || !memoryOK {
		return nil, errIncomplete
	}
	gauge("system.cpu.utilization", "", cpu)
	gauge("system.memory.utilization", "", memory)

	for _, line := range sections["svc"] {
		if name, state, found := strings.Cut(line, " "); found {
			value := 0.0
			if state == "active" {
				value = 1
			}
			gauge("system.service.state", name, value)
		}
	}
	for _, line := range sections["df"] {
		// Filesystem blocks used available capacity mounted-on; the mount may contain spaces.
		f := strings.Fields(line)
		if len(f) < 6 || pseudoFilesystem(f[0], strings.Join(f[5:], " ")) {
			continue
		}
		used, usedErr := strconv.ParseFloat(f[2], 64)
		free, freeErr := strconv.ParseFloat(f[3], 64)
		mount := strings.Join(f[5:], " ")
		if usedErr != nil || freeErr != nil || used < 0 || free < 0 || used+free == 0 || !labelValue.MatchString(mount) {
			continue
		}
		gauge("system.filesystem.utilization", mount, 100*used/(used+free))
	}
	for _, line := range sections["net"] {
		name, counters, found := strings.Cut(line, ":")
		name = strings.TrimSpace(name)
		f := strings.Fields(counters)
		if !found || len(f) < 9 || name == "lo" || strings.HasPrefix(name, "veth") || !labelValue.MatchString(name) {
			continue
		}
		out = append(out,
			coreclient.SSHMeasurement{Metric: "system.network.rx.bytes", Label: name, Counter: f[0]},
			coreclient.SSHMeasurement{Metric: "system.network.tx.bytes", Label: name, Counter: f[8]})
	}
	if len(out) > maxMeasurements {
		out = out[:maxMeasurements]
	}
	return out, nil
}

func pseudoFilesystem(source, mount string) bool {
	switch source {
	case "tmpfs", "devtmpfs", "udev", "shm", "overlay", "none":
		return true
	}
	// Snap and other loop images are read-only and always full.
	if strings.HasPrefix(source, "/dev/loop") {
		return true
	}
	for _, prefix := range []string{"/proc", "/sys", "/dev", "/run"} {
		if mount == prefix || strings.HasPrefix(mount, prefix+"/") {
			return true
		}
	}
	return false
}

// cpuUtilization compares two readings of the aggregate /proc/stat line; idle and iowait are not busy.
func cpuUtilization(lines []string) (float64, bool) {
	read := func(line string) (total, idle float64, ok bool) {
		f := strings.Fields(line)
		if len(f) < 5 || f[0] != "cpu" {
			return 0, 0, false
		}
		for i, field := range f[1:min(len(f), 9)] {
			v, err := strconv.ParseFloat(field, 64)
			if err != nil {
				return 0, 0, false
			}
			total += v
			if i == 3 || i == 4 {
				idle += v
			}
		}
		return total, idle, true
	}
	if len(lines) < 2 {
		return 0, false
	}
	total1, idle1, ok1 := read(lines[0])
	total2, idle2, ok2 := read(lines[1])
	if !ok1 || !ok2 || total2 <= total1 {
		return 0, false
	}
	return min(100, max(0, 100*(1-(idle2-idle1)/(total2-total1)))), true
}

func memoryUtilization(lines []string) (float64, bool) {
	values := map[string]float64{}
	for _, line := range lines {
		if f := strings.Fields(line); len(f) >= 2 {
			if v, err := strconv.ParseFloat(f[1], 64); err == nil {
				values[strings.TrimSuffix(f[0], ":")] = v
			}
		}
	}
	total, available := values["MemTotal"], values["MemAvailable"]
	if _, present := values["MemAvailable"]; !present || total <= 0 {
		return 0, false
	}
	return min(100, max(0, 100*(total-available)/total)), true
}
