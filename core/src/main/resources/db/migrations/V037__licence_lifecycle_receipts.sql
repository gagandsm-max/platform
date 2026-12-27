-- Customer-side lifecycle audit only: no entitlement rights or trust are seeded.
CREATE TABLE platform.licence_import_receipt (
 receipt_id UUID PRIMARY KEY,
 tenant_id UUID NOT NULL REFERENCES platform.tenant,
 artifact_hash VARCHAR(64) NOT NULL CHECK(artifact_hash ~ '^[0-9a-f]{64}$'),
 outcome VARCHAR(16) NOT NULL CHECK(outcome IN('ACCEPTED','REJECTED')),
 code VARCHAR(128) NOT NULL,
 actor_id VARCHAR(256) NOT NULL,
 occurred_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 UNIQUE(tenant_id,artifact_hash,outcome,code)
);
CREATE UNIQUE INDEX licence_state_transition_dedup ON platform.licence_state_history
 (deployment_id,tenant_id,scope_id,artifact_hash,action) WHERE action LIKE 'STATE_%';

-- Coordination receipt only: canonical commercial usage remains licence_usage_reservation.
CREATE TABLE platform.licence_reconciliation_receipt (
 tenant_id UUID NOT NULL REFERENCES platform.tenant,
 idempotency_key VARCHAR(128) NOT NULL,
 request_hash VARCHAR(64) NOT NULL CHECK(request_hash ~ '^[0-9a-f]{64}$'),
 entity_id UUID NOT NULL REFERENCES platform.entity,
 actor_id VARCHAR(256) NOT NULL,
 completed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_id,idempotency_key)
);
