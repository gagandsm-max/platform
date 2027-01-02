package flowintegration

import (
	"context"
	"errors"
	"net/netip"
	"testing"

	"platform/sensor/internal/coreclient"
)

type fakeExporters struct {
	list coreclient.FlowExporters
	err  error
}

func (f *fakeExporters) FetchFlowExporters(context.Context) (coreclient.FlowExporters, error) {
	return f.list, f.err
}

func TestExporterSyncReplacesOnlyCoreSuppliedBindings(t *testing.T) {
	registry, err := NewBindingRegistry(ExporterBinding{ExporterAddr: netip.MustParseAddr("192.0.2.1"),
		TenantID: "tenant", ExporterEntityID: "configured"})
	if err != nil {
		t.Fatal(err)
	}
	source := &fakeExporters{list: coreclient.FlowExporters{TenantID: "tenant", Exporters: []coreclient.FlowExporter{
		{EntityID: "one", Address: "192.0.2.10"},
		{EntityID: "overridden", Address: "192.0.2.1"},
		{EntityID: "shared-a", Address: "192.0.2.20"},
		{EntityID: "shared-b", Address: "192.0.2.20"},
		{EntityID: "bad", Address: "not-an-address"},
	}}}
	sync := NewExporterSync(source, registry, 0, nil)
	if err := sync.Once(context.Background()); err != nil {
		t.Fatal(err)
	}
	resolve := func(address string) (string, ErrorCode) {
		got, err := registry.Resolve(BindingLookup{ExporterAddr: netip.MustParseAddr(address)})
		return got.ExporterEntityID, CodeOf(err)
	}
	for address, want := range map[string]string{"192.0.2.10": "one", "192.0.2.1": "configured"} {
		if got, code := resolve(address); got != want {
			t.Fatalf("%s = %q (%s), want %q", address, got, code, want)
		}
	}
	if _, code := resolve("192.0.2.20"); code != CodeExporterAmbiguous {
		t.Fatalf("shared address code = %s", code)
	}

	source.err = errors.New("core unreachable")
	if err := sync.Once(context.Background()); err == nil {
		t.Fatal("expected an error")
	}
	if got, _ := resolve("192.0.2.10"); got != "one" {
		t.Fatal("the last list must be kept while Core is unreachable")
	}

	source.list, source.err = coreclient.FlowExporters{TenantID: "tenant"}, nil
	if err := sync.Once(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, code := resolve("192.0.2.10"); code != CodeExporterUnbound {
		t.Fatalf("removed device code = %s", code)
	}
}
