package agentreceiver

import (
	"encoding/json"
	"testing"
)

func TestClaimedHostIDReadsWhatCoreWillCheck(t *testing.T) {
	record := func(payload string) DeliveryRecord { return DeliveryRecord{Payload: json.RawMessage(payload)} }
	for name, tc := range map[string]struct {
		records []DeliveryRecord
		host    string
		ok      bool
	}{
		"payload":      {[]DeliveryRecord{record(`{"hostId":"host-a"}`)}, "host-a", true},
		"observations": {[]DeliveryRecord{record(`{"observations":[{"hostId":"host-a"}]}`)}, "host-a", true},
		"none":         {[]DeliveryRecord{record(`{"value":1}`), record(`[1]`)}, "", true},
		"no host":      {[]DeliveryRecord{record(`{"observations":[{}]}`), record(`{"observations":[{}]}`)}, "", false},
		"one missing":   {[]DeliveryRecord{record(`{"hostId":"host-a"}`), record(`{"value":1}`)}, "host-a", false},
		"later only":   {[]DeliveryRecord{record(`{"observations":[{},{"hostId":"host-a"}]}`)}, "", false},
		"key case":     {[]DeliveryRecord{record(`{"hostId":"host-a","HOSTID":"host-b"}`)}, "host-a", true},
		"as string":    {[]DeliveryRecord{record(`"{\"hostId\":\"host-a\"}"`)}, "host-a", true},
		"two hosts":    {[]DeliveryRecord{record(`{"hostId":"host-a"}`), record(`{"hostId":"host-b"}`)}, "", false},
		"mixed record": {[]DeliveryRecord{record(`{"hostId":"host-a","observations":[{"hostId":"host-b"}]}`)}, "", false},
	} {
		t.Run(name, func(t *testing.T) {
			host, ok := claimedHostID(tc.records)
			if host != tc.host || ok != tc.ok {
				t.Fatalf("claimedHostID = %q, %v; want %q, %v", host, ok, tc.host, tc.ok)
			}
		})
	}
}
