package snmptrap

import (
	"context"
	"encoding/json"
	"log/slog"
	"net"
	"net/netip"
	"strconv"
	"testing"
	"time"

	"github.com/gosnmp/gosnmp"
	"platform/sensor/internal/spool"
)

func TestTrapUDPV2cDurableSpoolE2E(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })

	bindings, err := NewBindingRegistry(SourceBinding{
		SourceAddr:       netip.MustParseAddr("127.0.0.1"),
		SensorID:         "sensor-trap-1",
		TenantID:         "tenant-trap-1",
		NotifierEntityID: "entity-trap-1",
	})
	if err != nil {
		t.Fatal(err)
	}
	component, err := NewUDPComponent(AssemblyConfig{
		UDP: UDPConfig{
			BindAddress: "127.0.0.1", Port: 0, MaxDatagramBytes: 65535,
			ReadTimeout: 200 * time.Millisecond, ShutdownGrace: time.Second, SensorID: "sensor-trap-1",
		},
		Sink: SinkConfig{SensorID: "sensor-trap-1", Bindings: bindings, MaxEnvelopeBytes: 1 << 20},
	}, disk)
	if err != nil {
		t.Fatal(err)
	}
	if err := component.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = component.Shutdown(context.Background()) })

	listen := component.Snapshot().Receiver.ListenAddress
	host, portStr, err := net.SplitHostPort(listen)
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		t.Fatal(err)
	}

	client := &gosnmp.GoSNMP{
		Target:    host,
		Port:      uint16(port),
		Version:   gosnmp.Version2c,
		Community: "public",
		Timeout:   time.Second,
		Retries:   1,
	}
	if err := client.Connect(); err != nil {
		t.Fatal(err)
	}
	defer client.Conn.Close()
	_, err = client.SendTrap(gosnmp.SnmpTrap{
		Variables: []gosnmp.SnmpPDU{
			{Name: ".1.3.6.1.2.1.1.3.0", Type: gosnmp.TimeTicks, Value: uint32(100)},
			{Name: ".1.3.6.1.6.3.1.1.4.1.0", Type: gosnmp.ObjectIdentifier, Value: ".1.3.6.1.6.3.1.1.5.1"},
		},
	})
	if err != nil {
		t.Fatal(err)
	}

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if component.Snapshot().Receiver.Accepted == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if snap := component.Snapshot().Receiver; snap.Parsed != 1 || snap.Accepted != 1 {
		t.Fatalf("receiver=%+v", snap)
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 || batch.Records[0].Class != spool.ClassEvent || batch.Records[0].Type != RecordTypeV2cTrap {
		t.Fatalf("spool=%+v", batch.Records)
	}
	var env map[string]any
	if err := json.Unmarshal(batch.Records[0].Payload, &env); err != nil {
		t.Fatal(err)
	}
	if env["tenantId"] != "tenant-trap-1" || env["community"] != "" {
		t.Fatalf("envelope=%v", env)
	}
}

func TestTrapUDPInformACKsAfterDurableAccept(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	bindings, err := NewBindingRegistry(SourceBinding{
		SourceAddr:       netip.MustParseAddr("127.0.0.1"),
		SensorID:         "sensor-trap-inform",
		TenantID:         "tenant-trap-inform",
		NotifierEntityID: "entity-trap-inform",
	})
	if err != nil {
		t.Fatal(err)
	}
	component, err := NewUDPComponent(AssemblyConfig{
		UDP: UDPConfig{
			BindAddress: "127.0.0.1", Port: 0, MaxDatagramBytes: 65535,
			ReadTimeout: 200 * time.Millisecond, ShutdownGrace: time.Second, SensorID: "sensor-trap-inform",
		},
		Sink: SinkConfig{SensorID: "sensor-trap-inform", Bindings: bindings, MaxEnvelopeBytes: 1 << 20},
	}, disk)
	if err != nil {
		t.Fatal(err)
	}
	if err := component.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = component.Shutdown(context.Background()) })

	listen := component.Snapshot().Receiver.ListenAddress
	host, portStr, err := net.SplitHostPort(listen)
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		t.Fatal(err)
	}
	client := &gosnmp.GoSNMP{
		Target: host, Port: uint16(port), Version: gosnmp.Version2c, Community: "public",
		Timeout: 2 * time.Second, Retries: 1,
	}
	if err := client.Connect(); err != nil {
		t.Fatal(err)
	}
	defer client.Conn.Close()
	resp, err := client.SendTrap(gosnmp.SnmpTrap{
		IsInform: true,
		Variables: []gosnmp.SnmpPDU{
			{Name: ".1.3.6.1.2.1.1.3.0", Type: gosnmp.TimeTicks, Value: uint32(7)},
			{Name: ".1.3.6.1.6.3.1.1.4.1.0", Type: gosnmp.ObjectIdentifier, Value: ".1.3.6.1.6.3.1.1.5.3"},
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	if resp == nil || resp.PDUType != gosnmp.GetResponse {
		t.Fatalf("inform response=%+v", resp)
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		snap := component.Snapshot().Receiver
		if snap.Accepted == 1 && snap.InformACKs == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if snap := component.Snapshot().Receiver; snap.Accepted != 1 || snap.InformACKs != 1 {
		t.Fatalf("receiver=%+v", snap)
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 || batch.Records[0].Class != spool.ClassEvent {
		t.Fatalf("spool=%+v", batch.Records)
	}
}

func TestTrapUDPUnboundQuarantine(t *testing.T) {
	disk, err := spool.Open(spool.Config{Dir: t.TempDir(), MaxRecordBytes: 1 << 20, Logger: slog.Default()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = disk.Close() })
	reg, err := NewBindingRegistry()
	if err != nil {
		t.Fatal(err)
	}
	component, err := NewUDPComponent(AssemblyConfig{
		UDP: UDPConfig{
			BindAddress: "127.0.0.1", Port: 0, MaxDatagramBytes: 65535,
			ReadTimeout: 200 * time.Millisecond, ShutdownGrace: time.Second, SensorID: "sensor-trap-q",
		},
		Sink: SinkConfig{SensorID: "sensor-trap-q", Bindings: reg, MaxEnvelopeBytes: 1 << 20},
	}, disk)
	if err != nil {
		t.Fatal(err)
	}
	if err := component.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = component.Shutdown(context.Background()) })

	listen := component.Snapshot().Receiver.ListenAddress
	host, portStr, err := net.SplitHostPort(listen)
	if err != nil {
		t.Fatal(err)
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		t.Fatal(err)
	}
	client := &gosnmp.GoSNMP{
		Target: host, Port: uint16(port), Version: gosnmp.Version2c, Community: "public",
		Timeout: time.Second, Retries: 1,
	}
	if err := client.Connect(); err != nil {
		t.Fatal(err)
	}
	defer client.Conn.Close()
	_, err = client.SendTrap(gosnmp.SnmpTrap{
		Variables: []gosnmp.SnmpPDU{
			{Name: ".1.3.6.1.2.1.1.3.0", Type: gosnmp.TimeTicks, Value: uint32(1)},
			{Name: ".1.3.6.1.6.3.1.1.4.1.0", Type: gosnmp.ObjectIdentifier, Value: ".1.3.6.1.6.3.1.1.5.1"},
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if component.Snapshot().Receiver.Accepted == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	batch, err := disk.ReadBatch(10, 1<<20)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Records) != 1 || batch.Records[0].Class != spool.ClassOperational || batch.Records[0].Type != RecordTypeQuarantineUnbound {
		t.Fatalf("spool=%+v", batch.Records)
	}
}
