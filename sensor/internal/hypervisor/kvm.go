package hypervisor

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"net"
	"strconv"
	"strings"

	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/ncm"
)

// kvmCommand is fixed: nothing from Core or the server is put into it. -r asks libvirt for a
// read-only connection. Domain counters are read twice, five seconds apart, to get CPU use.
const kvmCommand = `export LC_ALL=C
v() { virsh -r -q -c qemu:///system "$@"; }
v hostname >/dev/null || exit 1
echo @HOST; v hostname
echo @NODE; v nodeinfo
echo @MEM; v nodememstats
echo @CPU; v nodecpustats --percent
echo @FIRST; date +%s%N; v domstats --cpu-total
sleep 5
echo @SECOND; date +%s%N; v domstats --state --cpu-total --balloon --vcpu
v pool-list --all --name | while IFS= read -r p; do
  [ -n "$p" ] || continue
  printf '@POOL %s\n' "$p"; v pool-info --bytes "$p"
done
echo @END
`

func probeHostKey(ctx context.Context, address string, port int) (string, error) {
	return ncm.ProbeHostKey(ctx, address, port, ncm.Options{})
}

// collectKVM reads one libvirt host over SSH.
func collectKVM(ctx context.Context, task coreclient.HypervisorTask) ([]coreclient.HypervisorObject, error) {
	result, err := ncm.RunCommand(ctx, ncm.Request{
		Address: task.Address, Port: task.Port, Username: task.Username, AuthKind: task.AuthKind,
		Secret: task.Secret, HostKeyPolicy: ncm.PolicyStrict, HostKeySHA256: task.TLSSHA256,
	}, kvmCommand, ncm.Options{JobTimeout: collectTimeout})
	var classified *ncm.Error
	switch {
	case errors.As(err, &classified) && classified.Code == ncm.CodeHostKeyMismatch:
		return nil, errTLSMismatch
	case errors.As(err, &classified) && classified.Code == ncm.CodeAuthFailed:
		return nil, ErrAuth
	case errors.As(err, &classified) && classified.Code == ncm.CodeConnectFailed:
		return nil, &net.OpError{Op: "dial", Err: err}
	case err != nil:
		return nil, err
	}
	return parseKVM(string(result.Output))
}

// parseKVM reads the output of kvmCommand.
func parseKVM(output string) ([]coreclient.HypervisorObject, error) {
	sections := map[string][]string{}
	var pools []string
	section := ""
	for _, line := range strings.Split(output, "\n") {
		line = strings.TrimSpace(line)
		switch {
		case strings.HasPrefix(line, "@POOL "):
			name := strings.TrimPrefix(line, "@POOL ")
			pools = append(pools, name)
			section = "@POOL " + name
		case strings.HasPrefix(line, "@"):
			section = line
			sections[section] = []string{}
		case line != "":
			sections[section] = append(sections[section], line)
		}
	}
	if _, complete := sections["@END"]; !complete || len(sections["@HOST"]) == 0 {
		return nil, errors.New("incomplete output")
	}
	hostName := sections["@HOST"][0]

	host := coreclient.HypervisorObject{Kind: "HOST", Ref: "host", Name: hostName, State: "CONNECTED"}
	if usage, ok := number(fields(sections["@CPU"], ":")["usage"]); ok {
		host.CPUPercent = percent(usage, 100)
	}
	memory := fields(sections["@MEM"], ":")
	total, okTotal := number(memory["total"])
	free, okFree := number(memory["free"])
	if okTotal && okFree {
		buffers, _ := number(memory["buffers"])
		cached, _ := number(memory["cached"])
		host.MemoryPercent = percent(total-free-buffers-cached, total)
	}
	objects := []coreclient.HypervisorObject{host}

	before, beforeAt := domains(sections["@FIRST"])
	now, nowAt := domains(sections["@SECOND"])
	for _, d := range now {
		object := coreclient.HypervisorObject{Kind: "VM", Ref: ref("dom", d.name), Name: d.name, Host: hostName}
		switch d.values["state.state"] {
		case "1", "2": // running, blocked on I/O
			object.State = "ON"
		case "3", "7": // paused, suspended by the guest
			object.State = "SUSPENDED"
		case "6":
			object.State = "CRASHED"
		default:
			object.State = "OFF"
		}
		if object.State == "ON" {
			for _, b := range before {
				first, okFirst := number(b.values["cpu.time"])
				second, okSecond := number(d.values["cpu.time"])
				vcpus, okVcpus := number(d.values["vcpu.current"])
				if b.name == d.name && okFirst && okSecond && okVcpus && second >= first {
					object.CPUPercent = percent(second-first, float64(nowAt-beforeAt)*vcpus)
				}
			}
			// Only a guest with a balloon driver says how much memory it can still use.
			available, okAvailable := number(d.values["balloon.available"])
			usable, okUsable := number(d.values["balloon.usable"])
			if !okUsable {
				usable, okUsable = number(d.values["balloon.unused"])
			}
			if okAvailable && okUsable {
				object.MemoryPercent = percent(available-usable, available)
			}
		}
		objects = append(objects, object)
	}

	for _, name := range pools {
		info := fields(sections["@POOL "+name], ":")
		object := coreclient.HypervisorObject{Kind: "DATASTORE", Ref: ref("pool", name), Name: name,
			Host: hostName, State: "INACCESSIBLE"}
		if info["State"] == "running" {
			object.State = "ACCESSIBLE"
			capacity, errCapacity := strconv.ParseInt(info["Capacity"], 10, 64)
			used, errUsed := strconv.ParseInt(info["Allocation"], 10, 64)
			if errCapacity == nil && errUsed == nil && capacity > 0 && used >= 0 {
				object.CapacityBytes, object.UsedBytes = &capacity, &used
			}
		}
		objects = append(objects, object)
	}
	return objects, nil
}

type domain struct {
	name   string
	values map[string]string
}

// domains splits "date +%s%N" followed by domstats output.
func domains(lines []string) ([]domain, int64) {
	var out []domain
	var at int64
	for i, line := range lines {
		if i == 0 {
			at, _ = strconv.ParseInt(line, 10, 64)
			continue
		}
		if name, ok := strings.CutPrefix(line, "Domain: '"); ok {
			out = append(out, domain{name: strings.TrimSuffix(name, "'"), values: map[string]string{}})
		} else if key, value, ok := strings.Cut(line, "="); ok && len(out) > 0 {
			out[len(out)-1].values[key] = value
		}
	}
	return out, at
}

// fields reads "name <separator> value" lines; a value's unit is dropped.
func fields(lines []string, separator string) map[string]string {
	out := map[string]string{}
	for _, line := range lines {
		if key, value, ok := strings.Cut(line, separator); ok {
			if parts := strings.Fields(value); len(parts) > 0 {
				out[strings.TrimSpace(key)] = parts[0]
			}
		}
	}
	return out
}

func number(text string) (float64, bool) {
	value, err := strconv.ParseFloat(strings.TrimSuffix(text, "%"), 64)
	return value, err == nil && value >= 0
}

// ref is a stable identifier for a name that may hold characters Core does not accept in one.
func ref(prefix, name string) string {
	sum := sha256.Sum256([]byte(name))
	return prefix + "/" + hex.EncodeToString(sum[:12])
}
