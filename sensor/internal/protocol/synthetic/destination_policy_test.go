package synthetic

import (
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

// SEC-SEN-002 synthetic destination policy: default production limits reject
// loopback/link-local/unspecified connect targets while RFC1918 remains allowed.
func TestSEC_SEN_002_SyntheticDestinationPolicy(t *testing.T) {
	prodLimits := Limits{
		MaxTimeout: 2 * time.Second, MaxSchedulerPayloadBytes: 16 << 10, MaxResultBytes: 16 << 10,
		MaxTargetBytes: 512, MaxURLBytes: 2048, MaxDNSAnswers: 8, MaxRedirects: 4,
		MaxResponseBytes: 4096, MaxExpectedStatuses: 8, MaxExpectedContentBytes: 1024,
		MaxHeaders: 16, MaxHeaderNameBytes: 128, MaxHeaderValueBytes: 1024,
		MaxCABundleBytes: 32 << 10, MaxCertificateChain: 4, MaxSANs: 16, MaxDiagnosticTextBytes: 1024,
		AllowLoopbackTargets: false,
	}
	prod, err := NewCollector(prodLimits)
	if err != nil {
		t.Fatal(err)
	}

	prohibitedTCP := []string{
		"127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "0.0.0.0", "::",
		"169.254.169.254", "fe80::1", "localhost",
	}
	for _, target := range prohibitedTCP {
		t.Run("tcp-prohibited-"+target, func(t *testing.T) {
			_, err := prod.TCP(context.Background(), TCPRequest{Target: target, Port: 443, Timeout: time.Second})
			if CodeOf(err) != CodeSecurityViolation {
				t.Fatalf("target %q: want CodeSecurityViolation got %s (%v)", target, CodeOf(err), err)
			}
		})
	}

	for _, target := range []string{"192.168.1.1", "10.0.0.1", "172.16.0.1", "2001:db8::1", "example.test"} {
		t.Run("tcp-permitted-"+target, func(t *testing.T) {
			c, err := NewCollector(prodLimits)
			if err != nil {
				t.Fatal(err)
			}
			c.tcpDial = func(context.Context, string, string) (net.Conn, error) { return &fakeConn{}, nil }
			c.hostLookup = func(context.Context, string) ([]net.IP, error) {
				return []net.IP{net.ParseIP("192.0.2.10")}, nil
			}
			if _, err := c.TCP(context.Background(), TCPRequest{Target: target, Port: 443, Timeout: time.Second}); err != nil {
				t.Fatalf("permitted target %q rejected: %v", target, err)
			}
		})
	}

	_, err = prod.DNS(context.Background(), DNSRequest{
		Hostname: "example.test", RecordType: DNSRecordA,
		ResolverAddress: "169.254.169.254:53", Timeout: time.Second, MaxAnswers: 1,
	})
	if CodeOf(err) != CodeSecurityViolation {
		t.Fatalf("link-local DNS resolver: want security violation got %s (%v)", CodeOf(err), err)
	}

	_, err = prod.HTTP(context.Background(), HTTPRequest{
		URL: "http://127.0.0.1:80/", Method: HTTPMethodGET, Timeout: time.Second,
		MaxResponseBytes: 1024, ExpectedStatusCodes: []int{200},
	})
	if CodeOf(err) != CodeSecurityViolation {
		t.Fatalf("loopback HTTP URL: want security violation got %s (%v)", CodeOf(err), err)
	}
	_, err = prod.HTTP(context.Background(), HTTPRequest{
		URL: "http://169.254.169.254/latest/meta-data/", Method: HTTPMethodGET, Timeout: time.Second,
		MaxResponseBytes: 1024, ExpectedStatusCodes: []int{200},
	})
	if CodeOf(err) != CodeSecurityViolation {
		t.Fatalf("link-local HTTP metadata URL: want security violation got %s (%v)", CodeOf(err), err)
	}

	authLimits := prodLimits
	authLimits.AllowLoopbackTargets = true
	auth, err := NewCollector(authLimits)
	if err != nil {
		t.Fatal(err)
	}
	auth.tcpDial = func(context.Context, string, string) (net.Conn, error) { return &fakeConn{}, nil }
	if _, err := auth.TCP(context.Background(), TCPRequest{Target: "127.0.0.1", Port: 443, Timeout: time.Second}); err != nil {
		t.Fatalf("explicitly authorized loopback rejected: %v", err)
	}
	if _, err := auth.TCP(context.Background(), TCPRequest{Target: "169.254.1.1", Port: 80, Timeout: time.Second}); CodeOf(err) != CodeSecurityViolation {
		t.Fatalf("link-local must remain prohibited with AllowLoopbackTargets: %v", err)
	}
}

// SEC-SEN-002: hostname connect targets must re-apply destination policy to the
// actual resolved addresses. A name that resolves only to loopback/link-local
// must fail closed; RFC1918/documentation addresses remain permitted. Resolution
// changes across lookups must not reopen a previously-prohibited destination.
func TestSEC_SEN_002_SyntheticResolvedDestinationPolicy(t *testing.T) {
	prodLimits := Limits{
		MaxTimeout: 2 * time.Second, MaxSchedulerPayloadBytes: 16 << 10, MaxResultBytes: 16 << 10,
		MaxTargetBytes: 512, MaxURLBytes: 2048, MaxDNSAnswers: 8, MaxRedirects: 4,
		MaxResponseBytes: 4096, MaxExpectedStatuses: 8, MaxExpectedContentBytes: 1024,
		MaxHeaders: 16, MaxHeaderNameBytes: 128, MaxHeaderValueBytes: 1024,
		MaxCABundleBytes: 32 << 10, MaxCertificateChain: 4, MaxSANs: 16, MaxDiagnosticTextBytes: 1024,
		AllowLoopbackTargets: false,
	}
	c, err := NewCollector(prodLimits)
	if err != nil {
		t.Fatal(err)
	}
	var lookups [][]net.IP
	c.hostLookup = func(context.Context, string) ([]net.IP, error) {
		if len(lookups) == 0 {
			t.Fatal("unexpected host lookup")
		}
		ips := lookups[0]
		lookups = lookups[1:]
		return ips, nil
	}
	c.tcpDial = func(context.Context, string, string) (net.Conn, error) { return &fakeConn{}, nil }

	lookups = [][]net.IP{{net.ParseIP("127.0.0.1")}}
	if _, err := c.TCP(context.Background(), TCPRequest{Target: "loopback.example.test", Port: 443, Timeout: time.Second}); CodeOf(err) != CodeSecurityViolation {
		t.Fatalf("hostname→loopback: want security violation got %s (%v)", CodeOf(err), err)
	}
	lookups = [][]net.IP{{net.ParseIP("169.254.169.254"), net.ParseIP("fe80::1")}}
	if _, err := c.TCP(context.Background(), TCPRequest{Target: "metadata.example.test", Port: 80, Timeout: time.Second}); CodeOf(err) != CodeSecurityViolation {
		t.Fatalf("hostname→link-local only: want security violation got %s (%v)", CodeOf(err), err)
	}
	lookups = [][]net.IP{{net.ParseIP("127.0.0.1"), net.ParseIP("192.0.2.10")}}
	if _, err := c.TCP(context.Background(), TCPRequest{Target: "mixed.example.test", Port: 443, Timeout: time.Second}); err != nil {
		t.Fatalf("hostname with permitted address among prohibited must dial permitted: %v", err)
	}
	lookups = [][]net.IP{{net.ParseIP("192.0.2.10")}}
	if _, err := c.TCP(context.Background(), TCPRequest{Target: "ok.example.test", Port: 443, Timeout: time.Second}); err != nil {
		t.Fatalf("documentation address rejected: %v", err)
	}

	// Resolution change: first lookup permits, second (re-check path) only loopback.
	lookups = [][]net.IP{{net.ParseIP("10.0.0.5")}, {net.ParseIP("127.0.0.1")}}
	if _, err := c.TCP(context.Background(), TCPRequest{Target: "flip.example.test", Port: 443, Timeout: time.Second}); err != nil {
		t.Fatalf("first permitted resolution rejected: %v", err)
	}
	if _, err := c.TCP(context.Background(), TCPRequest{Target: "flip.example.test", Port: 443, Timeout: time.Second}); CodeOf(err) != CodeSecurityViolation {
		t.Fatalf("resolution change to loopback: want security violation got %s (%v)", CodeOf(err), err)
	}

	// host:port must not bypass shape/destination checks when stuffed into Target.
	if _, err := c.TCP(context.Background(), TCPRequest{Target: "192.0.2.1:443", Port: 443, Timeout: time.Second}); CodeOf(err) != CodeInvalidRequest && CodeOf(err) != CodeSecurityViolation {
		t.Fatalf("host:port Target: want invalid/security got %s (%v)", CodeOf(err), err)
	}
}

func TestSEC_SEN_002_DNSResolverResolvedDestinationPolicy(t *testing.T) {
	prodLimits := Limits{
		MaxTimeout: 2 * time.Second, MaxSchedulerPayloadBytes: 16 << 10, MaxResultBytes: 16 << 10,
		MaxTargetBytes: 512, MaxURLBytes: 2048, MaxDNSAnswers: 8, MaxRedirects: 4,
		MaxResponseBytes: 4096, MaxExpectedStatuses: 8, MaxExpectedContentBytes: 1024,
		MaxHeaders: 16, MaxHeaderNameBytes: 128, MaxHeaderValueBytes: 1024,
		MaxCABundleBytes: 32 << 10, MaxCertificateChain: 4, MaxSANs: 16, MaxDiagnosticTextBytes: 1024,
		AllowLoopbackTargets: false,
	}
	c, err := NewCollector(prodLimits)
	if err != nil {
		t.Fatal(err)
	}
	// Force default lookupDNS path (resolver dial) while injecting prohibited resolution.
	c.dnsLookup = c.lookupDNS
	c.hostLookup = func(context.Context, string) ([]net.IP, error) {
		return []net.IP{net.ParseIP("169.254.169.254")}, nil
	}
	_, err = c.DNS(context.Background(), DNSRequest{
		Hostname: "example.test", RecordType: DNSRecordA,
		ResolverAddress: "resolver.example.test:53", Timeout: time.Second, MaxAnswers: 1,
	})
	if CodeOf(err) != CodeSecurityViolation {
		t.Fatalf("hostname resolver→link-local: want security violation got %s (%v)", CodeOf(err), err)
	}
}

func TestSEC_SEN_002_DNSResolverPermittedResolvedDestination(t *testing.T) {
	prodLimits := Limits{
		MaxTimeout: 2 * time.Second, MaxSchedulerPayloadBytes: 16 << 10, MaxResultBytes: 16 << 10,
		MaxTargetBytes: 512, MaxURLBytes: 2048, MaxDNSAnswers: 8, MaxRedirects: 4,
		MaxResponseBytes: 4096, MaxExpectedStatuses: 8, MaxExpectedContentBytes: 1024,
		MaxHeaders: 16, MaxHeaderNameBytes: 128, MaxHeaderValueBytes: 1024,
		MaxCABundleBytes: 32 << 10, MaxCertificateChain: 4, MaxSANs: 16, MaxDiagnosticTextBytes: 1024,
		AllowLoopbackTargets: false,
	}
	c, err := NewCollector(prodLimits)
	if err != nil {
		t.Fatal(err)
	}
	var dialed string
	c.dnsLookup = c.lookupDNS
	c.hostLookup = func(context.Context, string) ([]net.IP, error) {
		return []net.IP{net.ParseIP("192.0.2.53")}, nil
	}
	// Intercept by wrapping after resolve: replace dnsLookup with controlled success after resolve check.
	c.dnsLookup = func(ctx context.Context, r DNSRequest) ([]net.IP, error) {
		host, port, err := net.SplitHostPort(r.ResolverAddress)
		if err != nil {
			t.Fatal(err)
		}
		dialHost, err := c.resolvePermittedDialHost(ctx, strings.Trim(host, "[]"))
		if err != nil {
			return nil, err
		}
		dialed = net.JoinHostPort(dialHost, port)
		return []net.IP{net.ParseIP("198.51.100.10")}, nil
	}
	out, err := c.DNS(context.Background(), DNSRequest{
		Hostname: "example.test", RecordType: DNSRecordA,
		ResolverAddress: "resolver.example.test:53", Timeout: time.Second, MaxAnswers: 1,
	})
	if err != nil {
		t.Fatalf("permitted resolver rejected: %v", err)
	}
	if dialed != "192.0.2.53:53" {
		t.Fatalf("resolver dial address=%q want 192.0.2.53:53", dialed)
	}
	if len(out.Answers) != 1 || out.Answers[0] != "198.51.100.10" {
		t.Fatalf("answers=%v", out.Answers)
	}
}
