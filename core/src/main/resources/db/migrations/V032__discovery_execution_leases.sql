-- Existing discovery assignment is the authority; no second scheduler or lock.
-- Pre-migration RUNNING requests carry no lease and must be reclaimed with a new generation.
ALTER TABLE platform.discovery_request ADD COLUMN lease_expires_at TIMESTAMPTZ;
ALTER TABLE platform.discovery_request ADD COLUMN result_sha256 CHAR(64);
CREATE INDEX idx_discovery_expired_lease ON platform.discovery_request(assigned_sensor_id,lease_expires_at) WHERE status='RUNNING';

-- Audited retryable onboarding preflight; input contains references only, never reusable secrets.
CREATE TABLE platform.provisioning_request (
 request_id UUID PRIMARY KEY,
 tenant_id UUID NOT NULL,
 candidate_id UUID NOT NULL,
 entity_id UUID NOT NULL,
 source VARCHAR(16) NOT NULL CHECK(source='ONBOARDING'),
 state VARCHAR(16) NOT NULL CHECK(state IN ('PREFLIGHT','ACTIVE')),
 input JSONB NOT NULL,
 blockers JSONB NOT NULL CHECK(jsonb_typeof(blockers)='array'),
 assignment_mode VARCHAR(24) NOT NULL CHECK(assignment_mode='EXPLICIT_PROFILE'),
 before_revision BIGINT NOT NULL,
 after_revision BIGINT NOT NULL,
 idempotency_key VARCHAR(128) NOT NULL,
 request_sha256 CHAR(64) NOT NULL,
 actor_id VARCHAR(256) NOT NULL,
 reason VARCHAR(1000) NOT NULL CHECK(length(trim(reason))>0),
 authority_evidence JSONB NOT NULL,
 created_at TIMESTAMPTZ NOT NULL,
 UNIQUE(tenant_id,idempotency_key),
 FOREIGN KEY(tenant_id,candidate_id) REFERENCES platform.onboarding_candidate(tenant_id,candidate_id),
 FOREIGN KEY(tenant_id,entity_id) REFERENCES platform.entity(tenant_id,entity_id)
);
CREATE INDEX idx_provisioning_candidate ON platform.provisioning_request(tenant_id,candidate_id,created_at);

CREATE TABLE platform.discovery_execution_claim (
 tenant_id UUID NOT NULL,
 request_id UUID NOT NULL,
 assignment_version BIGINT NOT NULL CHECK(assignment_version BETWEEN 1 AND 9007199254740991),
 sensor_id VARCHAR(128) NOT NULL,
 scope_json JSONB NOT NULL,
 claimed_at TIMESTAMPTZ NOT NULL,
 initial_lease_expires_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY(tenant_id,request_id,assignment_version),
 UNIQUE(tenant_id,request_id,assignment_version,sensor_id),
 FOREIGN KEY(tenant_id,request_id) REFERENCES platform.discovery_request(tenant_id,request_id)
);
CREATE TABLE platform.discovery_result_receipt (
 receipt_id UUID PRIMARY KEY,
 tenant_id UUID NOT NULL,
 request_id UUID NOT NULL,
 assignment_version BIGINT NOT NULL,
 sensor_id VARCHAR(128) NOT NULL,
 result_sha256 CHAR(64) NOT NULL,
 disposition VARCHAR(32) NOT NULL CHECK(disposition IN ('ACCEPTED','STALE_EVIDENCE_RECORDED')),
 evidence_json JSONB NOT NULL,
 received_at TIMESTAMPTZ NOT NULL,
 UNIQUE(tenant_id,request_id,assignment_version),
 FOREIGN KEY(tenant_id,request_id,assignment_version,sensor_id)
  REFERENCES platform.discovery_execution_claim(tenant_id,request_id,assignment_version,sensor_id)
);
