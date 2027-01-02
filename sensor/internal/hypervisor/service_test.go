package hypervisor

import (
	"context"
	"crypto/tls"
	"net"
	"net/url"
	"strconv"
	"testing"

	"github.com/vmware/govmomi/simulator"

	"platform/sensor/internal/coreclient"
)

// The govmomi simulator stands in for vCenter. It is not a real system.
func simulatedVCenter(t *testing.T) coreclient.HypervisorTask {
	t.Helper()
	model := simulator.VPX()
	if err := model.Create(); err != nil {
		t.Fatalf("model: %v", err)
	}
	t.Cleanup(model.Remove)
	model.Service.TLS = new(tls.Config)
	model.Service.Listen = &url.URL{User: url.UserPassword("monitor", "right-password")}
	server := model.Service.NewServer()
	t.Cleanup(server.Close)
	host, portText, err := net.SplitHostPort(server.URL.Host)
	if err != nil {
		t.Fatalf("address: %v", err)
	}
	port, _ := strconv.Atoi(portText)
	return coreclient.HypervisorTask{HasTask: true, LeaseID: "l", EntityID: "e", Kind: "VMWARE",
		Address: host, Port: port, Username: "monitor", Secret: []byte("right-password")}
}

func TestVMwareReadsHostsMachinesAndDatastores(t *testing.T) {
	task := simulatedVCenter(t)

	// First contact reads only the certificate.
	objects, fingerprint, code := collect(context.Background(), task)
	if code != "" || len(objects) != 0 || len(fingerprint) != len("SHA256:")+43 {
		t.Fatalf("probe: objects=%d fingerprint=%q code=%q", len(objects), fingerprint, code)
	}

	task.TLSSHA256 = fingerprint
	objects, _, code = collect(context.Background(), task)
	if code != "" {
		t.Fatalf("collect: %s", code)
	}
	count := map[string]int{}
	for _, o := range objects {
		count[o.Kind]++
		if o.Name == "" || o.Ref == "" || o.State == "" {
			t.Fatalf("incomplete object: %+v", o)
		}
		if o.Kind == "VM" && (o.State != "ON" || o.Host == "") {
			t.Fatalf("machine: %+v", o)
		}
		if o.Kind == "HOST" && (o.CPUPercent == nil || o.MemoryPercent == nil) {
			t.Fatalf("host without load: %+v", o)
		}
		if o.Kind == "DATASTORE" && (o.CapacityBytes == nil || o.UsedBytes == nil) {
			t.Fatalf("datastore without capacity: %+v", o)
		}
	}
	if count["HOST"] < 1 || count["VM"] < 1 || count["DATASTORE"] < 1 {
		t.Fatalf("counts: %v", count)
	}
}

func TestVMwareRefusesWrongCertificateAndCredential(t *testing.T) {
	task := simulatedVCenter(t)
	_, fingerprint, _ := collect(context.Background(), task)

	changed := task
	changed.TLSSHA256 = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
	if _, _, code := collect(context.Background(), changed); code != codeTLSMismatch {
		t.Fatalf("certificate: %s", code)
	}
	wrong := task
	wrong.TLSSHA256, wrong.Secret = fingerprint, []byte("wrong-password")
	if _, _, code := collect(context.Background(), wrong); code != codeAuth {
		t.Fatalf("credential: %s", code)
	}
	unknown := task
	unknown.Kind = "OTHER"
	if _, _, code := collect(context.Background(), unknown); code != codeUnsupported {
		t.Fatalf("kind: %s", code)
	}
}
