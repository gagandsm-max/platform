package recurring_test

import (
	"context"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/protocol/snmp"
	"platform/sensor/internal/recurring"
	"platform/sensor/internal/scheduler"
	"sync"
	"testing"
	"time"
)

type fakeLeaseCore struct {
	cancelNotify                 chan struct{}
	cancelOnce                   sync.Once
	definition                   *recurring.RecurringDefinition
	material                     *coreclient.SNMPCredentialMaterial
	last                         coreclient.PollLease
	mutate                       func(*coreclient.PollLease)
	claimErr, renewErr           error
	claims, cancels, credentials int
}

func (c *fakeLeaseCore) ClaimPollLease(ctx context.Context, in coreclient.PollLeaseClaim) (coreclient.PollLease, error) {
	c.claims++
	if c.claimErr != nil {
		return coreclient.PollLease{}, c.claimErr
	}
	def := icmpDef()
	if c.definition != nil {
		def = *c.definition
	}
	target := ""
	if def.ICMP != nil {
		target = def.ICMP.Target
	}
	if def.SNMP != nil {
		target = def.SNMP.Target
	}
	c.last = coreclient.PollLease{LeaseID: "018f0e0a-0000-7000-8000-000000000001", GrantID: "018f0e0a-0000-7000-8000-000000000002", OwnerID: in.OwnerID, Token: "018f0e0a-0000-7000-8000-000000000003", Fence: 1, SlotDue: in.SlotDue.Truncate(time.Microsecond), ServerNow: time.Now(), ExpiresAt: time.Now().Add(2 * time.Second), AssignmentID: in.AssignmentID, AssignmentGeneration: in.AssignmentGeneration, PlanChecksum: in.PlanChecksum, TenantID: def.TenantID, SensorID: "sensor-1", EntityID: def.EntityID, Protocol: def.Protocol, Target: target, Status: "ACTIVE"}
	if c.mutate != nil {
		c.mutate(&c.last)
	}
	return c.last, nil
}
func (c *fakeLeaseCore) RenewPollLease(context.Context, string, coreclient.PollLeaseProof) (coreclient.PollLease, error) {
	return c.last, c.renewErr
}
func (c *fakeLeaseCore) CancelPollLease(context.Context, string, coreclient.PollLeaseProof) error {
	c.cancels++
	if c.cancelNotify != nil {
		c.cancelOnce.Do(func() { close(c.cancelNotify) })
	}
	return nil
}
func (c *fakeLeaseCore) ResolvePollLeaseCredential(context.Context, coreclient.PollLease) (coreclient.PollLeaseCredential, error) {
	c.credentials++
	if c.material != nil {
		p := c.last
		return coreclient.PollLeaseCredential{GrantID: p.GrantID, LeaseID: p.LeaseID, OwnerID: p.OwnerID, AssignmentGeneration: p.AssignmentGeneration, PlanChecksum: p.PlanChecksum, Target: p.Target, ExpiresAt: p.ExpiresAt, Material: *c.material}, nil
	}
	return coreclient.PollLeaseCredential{}, errors.New("no SNMP fixture")
}
func leaseFixture(t *testing.T, c *fakeLeaseCore) (*recurring.CoreLeaseAdmission, scheduler.Job) {
	t.Helper()
	a, err := recurring.NewCoreLeaseAdmission(c, "sensor-1")
	if err != nil {
		t.Fatal(err)
	}
	def := icmpDef()
	now := time.Now()
	phase, _ := recurring.ComputePhase(def)
	cadence := time.Duration(def.CadenceMs) * time.Millisecond
	due := time.Unix(0, ((now.UnixNano()-phase.Nanoseconds())/cadence.Nanoseconds())*cadence.Nanoseconds()+phase.Nanoseconds())
	work := recurring.DueWork{Definition: def, CurrentDue: due}
	applied := recurring.AppliedState{Generation: 2, Checksum: recurring.ComputeDesiredChecksum([]recurring.RecurringDefinition{def}), CoreAuthorityEstablished: true, Definitions: []recurring.RecurringDefinition{def}}
	job, err := a.Admit(context.Background(), work, applied, func(recurring.CredentialResolver) (scheduler.Job, error) {
		return scheduler.Job{JobID: "fixture", AssignmentKey: "recurring:icmp-a", AssignmentVersion: 2, TenantID: scheduler.TenantID(def.TenantID), EntityID: scheduler.EntityID(def.EntityID), Kind: "ICMP", Class: scheduler.ClassNetworkPoll, Timeout: time.Second, Payload: []byte("exact-plan")}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	return a, job
}
func TestProductionLeaseAdmissionRequiresCoreClientAndProcessOwner(t *testing.T) {
	if _, err := recurring.NewCoreLeaseAdmission(nil, "sensor-1"); err == nil {
		t.Fatal("missing Core transport admitted execution")
	}
}
func TestLeasePermitCannotAdmitTwoExecutions(t *testing.T) {
	c := &fakeLeaseCore{}
	a, job := leaseFixture(t, c)
	_, finish, err := a.AuthorizeExecution(context.Background(), job)
	if err != nil {
		t.Fatal(err)
	}
	defer finish()
	_, second, err := a.AuthorizeExecution(context.Background(), job)
	if second != nil {
		second()
	}
	if err == nil {
		t.Fatal("same permit admitted a second concurrent execution")
	}
}
func TestLeasePermitBindsExactPayload(t *testing.T) {
	c := &fakeLeaseCore{}
	a, job := leaseFixture(t, c)
	changed := job
	changed.Payload = []byte("changed-plan")
	if _, _, err := a.AuthorizeExecution(context.Background(), changed); err == nil {
		t.Fatal("changed plan admitted")
	}
	_, finish, err := a.AuthorizeExecution(context.Background(), job)
	if err != nil {
		t.Fatal("foreign payload consumed the legitimate permit")
	}
	finish()
}

func TestDefinitiveCoreRevocationStopsBeforeProtocolExecution(t *testing.T) {
	c := &fakeLeaseCore{}
	a, job := leaseFixture(t, c)
	c.renewErr = errors.New("revoked")
	if _, _, err := a.AuthorizeExecution(context.Background(), job); err == nil {
		t.Fatal("revoked authority admitted")
	}
	if c.cancels != 1 {
		t.Fatal("local permit not relinquished")
	}
}
func TestLeaseCannotCrossProcessOwnerOrTarget(t *testing.T) {
	for _, field := range []string{"owner", "target", "generation", "expired"} {
		t.Run(field, func(t *testing.T) {
			c := &fakeLeaseCore{mutate: func(p *coreclient.PollLease) {
				switch field {
				case "owner":
					p.OwnerID = "foreign"
				case "target":
					p.Target = "203.0.113.88"
				case "generation":
					p.AssignmentGeneration++
				case "expired":
					p.ExpiresAt = p.ServerNow.Add(-time.Second)
				}
			}}
			a, _ := recurring.NewCoreLeaseAdmission(c, "sensor-1")
			def := icmpDef()
			_, err := a.Admit(context.Background(), recurring.DueWork{Definition: def, CurrentDue: time.Now()}, recurring.AppliedState{Generation: 2, Checksum: "fixture", CoreAuthorityEstablished: true}, func(recurring.CredentialResolver) (scheduler.Job, error) {
				t.Fatal("unverified lease reached job construction")
				return scheduler.Job{}, nil
			})
			if err == nil {
				t.Fatal("invalid authority admitted")
			}
			if c.credentials != 0 {
				t.Fatal("credentials requested before authority")
			}
		})
	}
}

type captureLeaseSubmitter struct{ jobs []scheduler.Job }

func (s *captureLeaseSubmitter) Submit(job scheduler.Job) (scheduler.Submission, error) {
	s.jobs = append(s.jobs, job)
	return scheduler.Submission{}, nil
}
func TestCoreLeasedSNMPMaterializesOnlyCurrentBoundCredential(t *testing.T) {
	def := validDef("snmp-a")
	client := &fakeLeaseCore{definition: &def, material: &coreclient.SNMPCredentialMaterial{Version: "2c", Community: "fixture-canary", LegacyAcknowledged: true}}
	admission, err := recurring.NewCoreLeaseAdmission(client, "sensor-1")
	if err != nil {
		t.Fatal(err)
	}
	applied := &staticApplied{state: recurring.AppliedState{Generation: 2, Checksum: recurring.ComputeDesiredChecksum([]recurring.RecurringDefinition{def}), Definitions: []recurring.RecurringDefinition{def}, CoreAuthorityEstablished: true}}
	engine := recurring.NewDueEngine()
	submitter := &captureLeaseSubmitter{}
	emitter, err := recurring.NewEmitter(applied, engine, submitter, nil, recurring.EmitterConfig{Admission: admission})
	if err != nil {
		t.Fatal(err)
	}
	if err := emitter.Tick(context.Background(), time.Now()); err != nil {
		t.Fatal(err)
	}
	if len(submitter.jobs) != 1 || client.credentials != 1 {
		t.Fatal("bound SNMP credential did not reach existing scheduler")
	}
	called := false
	gate := recurring.NewExecutionGate(executorFunc(func(_ context.Context, job scheduler.Job) (scheduler.ExecutionResult, error) {
		req, err := snmp.DecodeSchedulerPayload(job.Payload, 1<<20)
		if err != nil {
			return scheduler.ExecutionResult{}, err
		}
		if req.Credentials.Community == nil || string(req.Credentials.Community.Community) != "fixture-canary" {
			t.Error("incorrect bound material")
		}
		called = true
		return scheduler.ExecutionResult{}, nil
	}))
	gate.Configure(applied, engine)
	gate.ConfigureLeaseAuthority(admission)
	if _, err := gate.Execute(context.Background(), submitter.jobs[0]); err != nil {
		t.Fatal(err)
	}
	if !called || client.cancels != 1 {
		t.Fatal("execution or bounded release missing")
	}
}
func coreOutageError(t *testing.T) error {
	t.Helper()
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(503) }))
	defer server.Close()
	dir := t.TempDir()
	cert := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: server.Certificate().Raw})
	key, err := x509.MarshalPKCS8PrivateKey(server.TLS.Certificates[0].PrivateKey)
	if err != nil {
		t.Fatal(err)
	}
	certPath := filepath.Join(dir, "client.pem")
	keyPath := filepath.Join(dir, "client.key")
	if err := os.WriteFile(certPath, cert, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(keyPath, pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: key}), 0600); err != nil {
		t.Fatal(err)
	}
	client, err := coreclient.New(coreclient.Config{BaseURL: server.URL, CertificateFile: certPath, PrivateKeyFile: keyPath, CAFile: certPath, RequestTimeout: time.Second, MaxResponseBytes: 1 << 20})
	if err != nil {
		t.Fatal(err)
	}
	_, err = client.ClaimPollLease(context.Background(), coreclient.PollLeaseClaim{})
	if !coreclient.IsTransient(err) {
		t.Fatalf("not an actual transport-classified outage: %v", err)
	}
	return err
}
func TestCoreOutageRetainsOnlyExistingUnexpiredLease(t *testing.T) {
	outage := coreOutageError(t)
	c := &fakeLeaseCore{}
	admission, job := leaseFixture(t, c)
	c.renewErr = outage
	c.claimErr = outage
	child, finish, err := admission.AuthorizeExecution(context.Background(), job)
	if err != nil {
		t.Fatal("existing valid Core lease did not survive bounded Core outage")
	}
	deadline, ok := child.Deadline()
	if !ok || deadline.After(job.LeaseExpiresAt) {
		t.Fatal("offline authority extended")
	}
	<-child.Done()
	finish()
	if _, _, err := admission.AuthorizeExecution(context.Background(), job); err == nil {
		t.Fatal("expired offline authority reused")
	}
	if c.claims != 1 {
		t.Fatal("offline issuer minted additional authority")
	}
}

func TestLeasePhaseRetainsExistingCrossLanguageVector(t *testing.T) {
	def := icmpDef()
	def.AssignmentID = "assign-icmp"
	def.TenantID = "018f0e0a-0000-7000-8000-0000000000a1"
	def.EntityID = "018f0e0a-0000-7000-8000-0000000000e1"
	def.MonitorDefinitionID = "icmp-availability"
	def.CadenceMs = 60000
	phase, err := recurring.ComputePhase(def)
	if err != nil || phase.Nanoseconds() != 22615733845 {
		t.Fatalf("phase parity failed: %v %v", phase, err)
	}
}
