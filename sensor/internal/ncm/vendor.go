// Package ncm fetches a device configuration over SSH for Network Configuration Management.
package ncm

import "strings"

// vendor describes how to read one platform's configuration. The command is fixed here: Core and
// operators select a vendor id and never send command text.
type vendor struct {
	command string
	// endMarker is the last non-blank line of a complete configuration, when the platform has one.
	endMarker string
	// rejected are prefixes of the first output line when the device refused the command but
	// still reported success.
	rejected []string
}

// linuxCommand reads a fixed list of readable files. It deliberately excludes password databases.
const linuxCommand = `for f in /etc/hostname /etc/hosts /etc/resolv.conf /etc/network/interfaces ` +
	`/etc/fstab /etc/sysctl.conf /etc/ssh/sshd_config; do ` +
	`if [ -r "$f" ]; then echo "### $f"; cat "$f"; fi; done`

var vendors = map[string]vendor{
	"cisco_ios":        {command: "show running-config", endMarker: "end", rejected: []string{"%"}},
	"cisco_nxos":       {command: "show running-config", rejected: []string{"%"}},
	"arista_eos":       {command: "show running-config", endMarker: "end", rejected: []string{"%"}},
	"juniper_junos":    {command: "show configuration | display set | no-more", rejected: []string{"error:", "syntax error", "unknown command"}},
	"fortinet_fortios": {command: "show full-configuration", endMarker: "end", rejected: []string{"Unknown action", "command parse error"}},
	"linux":            {command: linuxCommand},
}

func (v vendor) refused(output string) bool {
	first := strings.TrimSpace(output)
	if i := strings.IndexByte(first, '\n'); i >= 0 {
		first = first[:i]
	}
	for _, prefix := range v.rejected {
		if strings.HasPrefix(first, prefix) {
			return true
		}
	}
	return false
}

func (v vendor) complete(output string) bool {
	if v.endMarker == "" {
		return false
	}
	trimmed := strings.TrimRight(output, " \t\r\n")
	last := trimmed[strings.LastIndexByte(trimmed, '\n')+1:]
	return strings.TrimSpace(last) == v.endMarker
}
