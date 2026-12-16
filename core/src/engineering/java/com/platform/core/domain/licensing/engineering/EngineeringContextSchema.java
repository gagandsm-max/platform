package com.platform.core.domain.licensing.engineering;

import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Engineering-only lab DDL overlay (L-ENG-DDL).
 * Excluded from {@code -Prelease} JAR and from {@code src/main/resources/db/migrations/};
 * assigns no Flyway migration number so release artifact byte-identity is preserved.
 */
public final class EngineeringContextSchema {
    private EngineeringContextSchema() {}

    public static void ensureSchema(NamedParameterJdbcTemplate jdbc) {
        ensureSchema(jdbc.getJdbcOperations());
    }

    public static void ensureSchema(JdbcOperations jdbc) {
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION platform.eng_reject_immutable_mutation() RETURNS trigger
                LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'Engineering context table % is INSERT-only immutable', TG_TABLE_NAME
                        USING ERRCODE = '23000';
                END;
                $$;
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS platform.eng_lab_context_revision (
                    context_uuid UUID PRIMARY KEY,
                    deployment_id UUID NOT NULL REFERENCES platform.licence_deployment(deployment_id),
                    tenant_id UUID NOT NULL REFERENCES platform.tenant(tenant_id),
                    context_revision BIGINT NOT NULL CHECK (context_revision >= 1),
                    predecessor_context_uuid UUID NULL,
                    predecessor_revision BIGINT NULL,
                    context_sha256 CHAR(64) NOT NULL CHECK (context_sha256 ~ '^[0-9a-f]{64}$'),
                    approval_id VARCHAR(128) NOT NULL CHECK (length(trim(approval_id)) > 0),
                    source_manifest_sha256 CHAR(64) NOT NULL CHECK (source_manifest_sha256 ~ '^[0-9a-f]{64}$'),
                    sensor_id VARCHAR(128) NOT NULL CHECK (length(trim(sensor_id)) > 0),
                    approved_generation BIGINT NOT NULL CHECK (approved_generation >= 0),
                    approved_desired_checksum CHAR(64) NOT NULL CHECK (approved_desired_checksum ~ '^[0-9a-f]{64}$'),
                    issued_utc TIMESTAMPTZ NOT NULL,
                    expires_utc TIMESTAMPTZ NOT NULL,
                    clock_verified_until TIMESTAMPTZ NOT NULL,
                    active_trust_keys_valid_until TIMESTAMPTZ NOT NULL,
                    c4_valid_until TIMESTAMPTZ NOT NULL,
                    resource_observation_valid_until TIMESTAMPTZ NULL,
                    effective_valid_until TIMESTAMPTZ NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
                    UNIQUE (deployment_id, tenant_id, context_revision),
                    UNIQUE (context_uuid, deployment_id, tenant_id, context_revision),
                    CONSTRAINT fk_eng_ctx_predecessor FOREIGN KEY (predecessor_context_uuid, deployment_id, tenant_id, predecessor_revision)
                        REFERENCES platform.eng_lab_context_revision (context_uuid, deployment_id, tenant_id, context_revision),
                    CONSTRAINT chk_eng_ctx_lineage CHECK (
                        (context_revision = 1 AND predecessor_revision IS NULL AND predecessor_context_uuid IS NULL)
                        OR (context_revision > 1 AND predecessor_revision = context_revision - 1 AND predecessor_context_uuid IS NOT NULL)
                    ),
                    CONSTRAINT chk_eng_ctx_effective_min CHECK (
                        effective_valid_until <= expires_utc
                        AND effective_valid_until <= clock_verified_until
                        AND effective_valid_until <= active_trust_keys_valid_until
                        AND effective_valid_until <= c4_valid_until
                        AND (resource_observation_valid_until IS NULL OR effective_valid_until <= resource_observation_valid_until)
                    )
                );
                """);

        jdbc.execute("""
                DROP TRIGGER IF EXISTS trg_eng_ctx_revision_immutable ON platform.eng_lab_context_revision;
                CREATE TRIGGER trg_eng_ctx_revision_immutable
                    BEFORE UPDATE OR DELETE ON platform.eng_lab_context_revision
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_reject_immutable_mutation();
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS platform.eng_lab_context_head (
                    deployment_id UUID NOT NULL,
                    tenant_id UUID NOT NULL,
                    active_context_uuid UUID NOT NULL,
                    active_revision BIGINT NOT NULL CHECK (active_revision >= 1),
                    head_state VARCHAR(16) NOT NULL CHECK (head_state IN ('ACTIVE', 'REVOKED')),
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
                    PRIMARY KEY (deployment_id, tenant_id),
                    CONSTRAINT fk_eng_head_revision FOREIGN KEY (active_context_uuid, deployment_id, tenant_id, active_revision)
                        REFERENCES platform.eng_lab_context_revision (context_uuid, deployment_id, tenant_id, context_revision)
                );
                """);

        jdbc.execute("""
                CREATE OR REPLACE FUNCTION platform.eng_guard_context_head_transition() RETURNS trigger
                LANGUAGE plpgsql AS $$
                BEGIN
                    IF TG_OP = 'DELETE' THEN
                        RAISE EXCEPTION 'eng_lab_context_head rows cannot be deleted' USING ERRCODE = '23000';
                    END IF;
                    IF NEW.active_revision < OLD.active_revision THEN
                        RAISE EXCEPTION 'eng_lab_context_head revision cannot decrease' USING ERRCODE = '23000';
                    END IF;
                    IF NEW.active_revision = OLD.active_revision THEN
                        IF NEW.active_context_uuid <> OLD.active_context_uuid THEN
                            RAISE EXCEPTION 'eng_lab_context_head uuid cannot change at same revision' USING ERRCODE = '23000';
                        END IF;
                        IF OLD.head_state = 'REVOKED' AND NEW.head_state = 'ACTIVE' THEN
                            RAISE EXCEPTION 'REVOKED context head cannot return to ACTIVE at same revision' USING ERRCODE = '23000';
                        END IF;
                    ELSE
                        IF NEW.active_revision <> OLD.active_revision + 1 THEN
                            RAISE EXCEPTION 'eng_lab_context_head revision must advance monotonically by 1' USING ERRCODE = '23000';
                        END IF;
                    END IF;
                    RETURN NEW;
                END;
                $$;
                DROP TRIGGER IF EXISTS trg_eng_head_transition ON platform.eng_lab_context_head;
                CREATE TRIGGER trg_eng_head_transition
                    BEFORE UPDATE OR DELETE ON platform.eng_lab_context_head
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_guard_context_head_transition();
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS platform.eng_lab_context_entity (
                    context_uuid UUID NOT NULL REFERENCES platform.eng_lab_context_revision(context_uuid),
                    entity_id UUID NOT NULL,
                    entity_ordinal SMALLINT NOT NULL CHECK (entity_ordinal BETWEEN 0 AND 9),
                    PRIMARY KEY (context_uuid, entity_id),
                    UNIQUE (context_uuid, entity_ordinal)
                );
                DROP TRIGGER IF EXISTS trg_eng_ctx_entity_immutable ON platform.eng_lab_context_entity;
                CREATE TRIGGER trg_eng_ctx_entity_immutable
                    BEFORE UPDATE OR DELETE ON platform.eng_lab_context_entity
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_reject_immutable_mutation();
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS platform.eng_lab_context_plan_binding (
                    context_uuid UUID NOT NULL,
                    binding_id VARCHAR(128) NOT NULL CHECK (length(trim(binding_id)) > 0),
                    entity_id UUID NOT NULL,
                    sensor_id VARCHAR(128) NOT NULL CHECK (length(trim(sensor_id)) > 0),
                    profile_id UUID NOT NULL,
                    profile_version BIGINT NOT NULL CHECK (profile_version >= 1),
                    profile_digest_sha256 CHAR(64) NOT NULL CHECK (profile_digest_sha256 ~ '^[0-9a-f]{64}$'),
                    plan_sha256 CHAR(64) NOT NULL CHECK (plan_sha256 ~ '^[0-9a-f]{64}$'),
                    desired_control_checksum CHAR(64) NOT NULL CHECK (desired_control_checksum ~ '^[0-9a-f]{64}$'),
                    desired_recurring_checksum CHAR(64) NOT NULL CHECK (desired_recurring_checksum ~ '^[0-9a-f]{64}$'),
                    multiplicity INT NOT NULL CHECK (multiplicity = 1),
                    exclusivity_group VARCHAR(128) NOT NULL,
                    coexistence_group VARCHAR(128) NOT NULL,
                    credential_profile_ref VARCHAR(256) NOT NULL,
                    assignment_id_pin VARCHAR(128) NULL CHECK (assignment_id_pin IS NULL OR length(trim(assignment_id_pin)) > 0),
                    PRIMARY KEY (context_uuid, binding_id),
                    FOREIGN KEY (context_uuid, entity_id) REFERENCES platform.eng_lab_context_entity (context_uuid, entity_id)
                );
                DROP TRIGGER IF EXISTS trg_eng_ctx_plan_binding_immutable ON platform.eng_lab_context_plan_binding;
                CREATE TRIGGER trg_eng_ctx_plan_binding_immutable
                    BEFORE UPDATE OR DELETE ON platform.eng_lab_context_plan_binding
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_reject_immutable_mutation();
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS platform.eng_lab_context_alternative_group (
                    context_uuid UUID NOT NULL REFERENCES platform.eng_lab_context_revision(context_uuid),
                    group_kind VARCHAR(16) NOT NULL CHECK (group_kind IN ('EXCLUSIVE', 'COEXISTING')),
                    group_id VARCHAR(128) NOT NULL CHECK (group_id <> 'NONE' AND length(trim(group_id)) > 0),
                    binding_ids JSONB NOT NULL CHECK (jsonb_typeof(binding_ids) = 'array'),
                    PRIMARY KEY (context_uuid, group_kind, group_id)
                );
                DROP TRIGGER IF EXISTS trg_eng_ctx_alt_group_immutable ON platform.eng_lab_context_alternative_group;
                CREATE TRIGGER trg_eng_ctx_alt_group_immutable
                    BEFORE UPDATE OR DELETE ON platform.eng_lab_context_alternative_group
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_reject_immutable_mutation();
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS platform.eng_lab_context_artifact (
                    context_uuid UUID NOT NULL REFERENCES platform.eng_lab_context_revision(context_uuid),
                    artifact_kind VARCHAR(64) NOT NULL,
                    filename VARCHAR(128) NOT NULL,
                    byte_size BIGINT NOT NULL CHECK (byte_size > 0),
                    sha256 CHAR(64) NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
                    captured_bytes BYTEA NOT NULL,
                    PRIMARY KEY (context_uuid, artifact_kind),
                    CONSTRAINT chk_eng_ctx_artifact_digest CHECK (
                        octet_length(captured_bytes) = byte_size
                        AND encode(sha256(captured_bytes), 'hex') = sha256
                    )
                );
                DROP TRIGGER IF EXISTS trg_eng_ctx_artifact_immutable ON platform.eng_lab_context_artifact;
                CREATE TRIGGER trg_eng_ctx_artifact_immutable
                    BEFORE UPDATE OR DELETE ON platform.eng_lab_context_artifact
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_reject_immutable_mutation();
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS platform.eng_lab_context_revocation (
                    revocation_id UUID PRIMARY KEY,
                    context_uuid UUID NOT NULL UNIQUE,
                    deployment_id UUID NOT NULL,
                    tenant_id UUID NOT NULL,
                    context_revision BIGINT NOT NULL CHECK (context_revision >= 1),
                    reason VARCHAR(256) NOT NULL CHECK (length(trim(reason)) > 0),
                    revoked_by VARCHAR(128) NOT NULL CHECK (length(trim(revoked_by)) > 0),
                    revoked_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
                    CONSTRAINT fk_eng_revocation_revision FOREIGN KEY (context_uuid, deployment_id, tenant_id, context_revision)
                        REFERENCES platform.eng_lab_context_revision (context_uuid, deployment_id, tenant_id, context_revision)
                );
                DROP TRIGGER IF EXISTS trg_eng_ctx_revocation_immutable ON platform.eng_lab_context_revocation;
                CREATE TRIGGER trg_eng_ctx_revocation_immutable
                    BEFORE UPDATE OR DELETE ON platform.eng_lab_context_revocation
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_reject_immutable_mutation();
                """);

        jdbc.execute("""
                DO $$
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'uq_spg_eng_context_scope') THEN
                        ALTER TABLE platform.sensor_poll_grant
                            ADD CONSTRAINT uq_spg_eng_context_scope
                            UNIQUE (grant_id, tenant_id, sensor_id, entity_id, protocol, assignment_generation, profile_plan_id, profile_plan_version);
                    END IF;
                    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'uq_spgeb_eng_context_scope') THEN
                        ALTER TABLE platform.sensor_poll_grant_execution_binding
                            ADD CONSTRAINT uq_spgeb_eng_context_scope
                            UNIQUE (grant_id, tenant_id, sensor_id, assignment_id, assignment_generation, plan_checksum);
                    END IF;
                    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'uq_spel_eng_lease_grant_scope') THEN
                        ALTER TABLE platform.sensor_poll_execution_lease
                            ADD CONSTRAINT uq_spel_eng_lease_grant_scope
                            UNIQUE (lease_id, grant_id, tenant_id, sensor_id);
                    END IF;
                END
                $$;
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS platform.eng_lab_poll_grant_context (
                    grant_id UUID PRIMARY KEY,
                    tenant_id UUID NOT NULL,
                    sensor_id VARCHAR(128) NOT NULL,
                    deployment_id UUID NOT NULL,
                    context_uuid UUID NOT NULL,
                    context_revision BIGINT NOT NULL CHECK (context_revision >= 1),
                    binding_id VARCHAR(128) NOT NULL,
                    entity_id UUID NOT NULL,
                    protocol VARCHAR(32) NOT NULL CHECK (protocol IN ('SNMP', 'ICMP')),
                    monitor_definition_id VARCHAR(128) NOT NULL,
                    assignment_generation BIGINT NOT NULL CHECK (assignment_generation >= 0),
                    plan_checksum CHAR(64) NOT NULL CHECK (plan_checksum ~ '^[0-9a-f]{64}$'),
                    effective_valid_until TIMESTAMPTZ NOT NULL,
                    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
                    UNIQUE (grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision),
                    UNIQUE (grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision, binding_id),
                    CONSTRAINT fk_eng_pgc_grant FOREIGN KEY (grant_id, tenant_id, sensor_id, entity_id, protocol, assignment_generation, monitor_definition_id, plan_checksum)
                        REFERENCES platform.sensor_poll_grant (grant_id, tenant_id, sensor_id, entity_id, protocol, assignment_generation, profile_plan_id, profile_plan_version),
                    CONSTRAINT fk_eng_pgc_revision FOREIGN KEY (context_uuid, deployment_id, tenant_id, context_revision)
                        REFERENCES platform.eng_lab_context_revision (context_uuid, deployment_id, tenant_id, context_revision),
                    CONSTRAINT fk_eng_pgc_binding FOREIGN KEY (context_uuid, binding_id)
                        REFERENCES platform.eng_lab_context_plan_binding (context_uuid, binding_id)
                );
                DROP TRIGGER IF EXISTS trg_eng_pgc_immutable ON platform.eng_lab_poll_grant_context;
                CREATE TRIGGER trg_eng_pgc_immutable
                    BEFORE UPDATE OR DELETE ON platform.eng_lab_poll_grant_context
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_reject_immutable_mutation();
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS platform.eng_lab_poll_grant_binding_context (
                    grant_id UUID PRIMARY KEY,
                    tenant_id UUID NOT NULL,
                    sensor_id VARCHAR(128) NOT NULL,
                    deployment_id UUID NOT NULL,
                    context_uuid UUID NOT NULL,
                    context_revision BIGINT NOT NULL CHECK (context_revision >= 1),
                    binding_id VARCHAR(128) NOT NULL,
                    assignment_id VARCHAR(128) NOT NULL CHECK (length(trim(assignment_id)) > 0),
                    assignment_generation BIGINT NOT NULL CHECK (assignment_generation BETWEEN 1 AND 9007199254740991),
                    plan_checksum CHAR(64) NOT NULL CHECK (plan_checksum ~ '^[0-9a-f]{64}$'),
                    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
                    CONSTRAINT fk_eng_pgbc_grant_ctx FOREIGN KEY (grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision, binding_id)
                        REFERENCES platform.eng_lab_poll_grant_context (grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision, binding_id),
                    CONSTRAINT fk_eng_pgbc_exec_binding FOREIGN KEY (grant_id, tenant_id, sensor_id, assignment_id, assignment_generation, plan_checksum)
                        REFERENCES platform.sensor_poll_grant_execution_binding (grant_id, tenant_id, sensor_id, assignment_id, assignment_generation, plan_checksum),
                    CONSTRAINT fk_eng_pgbc_plan_binding FOREIGN KEY (context_uuid, binding_id)
                        REFERENCES platform.eng_lab_context_plan_binding (context_uuid, binding_id)
                );
                DROP TRIGGER IF EXISTS trg_eng_pgbc_immutable ON platform.eng_lab_poll_grant_binding_context;
                CREATE TRIGGER trg_eng_pgbc_immutable
                    BEFORE UPDATE OR DELETE ON platform.eng_lab_poll_grant_binding_context
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_reject_immutable_mutation();
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS platform.eng_lab_poll_lease_context (
                    lease_id UUID PRIMARY KEY,
                    grant_id UUID NOT NULL UNIQUE,
                    tenant_id UUID NOT NULL,
                    sensor_id VARCHAR(128) NOT NULL,
                    deployment_id UUID NOT NULL,
                    context_uuid UUID NOT NULL,
                    context_revision BIGINT NOT NULL CHECK (context_revision >= 1),
                    effective_valid_until TIMESTAMPTZ NOT NULL,
                    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
                    CONSTRAINT fk_eng_plc_lease FOREIGN KEY (lease_id, grant_id, tenant_id, sensor_id)
                        REFERENCES platform.sensor_poll_execution_lease (lease_id, grant_id, tenant_id, sensor_id),
                    CONSTRAINT fk_eng_plc_grant_ctx FOREIGN KEY (grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision)
                        REFERENCES platform.eng_lab_poll_grant_context (grant_id, tenant_id, sensor_id, deployment_id, context_uuid, context_revision),
                    CONSTRAINT fk_eng_plc_revision FOREIGN KEY (context_uuid, deployment_id, tenant_id, context_revision)
                        REFERENCES platform.eng_lab_context_revision (context_uuid, deployment_id, tenant_id, context_revision)
                );
                DROP TRIGGER IF EXISTS trg_eng_plc_immutable ON platform.eng_lab_poll_lease_context;
                CREATE TRIGGER trg_eng_plc_immutable
                    BEFORE UPDATE OR DELETE ON platform.eng_lab_poll_lease_context
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_reject_immutable_mutation();
                """);

        jdbc.execute("""
                CREATE OR REPLACE FUNCTION platform.eng_require_grant_context_fn() RETURNS trigger
                LANGUAGE plpgsql AS $$
                BEGIN
                    IF NOT EXISTS (
                        SELECT 1 FROM platform.eng_lab_poll_grant_context c WHERE c.grant_id = NEW.grant_id
                    ) THEN
                        RAISE EXCEPTION 'Engineering commit denied: sensor_poll_grant % lacks eng_lab_poll_grant_context row', NEW.grant_id
                            USING ERRCODE = '23000';
                    END IF;
                    RETURN NULL;
                END;
                $$;
                DROP TRIGGER IF EXISTS trg_eng_require_grant_context ON platform.sensor_poll_grant;
                CREATE CONSTRAINT TRIGGER trg_eng_require_grant_context
                    AFTER INSERT ON platform.sensor_poll_grant
                    DEFERRABLE INITIALLY DEFERRED
                    FOR EACH ROW EXECUTE FUNCTION platform.eng_require_grant_context_fn();
                """);
    }
}
