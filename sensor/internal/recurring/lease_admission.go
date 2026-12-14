package recurring

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"log/slog"
	"platform/sensor/internal/coreclient"
	"platform/sensor/internal/protocol/snmp"
	"platform/sensor/internal/scheduler"
	"sync"
	"time"
)

// LeaseClient is the existing mTLS control transport. No offline issuer exists.
type LeaseClient interface {
	ClaimPollLease(context.Context, coreclient.PollLeaseClaim) (coreclient.PollLease, error)
	RenewPollLease(context.Context, string, coreclient.PollLeaseProof) (coreclient.PollLease, error)
	CancelPollLease(context.Context, string, coreclient.PollLeaseProof) error
	ResolvePollLeaseCredential(context.Context, coreclient.PollLease) (coreclient.PollLeaseCredential, error)
}
type ExecutionAdmission interface {
	Admit(context.Context, DueWork, AppliedState, func(CredentialResolver) (scheduler.Job, error)) (scheduler.Job, error)
	Refuse(context.Context, scheduler.Job)
}
type leasePermit struct {
	running  bool
	lease    coreclient.PollLease
	deadline time.Time
	job      scheduler.Job
}
type CoreLeaseAdmission struct {
	client            LeaseClient
	sensorID, ownerID string
	mu                sync.Mutex
	permits           map[scheduler.JobID]leasePermit
}

func NewCoreLeaseAdmission(client LeaseClient, sensorID string) (*CoreLeaseAdmission, error) {
	if client == nil || sensorID == "" {
		return nil, errors.New("SENSOR_POLL_LEASE_CONFIG_INVALID")
	}
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return nil, errors.New("SENSOR_POLL_LEASE_OWNER_UNAVAILABLE")
	}
	b[6] = (b[6] & 15) | 64
	b[8] = (b[8] & 63) | 128
	owner := fmt.Sprintf("%x-%x-%x-%x-%x", b[:4], b[4:6], b[6:8], b[8:10], b[10:])
	return &CoreLeaseAdmission{client: client, sensorID: sensorID, ownerID: owner, permits: make(map[scheduler.JobID]leasePermit)}, nil
}
func (a *CoreLeaseAdmission) Admit(ctx context.Context, work DueWork, applied AppliedState, build func(CredentialResolver) (scheduler.Job, error)) (scheduler.Job, error) {
	denied := func() (scheduler.Job, error) {
		return scheduler.Job{}, errors.New("SENSOR_POLL_EXECUTION_ADMISSION_REFUSED")
	}
	if !applied.CoreAuthorityEstablished || applied.Generation < 1 || applied.Checksum == "" || ValidateDefinition(work.Definition) != nil {
		return denied()
	}
	start := time.Now()
	lease, err := a.client.ClaimPollLease(ctx, coreclient.PollLeaseClaim{AssignmentID: work.Definition.AssignmentID, AssignmentGeneration: applied.Generation, PlanChecksum: applied.Checksum, OwnerID: a.ownerID, SlotDue: work.CurrentDue})
	if err != nil {
		return denied()
	}
	deadline := start.Add(lease.ExpiresAt.Sub(lease.ServerNow)) // Subtract full request RTT; independent of Sensor wall-clock offset.
	def := work.Definition
	target := ""
	if def.SNMP != nil {
		target = def.SNMP.Target
	}
	if def.ICMP != nil {
		target = def.ICMP.Target
	}
	valid := lease.OwnerID == a.ownerID && lease.SensorID == a.sensorID && lease.AssignmentID == def.AssignmentID && lease.TenantID == def.TenantID && lease.EntityID == def.EntityID && lease.Protocol == def.Protocol && lease.Target == target && lease.AssignmentGeneration == applied.Generation && lease.PlanChecksum == applied.Checksum && lease.SlotDue.Equal(work.CurrentDue.Truncate(time.Microsecond)) && lease.Status == "ACTIVE" && lease.Token != "" && deadline.After(time.Now())
	if !valid {
		a.release(ctx, lease)
		return denied()
	}
	var resolver CredentialResolver
	if def.Protocol == ProtocolSNMP {
		material, err := a.client.ResolvePollLeaseCredential(ctx, lease)
		if err != nil || material.LeaseID != lease.LeaseID || material.GrantID != lease.GrantID || material.OwnerID != a.ownerID || material.AssignmentGeneration != applied.Generation || material.PlanChecksum != applied.Checksum || material.Target != target || material.ExpiresAt.After(lease.ExpiresAt) || material.Material.Version != def.SNMP.Version {
			a.release(ctx, lease)
			return denied()
		}
		credentialDeadline := start.Add(material.ExpiresAt.Sub(lease.ServerNow))
		if credentialDeadline.Before(deadline) {
			deadline = credentialDeadline
		}
		creds, err := leaseCredentials(material.Material)
		if err != nil {
			a.release(ctx, lease)
			return denied()
		}
		resolver = leaseCredentialResolver{def.TenantID, def.CredentialProfileRef, creds}
	}
	job, err := build(resolver)
	if err != nil || !deadline.After(time.Now()) {
		a.release(ctx, lease)
		return denied()
	}
	job.LeaseExpiresAt = deadline
	job.JobID = scheduler.JobID("poll-lease:" + lease.LeaseID)
	a.mu.Lock()
	for id, p := range a.permits {
		if !p.deadline.After(time.Now()) {
			delete(a.permits, id)
		}
	}
	permitJob := job
	permitJob.Payload = append([]byte(nil), job.Payload...)
	a.permits[job.JobID] = leasePermit{lease: lease, deadline: deadline, job: permitJob}
	a.mu.Unlock()
	return job, nil
}
func (a *CoreLeaseAdmission) Refuse(ctx context.Context, job scheduler.Job) {
	a.mu.Lock()
	p, ok := a.permits[job.JobID]
	delete(a.permits, job.JobID)
	a.mu.Unlock()
	if ok {
		a.release(ctx, p.lease)
	}
}

