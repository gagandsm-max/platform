-- BUILD-096: customer Core authority only. No issuer commercial allocation ledger or seeded rights.
CREATE TABLE platform.licence_deployment (
 deployment_id UUID PRIMARY KEY, epoch BIGINT NOT NULL CHECK(epoch>=0),
 proof_key_sha256 VARCHAR(64) NOT NULL CHECK(proof_key_sha256 ~ '^[0-9a-f]{64}$'),
 product_version VARCHAR(64) NOT NULL, wire_profile VARCHAR(128) NOT NULL,
 trust_revision BIGINT NOT NULL CHECK(trust_revision>0),
 clock_verified_until TIMESTAMPTZ NOT NULL, authority_evidence VARCHAR(256) NOT NULL,
 active BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX licence_one_active_deployment ON platform.licence_deployment((active)) WHERE active;
CREATE TABLE platform.licence_trust_key (
 deployment_id UUID NOT NULL REFERENCES platform.licence_deployment, kid VARCHAR(128) NOT NULL,
 issuer_id VARCHAR(128) NOT NULL, purpose VARCHAR(64) NOT NULL,
 spki BYTEA NOT NULL, trust_revision BIGINT NOT NULL, synthetic BOOLEAN NOT NULL DEFAULT FALSE,
 valid_from TIMESTAMPTZ NOT NULL, valid_until TIMESTAMPTZ NOT NULL,
 revoked BOOLEAN NOT NULL DEFAULT FALSE, qualification_reference VARCHAR(256) NOT NULL,
 PRIMARY KEY(deployment_id,kid), CHECK(valid_until>valid_from)
);
-- Approved catalogue is explicit technical/commercial conversion authority, never inferred from labels.
CREATE TABLE platform.licence_catalogue (
 module_id VARCHAR(64) NOT NULL, meter_key VARCHAR(64) NOT NULL,
 unit VARCHAR(5) NOT NULL CHECK(unit IN('COUNT','BYTE')),
 accounting_basis VARCHAR(32) NOT NULL CHECK(accounting_basis IN('CANONICAL_ENTITY_COUNT','CANONICAL_ACCEPTED_BYTES')),
 revision BIGINT NOT NULL CHECK(revision>0), active BOOLEAN NOT NULL DEFAULT FALSE,
 approval_reference VARCHAR(256) NOT NULL, PRIMARY KEY(module_id,meter_key)
);
CREATE TABLE platform.licence_entitlement (
 licence_id UUID PRIMARY KEY, deployment_id UUID NOT NULL REFERENCES platform.licence_deployment,
 scope_id UUID NOT NULL UNIQUE, scope_type VARCHAR(10) NOT NULL CHECK(scope_type IN('DEPLOYMENT','TENANT')),
 tenant_id UUID REFERENCES platform.tenant, lineage_id UUID NOT NULL,
 accepted_revision BIGINT NOT NULL CHECK(accepted_revision>0),
 artifact_hash VARCHAR(64) NOT NULL CHECK(artifact_hash ~ '^[0-9a-f]{64}$'),
 compact_jws TEXT NOT NULL CHECK(length(compact_jws)<=262144),
 signature_state VARCHAR(10) NOT NULL CHECK(signature_state='VALID'),
 issued_at TIMESTAMPTZ NOT NULL, valid_from TIMESTAMPTZ NOT NULL, expires_at TIMESTAMPTZ,
 entitlements JSONB NOT NULL, trust_revision BIGINT NOT NULL,
 CHECK((scope_type='DEPLOYMENT' AND tenant_id IS NULL) OR (scope_type='TENANT' AND tenant_id IS NOT NULL))
);
CREATE UNIQUE INDEX licence_deployment_scope ON platform.licence_entitlement(deployment_id) WHERE scope_type='DEPLOYMENT';
CREATE UNIQUE INDEX licence_tenant_scope ON platform.licence_entitlement(deployment_id,tenant_id) WHERE scope_type='TENANT';
-- Canonical entity is the counting identity: attached ICMP/Agent+agentless cannot double count.
CREATE TABLE platform.licence_usage_reservation (
 reservation_id UUID PRIMARY KEY, deployment_id UUID NOT NULL REFERENCES platform.licence_deployment,
 tenant_id UUID NOT NULL, entity_id UUID NOT NULL,
 module_id VARCHAR(64) NOT NULL, meter_key VARCHAR(64) NOT NULL,
 deployment_hash VARCHAR(64) NOT NULL, tenant_hash VARCHAR(64) NOT NULL,
 state VARCHAR(12) NOT NULL CHECK(state IN('RESERVED','ACTIVE','RELEASED')),
 idempotency_key VARCHAR(128) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 actor_id VARCHAR(256) NOT NULL, updated_at TIMESTAMPTZ NOT NULL,
 UNIQUE(tenant_id,idempotency_key),
 FOREIGN KEY(tenant_id,entity_id) REFERENCES platform.entity(tenant_id,entity_id),
 FOREIGN KEY(module_id,meter_key) REFERENCES platform.licence_catalogue(module_id,meter_key)
);
CREATE UNIQUE INDEX licence_canonical_usage ON platform.licence_usage_reservation(deployment_id,tenant_id,entity_id,meter_key) WHERE state IN('RESERVED','ACTIVE');
CREATE INDEX licence_meter_usage ON platform.licence_usage_reservation(deployment_id,meter_key,state,tenant_id);
CREATE TABLE platform.licence_state_history (
 event_id UUID PRIMARY KEY, deployment_id UUID NOT NULL, tenant_id UUID,
 scope_id UUID, entity_id UUID, action VARCHAR(32) NOT NULL,
 artifact_hash VARCHAR(64), actor_id VARCHAR(256) NOT NULL, occurred_at TIMESTAMPTZ NOT NULL,
 evidence JSONB NOT NULL
);

-- No arbitrary COUNT right is interpreted as a monitored entity: the approved conversion is explicit.
CREATE TABLE platform.licence_profile_binding (
 tenant_id UUID NOT NULL REFERENCES platform.tenant, profile_id UUID NOT NULL,
 profile_version BIGINT NOT NULL CHECK(profile_version>0),
 module_id VARCHAR(64) NOT NULL, meter_key VARCHAR(64) NOT NULL,
 approval_reference VARCHAR(256) NOT NULL CHECK(length(trim(approval_reference))>0),
 PRIMARY KEY(tenant_id,profile_id,profile_version),
 FOREIGN KEY(module_id,meter_key) REFERENCES platform.licence_catalogue(module_id,meter_key)
);
CREATE TABLE platform.licence_artifact (
 artifact_hash VARCHAR(64) PRIMARY KEY CHECK(artifact_hash ~ '^[0-9a-f]{64}$'),
 scope_id UUID NOT NULL, grant_revision BIGINT NOT NULL, compact_jws TEXT NOT NULL,
 imported_by VARCHAR(256) NOT NULL, imported_at TIMESTAMPTZ NOT NULL,
 UNIQUE(scope_id,grant_revision)
);
