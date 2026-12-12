package flow

import "encoding/json"

// MarshalJSON preserves immutable template layout provenance beside durable raw rows.
// The parser keeps descriptors private; exporting a JSON snapshot does not expose mutation.
func (l V9RecordLayout) MarshalJSON() ([]byte, error) {
	return json.Marshal(struct {
		Kind       V9TemplateKind    `json:"kind"`
		ScopeCount int               `json:"scopeCount"`
		Width      int               `json:"width"`
		Fields     []V9TemplateField `json:"fields"`
	}{l.kind, l.scopes, l.width, l.fields})
}