func (a *CoreLeaseAdmission) release(ctx context.Context, lease coreclient.PollLease) {
	if err := a.client.CancelPollLease(ctx, lease.LeaseID, coreclient.PollLeaseProof{OwnerID: a.ownerID, Token: lease.Token}); err != nil {
		slog.Default().Warn("Poll execution relinquishment remains unconfirmed", "error_code", "SENSOR_POLL_LEASE_RELEASE_UNCONFIRMED", "lease_id", lease.LeaseID)
	}
}

// AuthorizeExecution binds the actual scheduler job to the acquired process permit.
// Core outage can use only this already-issued, still-unexpired permit; never mint/extend locally.
func (a *CoreLeaseAdmission) AuthorizeExecution(ctx context.Context, job scheduler.Job) (context.Context, func(), error) {
	a.mu.Lock()
	p, ok := a.permits[job.JobID]
	if ok && p.running {
		a.mu.Unlock()
		return nil, nil, errors.New("SENSOR_POLL_LEASE_ALREADY_EXECUTING")
	}
	if !ok || !p.deadline.After(time.Now()) || p.job.AssignmentKey != job.AssignmentKey || p.job.AssignmentVersion != job.AssignmentVersion || p.job.TenantID != job.TenantID || p.job.EntityID != job.EntityID || p.job.Class != job.Class || p.job.Kind != job.Kind || p.job.Timeout != job.Timeout || !bytes.Equal(p.job.Payload, job.Payload) {
		a.mu.Unlock()
		return nil, nil, errors.New("SENSOR_POLL_LEASE_UNAVAILABLE")
	}
	p.running = true
	a.permits[job.JobID] = p
	a.mu.Unlock()
	// Revalidate online revocation/generation immediately before work. A transport
	// outage may retain the original deadline; definitive denial never does.
	renewed, err := a.client.RenewPollLease(ctx, p.lease.LeaseID, coreclient.PollLeaseProof{OwnerID: a.ownerID, Token: p.lease.Token})
	if err != nil && !coreclient.IsTransient(err) {
		a.Refuse(ctx, job)
		return nil, nil, errors.New("SENSOR_POLL_LEASE_REVOKED")
	}
	if err == nil && (renewed.LeaseID != p.lease.LeaseID || renewed.GrantID != p.lease.GrantID || renewed.OwnerID != p.lease.OwnerID || renewed.Token != p.lease.Token || renewed.Fence != p.lease.Fence || renewed.SensorID != p.lease.SensorID || renewed.TenantID != p.lease.TenantID || renewed.EntityID != p.lease.EntityID || renewed.AssignmentID != p.lease.AssignmentID || renewed.Protocol != p.lease.Protocol || renewed.Target != p.lease.Target || renewed.Status != "ACTIVE" || !renewed.SlotDue.Equal(p.lease.SlotDue) || renewed.AssignmentGeneration != p.lease.AssignmentGeneration || renewed.PlanChecksum != p.lease.PlanChecksum || renewed.ExpiresAt.Before(p.lease.ExpiresAt)) {
		a.Refuse(ctx, job)
		return nil, nil, errors.New("SENSOR_POLL_LEASE_RENEWAL_MISMATCH")
	}
	// The scheduler's original deadline remains an upper bound even after renewal.
	if !p.deadline.After(time.Now()) {
		a.Refuse(ctx, job)
		return nil, nil, errors.New("SENSOR_POLL_LEASE_EXPIRED")
	}
	child, cancel := context.WithDeadline(ctx, p.deadline)
	return child, func() {
		cancel()
		release, done := context.WithTimeout(context.Background(), 2*time.Second)
		defer done()
		a.Refuse(release, job)
	}, nil
}

