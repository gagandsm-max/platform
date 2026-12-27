package flow

import (
	"encoding/json"
	"testing"
)

func TestV9DurableLayoutPreservesFieldSchema(t *testing.T) {
	layout := V9RecordLayout{kind: V9DataTemplate, scopes: 0, width: 8, fields: []V9TemplateField{{Type: 1, Length: 8}}}
	wire, err := json.Marshal(layout)
	if err != nil {
		t.Fatal(err)
	}
	var got map[string]json.RawMessage
	if err = json.Unmarshal(wire, &got); err != nil {
		t.Fatal(err)
	}
	if len(got["fields"]) == 0 || string(got["width"]) != "8" {
		t.Fatalf("durable schema lost: %s", wire)
	}
}
