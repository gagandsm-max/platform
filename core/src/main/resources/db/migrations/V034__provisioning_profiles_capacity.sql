-- Immutable monitoring configuration and physical resource reservation authority.
-- No seeded capacity, costs, commercial entitlement or fabricated measurement.
CREATE TABLE platform.monitoring_profile_revision (
    tenant_id UUID NOT NULL REFERENCES platform.tenant(tenant_id),
    profile_id UUID NOT NULL,
    version BIGINT NOT NULL CHECK(version>0),
    definition JSONB NOT NULL CHECK(jsonb_typeof(definition)='object'),
    content_sha256 VARCHAR(64) NOT NULL CHECK(content_sha256 ~ '^[a-f0-9]{64}$'),
    created_by VARCHAR(256) NOT NULL,
    reason VARCHAR(256) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(tenant_id,profile_id,version)
);
-- Canonical explicit profile binding is committed with monitoring activation.
CREATE TABLE platform.monitoring_profile_assignment (
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    profile_id UUID NOT NULL,
    profile_version_no BIGINT NOT NULL,
    assignment_mode VARCHAR(24) NOT NULL CHECK(assignment_mode='EXPLICIT_PROFILE'),
    assigned_by VARCHAR(256) NOT NULL,
    effective_from TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(tenant_id,entity_id),
    FOREIGN KEY(tenant_id,entity_id) REFERENCES platform.entity(tenant_id,entity_id),
    FOREIGN KEY(tenant_id,profile_id,profile_version_no) REFERENCES platform.monitoring_profile_revision(tenant_id,profile_id,version)
);
-- resource_key identifies a physical allocation once, including shared Core volumes across tenants.
-- Owner tenant is NULL only for actual Core storage; Sensor budgets are tenant + Sensor scoped.
CREATE TABLE platform.provisioning_resource_budget (
    resource_key VARCHAR(512) PRIMARY KEY,
    tenant_id UUID NULL REFERENCES platform.tenant(tenant_id),
    sensor_id VARCHAR(128) NULL,
    resource_id VARCHAR(256) NOT NULL,
    kind VARCHAR(24) NOT NULL CHECK(kind IN('CORE_STORAGE','SENSOR_STORAGE','SENSOR_CAPACITY')),
    capacity NUMERIC(38,9) NOT NULL CHECK(capacity>0),
    used NUMERIC(38,9) NOT NULL CHECK(used>=0 AND used<=capacity),
    model_version VARCHAR(256) NOT NULL,
    source_reference VARCHAR(256) NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ NOT NULL CHECK(valid_until>observed_at),
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK(resource_key=kind||':'||CASE WHEN kind='CORE_STORAGE' THEN 'CORE' ELSE tenant_id::text||':'||sensor_id END||':'||resource_id),
    CHECK((kind='CORE_STORAGE' AND tenant_id IS NULL AND sensor_id IS NULL)
       OR (kind<>'CORE_STORAGE' AND tenant_id IS NOT NULL AND sensor_id IS NOT NULL)),
    FOREIGN KEY(tenant_id,sensor_id) REFERENCES platform.sensor(tenant_id,sensor_id)
);
CREATE TABLE platform.provisioning_capacity_reservation (
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    sensor_id VARCHAR(128) NOT NULL,
    profile_id UUID NOT NULL,
    profile_version BIGINT NOT NULL,
    profile_sha256 VARCHAR(64) NOT NULL,
    resource_key VARCHAR(512) NOT NULL REFERENCES platform.provisioning_resource_budget(resource_key),
    demand NUMERIC(38,9) NOT NULL CHECK(demand>=0),
    uncertainty NUMERIC(12,6) NOT NULL CHECK(uncertainty>=1.20),
    state VARCHAR(16) NOT NULL CHECK(state IN('RESERVED','ACTIVE','RELEASED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(tenant_id,entity_id,resource_key),
    FOREIGN KEY(tenant_id,entity_id) REFERENCES platform.entity(tenant_id,entity_id),
    FOREIGN KEY(tenant_id,sensor_id) REFERENCES platform.sensor(tenant_id,sensor_id),
    FOREIGN KEY(tenant_id,profile_id,profile_version) REFERENCES platform.monitoring_profile_revision(tenant_id,profile_id,version)
);
CREATE INDEX provisioning_capacity_active_resource ON platform.provisioning_capacity_reservation(resource_key,state);
CREATE TABLE platform.provisioning_capacity_audit (
    audit_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES platform.tenant(tenant_id),
    entity_id UUID NOT NULL,
    action VARCHAR(16) NOT NULL CHECK(action IN('RESERVE','ACTIVATE','RELEASE')),
    actor_id VARCHAR(256) NOT NULL,
    reason VARCHAR(256) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE platform.provisioning_sensor_envelope (
    tenant_id UUID NOT NULL,
    sensor_id VARCHAR(128) NOT NULL,
    model_version VARCHAR(256) NOT NULL,
    capacity NUMERIC(38,9) NOT NULL CHECK(capacity>0),
    certification_reference VARCHAR(256) NOT NULL,
    valid_until TIMESTAMPTZ NOT NULL,
    PRIMARY KEY(tenant_id,sensor_id,model_version),
    FOREIGN KEY(tenant_id,sensor_id) REFERENCES platform.sensor(tenant_id,sensor_id)
);
-- Runtime services can append new revisions but cannot rewrite accepted profile identities.
CREATE FUNCTION platform.reject_monitoring_profile_revision_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Monitoring profile revisions are immutable'; END;
$$;
CREATE TRIGGER monitoring_profile_revision_immutable BEFORE UPDATE OR DELETE ON platform.monitoring_profile_revision
FOR EACH ROW EXECUTE FUNCTION platform.reject_monitoring_profile_revision_change();
