-- Explicit Core-issued grant -> execution incarnation / recurring plan binding.
-- Existing V015/V018 rows are preserved; there is no seed, backfill, issuance or TTL default.
ALTER TABLE platform.sensor_poll_grant
    ADD CONSTRAINT uq_spg_binding_scope UNIQUE (tenant_id, sensor_id, grant_id);
ALTER TABLE platform.sensor_execution_incarnation
    ADD CONSTRAINT uq_sei_binding_scope UNIQUE (tenant_id, sensor_id, incarnation_id, incarnation_generation);

CREATE TABLE platform.sensor_poll_grant_execution_binding (
    grant_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    sensor_id VARCHAR(128) NOT NULL,
    incarnation_id UUID NOT NULL,
    incarnation_generation BIGINT NOT NULL CHECK (incarnation_generation BETWEEN 1 AND 9007199254740991),
    assignment_id VARCHAR(128) NOT NULL CHECK (length(trim(assignment_id)) > 0),
    assignment_generation BIGINT NOT NULL CHECK (assignment_generation BETWEEN 1 AND 9007199254740991),
    plan_checksum CHAR(64) NOT NULL CHECK (plan_checksum ~ '^[a-f0-9]{64}$'),
    CONSTRAINT fk_spgeb_grant_scope FOREIGN KEY (tenant_id, sensor_id, grant_id)
        REFERENCES platform.sensor_poll_grant (tenant_id, sensor_id, grant_id) ON DELETE CASCADE,
    CONSTRAINT fk_spgeb_incarnation_scope FOREIGN KEY (tenant_id, sensor_id, incarnation_id, incarnation_generation)
        REFERENCES platform.sensor_execution_incarnation (tenant_id, sensor_id, incarnation_id, incarnation_generation)
);
-- Assignment identity is a retained snapshot: mutable desired rows are revalidated at use,
-- never an FK that prevents normal assignment replacement/revocation.
CREATE FUNCTION platform.sensor_poll_grant_execution_binding_immutable() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'poll grant execution binding is immutable' USING ERRCODE = 'integrity_constraint_violation';
END;
$$;
CREATE TRIGGER trg_spgeb_immutable BEFORE UPDATE ON platform.sensor_poll_grant_execution_binding
    FOR EACH ROW EXECUTE FUNCTION platform.sensor_poll_grant_execution_binding_immutable();
COMMENT ON TABLE platform.sensor_poll_grant_execution_binding IS
    'Explicit immutable Core grant/active-incarnation/recurring-plan snapshot. Unbound legacy grants fail closed. '
    'Does not create process ownership, offline windows, grant allocation or telemetry acceptance authority.';
