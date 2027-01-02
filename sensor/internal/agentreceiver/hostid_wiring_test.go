package agentreceiver

import (
	"context"
	"encoding/json"
	"net/http"
	"testing"

	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/runtime"
)

// hostRecordingClient stands in for Core and records what the Sensor asked about.
type hostRecordingClient struct {
	coreclient.AgentAuthorityView
	hostID string
	count  int
	refuse error
}

func (c *hostRecordingClient) ResolveAgentAuthority(context.Context, string) (coreclient.AgentAuthorityView, error) {
	panic("the host-aware call must be used")
}

func (c *hostRecordingClient) ResolveAgentAuthorityForHost(_ context.Context, _, hostID string, count int) (coreclient.AgentAuthorityView, error) {
	c.hostID, c.count = hostID, count
	return c.AgentAuthorityView, c.refuse
}

// The production client must keep satisfying the optional interface, or the check silently turns off.
var _ hostAwareAuthorityClient = (*coreclient.Client)(nil)

func TestReceiverAsksCoreAboutTheDeliveryHostAndStoresNothingOnRefusal(t *testing.T) {
	ident := NewStaticTestIdentityVerifier()
	ident.AllowCommonName("agent-1", "agent-1")
	core := &hostRecordingClient{refuse: &coreclient.CoreAPIError{HTTPStatus: http.StatusForbidden, Code: "ERR_AGENT_ENTITY_IDENTIFIER_UNPROVEN"}}
	authorizer, err := NewCoreBackedAuthorizer(core, "sensor-infra-01")
	if err != nil {
		t.Fatalf("authorizer: %v", err)
	}
	sink := NewInMemoryAcceptanceSink()
	rcv := newTestReceiver(t, runtime.RoleInfrastructure, ident, authorizer, sink)
	srv, client := mockTLSServer(rcv, "agent-1")
	defer srv.Close()

	payload := []byte(`{"hostId":"host-a","observations":[{"value":1}]}`)
	body, _ := json.Marshal(sampleEnvelope("agent-1", "tenant-1",
		sampleRecord(1, "r-1", payload), sampleRecord(2, "r-2", payload)))
	resp := postJSON(t, client, srv.URL+EndpointPath, body)
	defer resp.Body.Close()

	if core.hostID != "host-a" || core.count != 2 {
		t.Fatalf("Core was asked about %q with %d records", core.hostID, core.count)
	}
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("refusal must reach the Agent, got %d", resp.StatusCode)
	}
	if accepted := rcv.metrics.AcceptedBatches.Load(); accepted != 0 {
		t.Fatalf("refused delivery was accepted %d times", accepted)
	}
}
