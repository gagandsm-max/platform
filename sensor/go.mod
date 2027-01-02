module platform/sensor

go 1.26.0

require (
	github.com/gosnmp/gosnmp v1.44.0
	golang.org/x/net v0.58.0
)

require (
	github.com/google/uuid v1.6.0 // indirect
	github.com/vmware/govmomi v0.56.2
	gopkg.in/yaml.v3 v3.0.1 // indirect
)

// OSS-025 SSH: used by internal/ncm only.
require golang.org/x/crypto v0.55.0

// Indirect dependency of golang.org/x/net and golang.org/x/crypto. x/term and x/text
// are not imported by this module's packages, so they are not pinned here.
require golang.org/x/sys v0.47.0
