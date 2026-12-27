-- Durable bulk coordination only; existing candidate/provisioning services retain all authority.
CREATE TABLE platform.bulk_onboarding_request (
 tenant_id UUID NOT NULL REFERENCES platform.tenant(tenant_id),
 request_id UUID NOT NULL,
 idempotency_key VARCHAR(128) NOT NULL,
 request_sha256 VARCHAR(64) NOT NULL CHECK(request_sha256 ~ '^[a-f0-9]{64}$'),
 input JSONB NOT NULL CHECK(jsonb_typeof(input)='object' AND octet_length(input::text)<=524288),
 requested_by VARCHAR(256) NOT NULL,
 reason VARCHAR(1000) NOT NULL,
 revision BIGINT NOT NULL DEFAULT 1 CHECK(revision>0),
 state VARCHAR(16) NOT NULL CHECK(state IN('PENDING','RUNNING','SUCCEEDED','PARTIAL','FAILED','CANCELLED')),
 item_count INT NOT NULL CHECK(item_count BETWEEN 1 AND 200),
 cancel_reason VARCHAR(1000) NULL,
 created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_id,request_id), UNIQUE(tenant_id,idempotency_key)
);
CREATE TABLE platform.bulk_onboarding_item (
 tenant_id UUID NOT NULL,
 request_id UUID NOT NULL,
 item_index INT NOT NULL CHECK(item_index BETWEEN 0 AND 199),
 candidate_id UUID NOT NULL,
 operation VARCHAR(8) NOT NULL CHECK(operation IN('DECIDE','ACTIVATE')),
 input JSONB NOT NULL CHECK(jsonb_typeof(input)='object'),
 state VARCHAR(24) NOT NULL CHECK(state IN('PENDING','APPLIED','FAILED','CONFLICT','SKIPPED','CANCELLED_NOT_STARTED')),
 error_code VARCHAR(128) NULL,
 result JSONB NULL,
 executed_by VARCHAR(256) NULL,
 finished_at TIMESTAMPTZ NULL,
 PRIMARY KEY(tenant_id,request_id,item_index),
 FOREIGN KEY(tenant_id,request_id) REFERENCES platform.bulk_onboarding_request(tenant_id,request_id),
 CHECK((state='PENDING' AND result IS NULL AND error_code IS NULL AND executed_by IS NULL AND finished_at IS NULL)
    OR(state='APPLIED' AND result IS NOT NULL AND error_code IS NULL AND executed_by IS NOT NULL AND finished_at IS NOT NULL)
    OR(state='SKIPPED' AND result IS NOT NULL AND error_code IS NOT NULL AND executed_by IS NOT NULL AND finished_at IS NOT NULL)
    OR(state IN('FAILED','CONFLICT','CANCELLED_NOT_STARTED') AND result IS NULL AND error_code IS NOT NULL AND executed_by IS NOT NULL AND finished_at IS NOT NULL))
);
CREATE INDEX bulk_onboarding_item_pending ON platform.bulk_onboarding_item(tenant_id,request_id,state,item_index);
CREATE TABLE platform.bulk_onboarding_control (
 tenant_id UUID NOT NULL,
 request_id UUID NOT NULL,
 idempotency_key VARCHAR(128) NOT NULL,
 request_sha256 VARCHAR(64) NOT NULL CHECK(request_sha256 ~ '^[a-f0-9]{64}$'),
 action VARCHAR(8) NOT NULL CHECK(action IN('CONTINUE','CANCEL')),
 expected_revision BIGINT NOT NULL CHECK(expected_revision>0),
 actor_id VARCHAR(256) NOT NULL,
 reason VARCHAR(1000) NOT NULL,
 created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_id,idempotency_key),
 FOREIGN KEY(tenant_id,request_id) REFERENCES platform.bulk_onboarding_request(tenant_id,request_id)
);
