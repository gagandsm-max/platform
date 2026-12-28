package coreclient

import (
	"context"
	"io"
	"net/http"
	"testing"
)

func TestFetchPollAssignments(t *testing.T) {
	cases := []struct {
		name   string
		status int
		body   string
		ok     bool
		empty  bool
	}{
		{"empty", 204, "", true, true},
		{"assignments", 200, `{"schemaVersion":1,"tenantId":"t","sensorId":"sensor-net-01","assignments":[{"grantId":"g","port":1161,"windowStart":"2026-12-28T00:00:00Z","windowEnd":"2026-12-29T00:00:00Z"}]}`, true, false},
		{"unknown", 200, `{"schemaVersion":1,"unexpected":true}`, false, false},
		{"trailing", 200, `{"schemaVersion":1} {}`, false, false},
		{"forbidden", 403, `{}`, false, false},
		{"disabled", 404, `{}`, false, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			client := controlMTLSClient(t, 0, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != pollAssignmentsPath || r.Method != http.MethodGet {
					t.Errorf("unexpected %s %s", r.Method, r.URL.Path)
				}
				if r.TLS == nil || len(r.TLS.PeerCertificates) == 0 {
					t.Error("missing client certificate")
				}
				w.WriteHeader(tc.status)
				_, _ = io.WriteString(w, tc.body)
			}))
			out, err := client.FetchPollAssignments(context.Background())
			if (err == nil) != tc.ok {
				t.Fatalf("out=%v err=%v", out, err)
			}
			if tc.ok && (out == nil) != tc.empty {
				t.Fatalf("unexpected result: %v", out)
			}
			if tc.ok && !tc.empty && (len(out.Assignments) != 1 || out.Assignments[0].Port != 1161) {
				t.Fatalf("unexpected assignments: %v", out)
			}
		})
	}
}
