-- Core durable exclusive recurring execution authority; no seed/offline/backfill authority.
CREATE TABLE platform.sensor_poll_execution_lease (
 lease_id UUID PRIMARY KEY,
 tenant_id UUID NOT NULL,
 sensor_id VARCHAR(128) NOT NULL,
 entity_id UUID NOT NULL,
 monitor_id VARCHAR(256) NOT NULL,
 protocol VARCHAR(8) NOT NULL CHECK(protocol IN ('SNMP','ICMP')),
 grant_id UUID NOT NULL UNIQUE,
 owner_id UUID NOT NULL,
 owner_token UUID NOT NULL,
 fence BIGINT NOT NULL CHECK(fence BETWEEN 1 AND 9007199254740991),
 slot_due TIMESTAMPTZ NOT NULL,
 expires_at TIMESTAMPTZ NOT NULL,
 status VARCHAR(16) NOT NULL CHECK(status IN ('HELD','CANCELLED','COMPLETED')),
 CHECK(expires_at>slot_due),
 FOREIGN KEY(tenant_id,sensor_id,grant_id) REFERENCES platform.sensor_poll_grant(tenant_id,sensor_id,grant_id),
 FOREIGN KEY(tenant_id,entity_id) REFERENCES platform.entity(tenant_id,entity_id),
 UNIQUE(tenant_id,entity_id,monitor_id,protocol,fence)
);
CREATE INDEX idx_sensor_poll_lease_status ON platform.sensor_poll_execution_lease(tenant_id,sensor_id,status,expires_at);
CREATE INDEX idx_sensor_poll_lease_collection ON platform.sensor_poll_execution_lease(tenant_id,entity_id,monitor_id,protocol,fence DESC);
-- All issuance/renewal/cancellation uses the existing tenant row FOR UPDATE, then
-- Sensor/credential/plan/endpoint custody. Historical rows remain after replacement.
-- Canceled/completed rows retain expiry; no early exclusion release is inferred.
-- Expired HELD custody remains excluded until authenticated owner executor-completion receipt.
COMMENT ON TABLE platform.sensor_poll_execution_lease IS 'Core-authoritative per-occurrence exclusive execution lease; grant eligibility alone never admits execution.';
ALTER TABLE platform.sensor_poll_execution_lease ADD CONSTRAINT fk_spel_bound_grant
 FOREIGN KEY(grant_id) REFERENCES platform.sensor_poll_grant_execution_binding(grant_id);
CREATE FUNCTION platform.enforce_sensor_poll_lease_transition() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE grant_end TIMESTAMPTZ;
BEGIN
 IF TG_OP='UPDATE' THEN
  IF ROW(NEW.lease_id,NEW.tenant_id,NEW.sensor_id,NEW.entity_id,NEW.monitor_id,NEW.protocol,NEW.grant_id,NEW.owner_id,NEW.owner_token,NEW.fence,NEW.slot_due)
    IS DISTINCT FROM ROW(OLD.lease_id,OLD.tenant_id,OLD.sensor_id,OLD.entity_id,OLD.monitor_id,OLD.protocol,OLD.grant_id,OLD.owner_id,OLD.owner_token,OLD.fence,OLD.slot_due)
    OR NEW.expires_at<OLD.expires_at OR (OLD.status<>'HELD' AND NEW.status IS DISTINCT FROM OLD.status) THEN
   RAISE EXCEPTION 'invalid poll lease ownership/terminal transition' USING ERRCODE='integrity_constraint_violation';
  END IF;
 END IF;
 SELECT window_end INTO STRICT grant_end FROM platform.sensor_poll_grant WHERE grant_id=NEW.grant_id;
 IF NEW.expires_at>grant_end THEN
  RAISE EXCEPTION 'poll lease exceeds issued grant window' USING ERRCODE='integrity_constraint_violation';
 END IF;
 RETURN NEW;
END;
$$;
CREATE TRIGGER trg_sensor_poll_lease_transition BEFORE INSERT OR UPDATE ON platform.sensor_poll_execution_lease
 FOR EACH ROW EXECUTE FUNCTION platform.enforce_sensor_poll_lease_transition();
-- Recurring lease-bound credential USE has a distinct audit action. Preserve all
-- admitted V026 actions; do not rewrite the frozen credential migration.
ALTER TABLE platform.credential_profile_audit
 DROP CONSTRAINT credential_profile_audit_action_check;
ALTER TABLE platform.credential_profile_audit
 ADD CONSTRAINT credential_profile_audit_action_check
 CHECK(action IN ('CREATE','ROTATE','REVOKE','RESOLVE_DISCOVERY','RESOLVE_RECURRING'));
