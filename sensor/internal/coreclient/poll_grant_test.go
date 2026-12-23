package coreclient

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func grantFixture() map[string]any {
	return map[string]any{
		"grantId": "018f0e0a-0000-7000-8000-000000000001", "tenantId": "018f0e0a-0000-7000-8000-000000000002", "sensorId": "sensor-1",
		"entityId": "018f0e0a-0000-7000-8000-000000000003", "endpointId": "018f0e0a-0000-7000-8000-000000000004", "protocol": "ICMP",
		"grantGeneration": 1, "assignmentId": "icmp-1", "assignmentGeneration": 2, "planChecksum": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
		"incarnationId": "018f0e0a-0000-7000-8000-000000000005", "incarnationGeneration": 3, "target": "192.0.2.1",
		"windowStart": "2026-12-07T12:00:00Z", "windowEnd": "2026-12-07T12:01:00Z", "executionAdmissionAuthorized": false}
}
func TestBoundPollGrantSnapshotDoesNotAuthorizeExecution(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "GET" || r.URL.Path != "/api/v1/sensor/poll-grants/018f0e0a-0000-7000-8000-000000000001" {
			t.Errorf("unexpected route")
		}
		json.NewEncoder(w).Encode(grantFixture())
	}))
	defer server.Close()
	out, err := testClient(t, server).FetchBoundPollGrant(context.Background(), "018f0e0a-0000-7000-8000-000000000001")
	if err != nil {
		t.Fatal(err)
	}
	if out.ExecutionAdmissionAuthorized == nil || *out.ExecutionAdmissionAuthorized {
		t.Fatal("snapshot admitted execution")
	}
}
func TestBoundPollGrantRejectsInconsistentOrUnauthorizedSnapshots(t *testing.T) {
	for _, field := range []string{"grantId", "planChecksum", "assignmentGeneration", "incarnationId", "executionAdmissionAuthorized", "windowEnd"} {
		t.Run(field, func(t *testing.T) {
			payload := grantFixture()
			switch field {
			case "grantId":
				payload[field] = "018f0e0a-0000-7000-8000-000000000099"
			case "planChecksum":
				payload[field] = "bad"
			case "assignmentGeneration":
				payload[field] = 0
			case "incarnationId":
				payload[field] = "client-chosen"
			case "executionAdmissionAuthorized":
				payload[field] = true
			case "windowEnd":
				payload[field] = "2026-12-07T11:00:00Z"
			}
			server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { json.NewEncoder(w).Encode(payload) }))
			defer server.Close()
			if _, err := testClient(t, server).FetchBoundPollGrant(context.Background(), "018f0e0a-0000-7000-8000-000000000001"); !IsCode(err, CodeProtocol) {
				t.Fatalf("expected refusal got %v", err)
			}
		})
	}
}
func TestBoundPollGrantMissingAuthorityAndPathTraversalRefused(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		payload := grantFixture()
		delete(payload, "executionAdmissionAuthorized")
		json.NewEncoder(w).Encode(payload)
	}))
	defer server.Close()
	client := testClient(t, server)
	if _, err := client.FetchBoundPollGrant(context.Background(), "018f0e0a-0000-7000-8000-000000000001"); !IsCode(err, CodeProtocol) {
		t.Fatalf("missing disposition accepted %v", err)
	}
	if _, err := client.FetchBoundPollGrant(context.Background(), "../credentials"); !IsCode(err, CodeInvalidConfig) {
		t.Fatalf("invalid selector accepted %v", err)
	}
}

func TestBoundPollGrantRejectsUnknownAndTrailingAuthorityData(t *testing.T) {
	for _, fixture := range []string{"unknown-field", "trailing-object", "trailing-invalid"} {
		t.Run(fixture, func(t *testing.T) {
			payload := grantFixture()
			if fixture == "unknown-field" {
				payload["unverifiedAuthoritySecret"] = "sensitive-canary"
			}
			raw, err := json.Marshal(payload)
			if err != nil {
				t.Fatal(err)
			}
			switch fixture {
			case "trailing-object":
				raw = append(raw, []byte(` {"secret":"sensitive-canary"}`)...)
			case "trailing-invalid":
				raw = append(raw, []byte(` sensitive-canary`)...)
			}
			server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write(raw) }))
			defer server.Close()
			_, err = testClient(t, server).FetchBoundPollGrant(context.Background(), "018f0e0a-0000-7000-8000-000000000001")
			if !IsCode(err, CodeProtocol) {
				t.Fatalf("unverified response accepted: %v", err)
			}
			if strings.Contains(err.Error(), "sensitive-canary") || strings.Contains(err.Error(), "unverifiedAuthoritySecret") {
				t.Fatal("response bytes leaked in error")
			}
		})
	}
}
