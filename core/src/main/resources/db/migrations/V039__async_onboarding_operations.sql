-- CC-ASYNC: PostgreSQL authority references existing V038 receipts; no activation ledger.
CREATE TABLE platform.async_operation (
 tenant_id UUID NOT NULL REFERENCES platform.tenant,
 operation_id UUID NOT NULL,
 kind VARCHAR(48) NOT NULL CHECK(kind='ONBOARDING_BULK_DECIDE'),
 state VARCHAR(16) NOT NULL DEFAULT 'QUEUED' CONSTRAINT async_operation_state_check CHECK(state IN('QUEUED','RUNNING','SUCCEEDED','PARTIAL','FAILED','CANCELLED','TIMED_OUT')),
 requested_by VARCHAR(128) NOT NULL,
 created_by VARCHAR(128) NOT NULL,
 updated_by VARCHAR(128) NOT NULL,
 resource_scope JSONB NOT NULL CHECK(jsonb_typeof(resource_scope)='object' AND octet_length(resource_scope::text)<=32768),
 total_count INT NOT NULL CHECK(total_count BETWEEN 1 AND 200),
 success_count INT NOT NULL DEFAULT 0,
 failed_count INT NOT NULL DEFAULT 0,
 skipped_count INT NOT NULL DEFAULT 0,
 cursor JSONB NULL CHECK(cursor IS NULL OR (jsonb_typeof(cursor)='object' AND octet_length(cursor::text)<=32768)),
 result_ref VARCHAR(512) NOT NULL,
 error_code VARCHAR(48) NULL,
 cancel_requested BOOLEAN NOT NULL DEFAULT false,
 version BIGINT NOT NULL DEFAULT 1 CHECK(version>0),
 correlation_id VARCHAR(128) NOT NULL CHECK(correlation_id ~ '^[A-Za-z0-9._:-]{1,128}$'),
 created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 started_at TIMESTAMPTZ NULL,
 ended_at TIMESTAMPTZ NULL,
 expires_at TIMESTAMPTZ NOT NULL,
 PRIMARY KEY(operation_id),
 UNIQUE(tenant_id,operation_id),
 FOREIGN KEY(tenant_id,operation_id) REFERENCES platform.bulk_onboarding_request(tenant_id,request_id),
 CHECK(success_count>=0 AND failed_count>=0 AND skipped_count>=0 AND success_count+failed_count+skipped_count<=total_count),
 CHECK(expires_at>created_at)
);
CREATE INDEX async_operation_queue ON platform.async_operation(state,updated_at) WHERE state IN('QUEUED','RUNNING');
CREATE INDEX async_operation_tenant_state ON platform.async_operation(tenant_id,state,created_at);
CREATE INDEX async_operation_tenant ON platform.async_operation(tenant_id,kind,created_at DESC);
CREATE UNIQUE INDEX async_operation_active_batch ON platform.async_operation(tenant_id,kind,(resource_scope->>'batch_id')) WHERE state IN('QUEUED','RUNNING') AND resource_scope ? 'batch_id';