type leaseCredentialResolver struct {
	tenant, profile string
	credentials     snmp.Credentials
}

func (r leaseCredentialResolver) Resolve(tenant, profile string) (snmp.Credentials, error) {
	if tenant != r.tenant || profile != r.profile {
		return snmp.Credentials{}, errors.New("SENSOR_POLL_CREDENTIAL_SCOPE_MISMATCH")
	}
	return r.credentials, nil
}
func leaseCredentials(m coreclient.SNMPCredentialMaterial) (snmp.Credentials, error) {
	fail := func() (snmp.Credentials, error) {
		return snmp.Credentials{}, errors.New("SENSOR_POLL_CREDENTIAL_REFUSED")
	}
	if m.Version == "1" || m.Version == "2c" {
		if !m.LegacyAcknowledged || m.Community == "" {
			return fail()
		}
		return snmp.Credentials{Community: &snmp.CommunityCredentials{Community: snmp.Secret(m.Community)}}, nil
	}
	if m.Version != "3" || !m.LegacyAcknowledged && (m.SecurityLevel != "AUTH_PRIV" || m.AuthProtocol == "MD5" || m.AuthProtocol == "SHA1" || m.PrivacyProtocol == "DES") {
		return fail()
	}
	auth := snmp.AuthProtocol(m.AuthProtocol)
	if auth == "" {
		auth = snmp.AuthNone
	}
	privacy := snmp.PrivacyProtocol(m.PrivacyProtocol)
	if privacy == "" {
		privacy = snmp.PrivacyNone
	}
	return snmp.Credentials{V3: &snmp.V3Credentials{Username: m.Username, SecurityLevel: snmp.SecurityLevel(m.SecurityLevel), AuthProtocol: auth, AuthSecret: snmp.Secret(m.AuthSecret), PrivacyProtocol: privacy, PrivacySecret: snmp.Secret(m.PrivacySecret), ContextName: m.ContextName}}, nil
}
