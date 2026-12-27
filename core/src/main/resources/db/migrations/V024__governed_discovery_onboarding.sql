-- Additive governed review; legacy entity/discovery state writers and CHECKs remain unchanged.
-- Approval enters PROVISIONING here and DISCOVERED in inventory. No ACTIVE cutover is performed.
CREATE TABLE platform.onboarding_candidate (
    candidate_id UUID NOT NULL PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES platform.tenant(tenant_id),
    source_type VARCHAR(32) NOT NULL CHECK (source_type = 'NETWORK_DISCOVERY'),
    source_ref VARCHAR(1024) NOT NULL,
    dedupe_key VARCHAR(256) NOT NULL,
    discovery_candidate_id UUID NOT NULL,
    target_address VARCHAR(255) NOT NULL,
    entity_id UUID NULL,
    lifecycle_state VARCHAR(32) NOT NULL CHECK (lifecycle_state IN
        ('PENDING_APPROVAL','PROVISIONING','ACTIVE','UNMANAGED','REJECTED','EXCLUDED')),
    identity_conflict_state VARCHAR(24) NOT NULL CHECK (identity_conflict_state IN ('NONE','REVIEW_REQUIRED','SECURITY_HOLD')),
    discovered_name VARCHAR(255) NULL,
    proposed_display_name VARCHAR(255) NULL,
    proposed_site_id UUID NULL,
    revision BIGINT NOT NULL DEFAULT 1 CHECK (revision > 0),
    first_seen_at TIMESTAMPTZ NOT NULL,
    last_seen_at TIMESTAMPTZ NOT NULL,
    UNIQUE (tenant_id, candidate_id),
    UNIQUE (tenant_id, dedupe_key),
    FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.entity(tenant_id, entity_id),
    FOREIGN KEY (tenant_id, proposed_site_id) REFERENCES platform.site(tenant_id, site_id)
);
CREATE INDEX idx_onboarding_tenant_state ON platform.onboarding_candidate(tenant_id,lifecycle_state,last_seen_at,candidate_id);
CREATE TABLE platform.onboarding_decision (
    decision_id UUID NOT NULL PRIMARY KEY,
    tenant_id UUID NOT NULL,
    candidate_id UUID NOT NULL,
    decision VARCHAR(12) NOT NULL CHECK (decision IN ('APPROVE','UNMANAGED','REJECT','EXCLUDE','REOPEN')),
    actor_id VARCHAR(256) NOT NULL,
    reason VARCHAR(1000) NOT NULL CHECK (length(trim(reason)) > 0),
    before_revision BIGINT NOT NULL,
    after_revision BIGINT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    resulting_state VARCHAR(32) NOT NULL,
    entity_id UUID NULL,
    source_ref VARCHAR(1024) NOT NULL,
    decided_at TIMESTAMPTZ NOT NULL,
    UNIQUE (tenant_id,idempotency_key),
    UNIQUE (candidate_id,before_revision,decision),
    FOREIGN KEY (tenant_id,candidate_id) REFERENCES platform.onboarding_candidate(tenant_id,candidate_id)
);
-- SHA-256 source identity uses PostgreSQL's built-in sha256(bytea), no extension/dependency.
WITH source AS (
    SELECT d.*, CASE
        WHEN jsonb_typeof(attributes_json->'serial_number')='string' AND nullif(trim(attributes_json->>'serial_number'),'') IS NOT NULL AND length(attributes_json->>'serial_number') <= 256 AND (attributes_json->>'serial_number') !~ '[[:cntrl:]]' THEN 'identity:serial_number:'||trim(attributes_json->>'serial_number')
        WHEN jsonb_typeof(attributes_json->'serialNumber')='string' AND nullif(trim(attributes_json->>'serialNumber'),'') IS NOT NULL AND length(attributes_json->>'serialNumber') <= 256 AND (attributes_json->>'serialNumber') !~ '[[:cntrl:]]' THEN 'identity:serial_number:'||trim(attributes_json->>'serialNumber')
        WHEN jsonb_typeof(attributes_json->'chassis_id')='string' AND nullif(trim(attributes_json->>'chassis_id'),'') IS NOT NULL AND length(attributes_json->>'chassis_id') <= 256 AND (attributes_json->>'chassis_id') !~ '[[:cntrl:]]' THEN 'identity:chassis_id:'||trim(attributes_json->>'chassis_id')
        WHEN jsonb_typeof(attributes_json->'chassisId')='string' AND nullif(trim(attributes_json->>'chassisId'),'') IS NOT NULL AND length(attributes_json->>'chassisId') <= 256 AND (attributes_json->>'chassisId') !~ '[[:cntrl:]]' THEN 'identity:chassis_id:'||trim(attributes_json->>'chassisId')
        ELSE 'site:'||coalesce(site_id::text,'none')||'|address:'||lower(trim(target_address)) END AS canonical_source_ref
    FROM platform.discovery_candidate d
), ranked AS (
    SELECT source.*, bool_or(conflict_detected) OVER (PARTITION BY tenant_id,canonical_source_ref) AS any_identity_conflict,
        min(first_seen_at) OVER (PARTITION BY tenant_id,canonical_source_ref) AS identity_first_seen,
        max(last_seen_at) OVER (PARTITION BY tenant_id,canonical_source_ref) AS identity_last_seen,
        row_number() OVER (PARTITION BY tenant_id,canonical_source_ref ORDER BY
        CASE review_status WHEN 'EXCLUDED_PERMANENTLY' THEN 0 WHEN 'APPROVED_FOR_PROVISIONING' THEN 1 ELSE 2 END,
        last_seen_at DESC, candidate_id) AS identity_rank FROM source
)
INSERT INTO platform.onboarding_candidate(candidate_id,tenant_id,source_type,source_ref,dedupe_key,
    discovery_candidate_id,target_address,lifecycle_state,identity_conflict_state,discovered_name,
    proposed_site_id,revision,first_seen_at,last_seen_at)
SELECT candidate_id,tenant_id,'NETWORK_DISCOVERY',canonical_source_ref,
    encode(sha256(convert_to('v1|NETWORK_DISCOVERY|'||canonical_source_ref,'UTF8')),'hex'),
    candidate_id,target_address, CASE review_status WHEN 'APPROVED_FOR_PROVISIONING' THEN 'PROVISIONING'
        WHEN 'LEFT_UNMANAGED' THEN 'UNMANAGED' WHEN 'IGNORED' THEN 'REJECTED'
        WHEN 'EXCLUDED_PERMANENTLY' THEN 'EXCLUDED' ELSE 'PENDING_APPROVAL' END,
    CASE WHEN any_identity_conflict THEN 'REVIEW_REQUIRED' ELSE 'NONE' END,
    discovered_name,site_id,1,identity_first_seen,identity_last_seen FROM ranked WHERE identity_rank=1;
