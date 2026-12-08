-- Qualified immutable cost/calibration artifacts. Empty in production; no seeded weights.
CREATE TABLE platform.qualified_workload_model (
 model_version VARCHAR(256) PRIMARY KEY,
 artifact JSONB NOT NULL CHECK(jsonb_typeof(artifact)='object'),
 artifact_sha256 VARCHAR(64) NOT NULL CHECK(artifact_sha256 ~ '^[a-f0-9]{64}$'),
 artifact_bytes BYTEA NOT NULL CHECK(octet_length(artifact_bytes) BETWEEN 1 AND 262144),
 approval_reference VARCHAR(256) NOT NULL,
 valid_until TIMESTAMPTZ NOT NULL,
 synthetic BOOLEAN NOT NULL DEFAULT FALSE,
 imported_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE FUNCTION platform.reject_qualified_workload_model_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Qualified workload model revisions are immutable'; END;
$$;
CREATE TRIGGER qualified_workload_model_immutable BEFORE UPDATE OR DELETE ON platform.qualified_workload_model
FOR EACH ROW EXECUTE FUNCTION platform.reject_qualified_workload_model_change();
ALTER TABLE platform.provisioning_resource_budget
 ADD COLUMN recurring_generation BIGINT NULL,
 ADD COLUMN recurring_checksum VARCHAR(64) NULL,
 ADD COLUMN control_generation BIGINT NULL,
 ADD COLUMN control_checksum VARCHAR(64) NULL,
 ADD COLUMN qualification_sha256 VARCHAR(64) NULL;
-- Pre-existing SENSOR_CAPACITY observations remain historical but cannot pass newly fenced admission.

-- Execution demand may truthfully exceed its qualified capacity; retain overload rather than
-- dropping the observation and leaving a preceding low-load sample admissible. Storage remains bounded.
ALTER TABLE platform.provisioning_resource_budget DROP CONSTRAINT provisioning_resource_budget_used_check;
ALTER TABLE platform.provisioning_resource_budget ADD CONSTRAINT provisioning_resource_budget_used_check
 CHECK(used>=0 AND (kind='SENSOR_CAPACITY' OR used<=capacity));
