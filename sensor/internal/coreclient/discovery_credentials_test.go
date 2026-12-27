package coreclient

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestDiscoveryCredentialClientScopeSelectorsAndSecretRedaction(t *testing.T) {
	requestID := "018f0e0a-0000-7000-8000-000000000001"
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" || r.URL.Path != "/api/v1/sensor/credentials/discovery:resolve" {
			t.Errorf("wrong route")
		}
		var in map[string]any
		if json.NewDecoder(r.Body).Decode(&in) != nil || len(in) != 3 || in["requestId"] != requestID || in["assignmentVersion"] != float64(3) || in["target"] != "192.0.2.1" {
			t.Errorf("wrong selector")
		}
		fmt.Fprint(w, `{"tenantId":"tenant","sensorId":"sensor","requestId":"`+requestID+`","assignmentVersion":3,"profileRef":"profile","target":"192.0.2.1","expiresAt":"2099-01-01T00:00:00Z","material":{"version":"2c","community":"synthetic-sensitive","legacyAcknowledged":true}}`)
	}))
	defer server.Close()
	out, err := testClient(t, server).ResolveDiscoveryCredential(context.Background(), requestID, 3, "192.0.2.1")
	if err != nil || out.Material.Community != "synthetic-sensitive" {
		t.Fatalf("valid response refused: %v", err)
	}
	if strings.Contains(fmt.Sprintf("%v %#v %v %#v", out, out, out.Material, out.Material), "synthetic-sensitive") {
		t.Fatal("formatting leaked material")
	}
}
func TestDiscoveryCredentialClientStrictDecodeAndSanitizedFailure(t *testing.T) {
	for _, body := range []string{`{"material":{"community":"synthetic-sensitive","unknown":1}}`, `{"material":{"community":"synthetic-sensitive"}} {}`, `{"material":{"community":"synthetic-sensitive"`, ``} {
		t.Run(fmt.Sprint(len(body)), func(t *testing.T) {
			server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, body) }))
			defer server.Close()
			_, err := testClient(t, server).ResolveDiscoveryCredential(context.Background(), "018f0e0a-0000-7000-8000-000000000001", 3, "192.0.2.1")
			if !IsCode(err, CodeProtocol) {
				t.Fatalf("expected protocol refusal: %v", err)
			}
			if strings.Contains(fmt.Sprintf("%+v", err), "synthetic-sensitive") {
				t.Fatal("secret leaked through error")
			}
		})
	}
}
