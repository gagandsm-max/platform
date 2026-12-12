package coreclient

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func pollLeaseFixture() PollLease {
	now := time.Date(2026, 12, 7, 12, 0, 0, 0, time.UTC)
	return PollLease{LeaseID: "018f0e0a-0000-7000-8000-000000000001", GrantID: "018f0e0a-0000-7000-8000-000000000002", OwnerID: "018f0e0a-0000-7000-8000-000000000003", Token: "018f0e0a-0000-7000-8000-000000000004", Fence: 1, SlotDue: now.Add(-time.Second), ServerNow: now, ExpiresAt: now.Add(time.Second), AssignmentID: "assignment", AssignmentGeneration: 2, PlanChecksum: strings.Repeat("a", 64), TenantID: "018f0e0a-0000-7000-8000-000000000005", EntityID: "018f0e0a-0000-7000-8000-000000000006", SensorID: "sensor-1", Protocol: "ICMP", Target: "192.0.2.1", Status: "ACTIVE"}
}
func TestPollLeaseUsesStrictBoundedAuthorityResponse(t *testing.T) {
	for _, variation := range []string{"valid", "unknown", "trailing", "missing-token", "expired", "wrong-status"} {
		t.Run(variation, func(t *testing.T) {
			lease := pollLeaseFixture()
			var body []byte
			switch variation {
			case "missing-token":
				lease.Token = ""
			case "expired":
				lease.ExpiresAt = lease.ServerNow
			case "wrong-status":
				lease.Status = "CANCELLED"
			}
			body, _ = json.Marshal(lease)
			if variation == "unknown" {
				body = append(body[:len(body)-1], []byte(`,"secret-canary":"sensitive-value"}`)...)
			}
			if variation == "trailing" {
				body = append(body, []byte(` {"secret-canary":"sensitive-value"}`)...)
			}
			server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method != "POST" || r.URL.Path != "/api/v1/sensor/poll-leases:claim" {
					t.Error("unexpected route")
				}
				_, _ = w.Write(body)
			}))
			defer server.Close()
			_, err := testClient(t, server).ClaimPollLease(context.Background(), PollLeaseClaim{AssignmentID: "assignment", AssignmentGeneration: 2, PlanChecksum: lease.PlanChecksum, OwnerID: lease.OwnerID, SlotDue: lease.SlotDue})
			if variation == "valid" {
				if err != nil {
					t.Fatal(err)
				}
			} else {
				if !IsCode(err, CodeProtocol) {
					t.Fatalf("invalid authority accepted: %v", err)
				}
				if strings.Contains(err.Error(), "secret-canary") || strings.Contains(err.Error(), "sensitive-value") {
					t.Fatal("response leaked")
				}
			}
		})
	}
}
func TestPollLeaseStatusCodesDoNotGrantAuthorityOrLeakBody(t *testing.T) {
	for _, status := range []int{401, 403, 404, 409, 429, 503} {
		t.Run(http.StatusText(status), func(t *testing.T) {
			server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(status)
				_, _ = w.Write([]byte("secret-canary"))
			}))
			defer server.Close()
			_, err := testClient(t, server).ClaimPollLease(context.Background(), PollLeaseClaim{})
			if err == nil || strings.Contains(err.Error(), "secret-canary") {
				t.Fatal("failed acquisition treated as authority or leaked")
			}
			if status == 503 && !IsTransient(err) {
				t.Fatal("Core outage classification lost")
			}
		})
	}
}
func TestRecurringCredentialResponseBindsActualLease(t *testing.T) {
	lease := pollLeaseFixture()
	for _, valid := range []bool{true, false} {
		t.Run(map[bool]string{true: "bound", false: "foreign-lease"}[valid], func(t *testing.T) {
			response := PollLeaseCredential{GrantID: lease.GrantID, LeaseID: lease.LeaseID, OwnerID: lease.OwnerID, AssignmentGeneration: lease.AssignmentGeneration, PlanChecksum: lease.PlanChecksum, Target: lease.Target, ExpiresAt: lease.ExpiresAt, Material: SNMPCredentialMaterial{Version: "2c", Community: "secret-canary", LegacyAcknowledged: true}}
			if !valid {
				response.LeaseID = lease.GrantID
			}
			server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != "/api/v1/sensor/poll-leases/"+lease.LeaseID+":credentials" {
					t.Error("credential route mismatch")
				}
				_ = json.NewEncoder(w).Encode(response)
			}))
			defer server.Close()
			out, err := testClient(t, server).ResolvePollLeaseCredential(context.Background(), lease)
			if valid {
				if err != nil {
					t.Fatal(err)
				}
				if strings.Contains(out.String(), "secret-canary") {
					t.Fatal("credential diagnostics leaked")
				}
			} else if !IsCode(err, CodeProtocol) {
				t.Fatal("foreign lease credential accepted")
			}
		})
	}
}

func TestLeaseRelinquishmentRequiresBoundDurableReceipt(t *testing.T) {
	id := pollLeaseFixture().LeaseID
	for _, body := range []string{`{"status":"CANCELLED"}`, `{"leaseId":"` + id + `","status":"CANCELLED","fence":1}`, `{"leaseId":"` + id + `","status":"CANCELLED","fence":1} {}`} {
		server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write([]byte(body)) }))
		client := testClient(t, server)
		err := client.CancelPollLease(context.Background(), id, PollLeaseProof{OwnerID: pollLeaseFixture().OwnerID, Token: pollLeaseFixture().Token})
		server.Close()
		valid := body == `{"leaseId":"`+id+`","status":"CANCELLED","fence":1}`
		if valid && err != nil {
			t.Fatal(err)
		}
		if !valid && !IsCode(err, CodeProtocol) {
			t.Fatal("missing/malformed release receipt treated as confirmed")
		}
	}
}
