package hypervisor

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"testing"

	"platform/sensor/internal/coreclient"
)

const proxmoxAnswer = `{"data":[
 {"id":"node/pve1","type":"node","node":"pve1","status":"online","cpu":0.25,"maxcpu":8,"mem":4,"maxmem":16},
 {"id":"node/pve2","type":"node","node":"pve2","status":"offline"},
 {"id":"qemu/100","type":"qemu","name":"web","node":"pve1","status":"running","cpu":0.5,"mem":1,"maxmem":4},
 {"id":"lxc/101","type":"lxc","name":"db","node":"pve1","status":"stopped"},
 {"id":"qemu/9000","type":"qemu","name":"template","node":"pve1","status":"stopped","template":1},
 {"id":"storage/pve1/local","type":"storage","storage":"local","node":"pve1","status":"available","disk":25,"maxdisk":100},
 {"id":"storage/pve2/nfs","type":"storage","storage":"nfs","node":"pve2","status":"unknown","shared":1},
 {"id":"storage/pve1/nfs","type":"storage","storage":"nfs","node":"pve1","status":"available","disk":1,"maxdisk":10,"shared":1}]}`

func proxmoxTask(t *testing.T, handler http.HandlerFunc) coreclient.HypervisorTask {
	t.Helper()
	server := httptest.NewTLSServer(handler)
	t.Cleanup(server.Close)
	host, portText, _ := net.SplitHostPort(server.Listener.Addr().String())
	port, _ := strconv.Atoi(portText)
	return coreclient.HypervisorTask{Kind: "PROXMOX", Address: host, Port: port,
		Username: "monitor@pve!read", Secret: []byte("token-value")}
}

func TestProxmoxReadsNodesGuestsAndStorage(t *testing.T) {
	task := proxmoxTask(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api2/json/cluster/resources" ||
			r.Header.Get("Authorization") != "PVEAPIToken=monitor@pve!read=token-value" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		_, _ = w.Write([]byte(proxmoxAnswer))
	})
	_, fingerprint, code := collect(context.Background(), task)
	if code != "" || fingerprint == "" {
		t.Fatalf("probe: %q %q", fingerprint, code)
	}
	task.TLSSHA256 = fingerprint
	objects, _, code := collect(context.Background(), task)
	if code != "" {
		t.Fatalf("collect: %s", code)
	}
	byRef := map[string]coreclient.HypervisorObject{}
	for _, o := range objects {
		byRef[o.Ref] = o
	}
	if len(byRef) != 6 || len(objects) != 6 {
		t.Fatalf("objects: %+v", objects)
	}
	if h := byRef["node/pve1"]; h.State != "CONNECTED" || *h.CPUPercent != 25 || *h.MemoryPercent != 25 {
		t.Fatalf("node: %+v", h)
	}
	if byRef["node/pve2"].State != "DISCONNECTED" || byRef["lxc/101"].State != "OFF" {
		t.Fatalf("states: %+v", objects)
	}
	if v := byRef["qemu/100"]; v.State != "ON" || v.Host != "pve1" || *v.CPUPercent != 50 {
		t.Fatalf("guest: %+v", v)
	}
	if s := byRef["storage/nfs"]; s.State != "ACCESSIBLE" || *s.UsedBytes != 1 {
		t.Fatalf("shared storage: %+v", s)
	}

	task.Secret = []byte("wrong")
	if _, _, code := collect(context.Background(), task); code != codeAuth {
		t.Fatalf("token: %s", code)
	}
}

func TestProxmoxPasswordLoginAndEmptyAnswer(t *testing.T) {
	task := proxmoxTask(t, func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/api2/json/access/ticket" && r.PostFormValue("password") == "token-value":
			_, _ = w.Write([]byte(`{"data":{"ticket":"T1"}}`))
		case r.Header.Get("Cookie") == "PVEAuthCookie=T1":
			_, _ = w.Write([]byte(`{"data":[]}`))
		default:
			w.WriteHeader(http.StatusUnauthorized)
		}
	})
	task.Username = "monitor@pve"
	_, task.TLSSHA256, _ = collect(context.Background(), task)
	// Logging in worked; an account that sees no node is a failed read, not an empty cluster.
	if _, _, code := collect(context.Background(), task); code != codeCollect {
		t.Fatalf("empty: %s", code)
	}
}

const fakeVirsh = `#!/bin/sh
shift 4
case "$*" in
hostname) echo kvm01.example ;;
nodeinfo) echo 'CPU(s):              8' ;;
nodememstats) printf 'total  : 16000 KiB\nfree   : 4000 KiB\nbuffers: 1000 KiB\ncached : 3000 KiB\n' ;;
'nodecpustats --percent') printf 'usage:   12.5%%\nidle:    87.5%%\n' ;;
'domstats --cpu-total') printf "Domain: 'web server'\n  cpu.time=1000000000\n" ;;
'domstats --state --cpu-total --balloon --vcpu') printf "Domain: 'web server'\n  state.state=1\n  cpu.time=6000000000\n  vcpu.current=2\n  balloon.available=1000\n  balloon.usable=250\n\nDomain: 'idle'\n  state.state=5\n" ;;
'pool-list --all --name') printf 'default             \nold images          \n\n' ;;
'pool-info --bytes default') printf 'State:          running\nCapacity:       1000\nAllocation:     400\n' ;;
'pool-info --bytes old images') printf 'State:          inactive\n' ;;
*) exit 1 ;;
esac
`

// The command runs in a real shell against a stand-in virsh, and its output is parsed.
func TestKVMCommandAndParsing(t *testing.T) {
	dir := t.TempDir()
	for name, script := range map[string]string{
		"virsh": fakeVirsh,
		"sleep": "#!/bin/sh\n",
		"date":  "#!/bin/sh\nif [ -f " + dir + "/later ]; then echo 6000000000; else : > " + dir + "/later; echo 1000000000; fi\n",
	} {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(script), 0o700); err != nil {
			t.Fatal(err)
		}
	}
	command := exec.Command("sh", "-c", kvmCommand)
	command.Env = []string{"PATH=" + dir + ":" + os.Getenv("PATH")}
	output, err := command.Output()
	if err != nil {
		t.Fatalf("command: %v %s", err, output)
	}
	objects, err := parseKVM(string(output))
	if err != nil || len(objects) != 5 {
		t.Fatalf("parse: %v %+v", err, objects)
	}
	host, web, idle, pool, inactive := objects[0], objects[1], objects[2], objects[3], objects[4]
	if host.Name != "kvm01.example" || *host.CPUPercent != 12.5 || *host.MemoryPercent != 50 {
		t.Fatalf("host: %+v", host)
	}
	// 5 s of CPU time over 5 s on 2 virtual CPUs is 50 percent.
	if web.Name != "web server" || web.State != "ON" || *web.CPUPercent != 50 || *web.MemoryPercent != 75 {
		t.Fatalf("machine: %+v", web)
	}
	if idle.State != "OFF" || idle.CPUPercent != nil {
		t.Fatalf("stopped machine: %+v", idle)
	}
	if pool.State != "ACCESSIBLE" || *pool.CapacityBytes != 1000 || *pool.UsedBytes != 400 {
		t.Fatalf("pool: %+v", pool)
	}
	if inactive.Name != "old images" || inactive.State != "INACCESSIBLE" {
		t.Fatalf("inactive pool: %+v", inactive)
	}
	if _, err := parseKVM("@HOST\nkvm01\n"); err == nil {
		t.Fatal("cut-off output was accepted")
	}
}
