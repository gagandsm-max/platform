-- Credential Profile logical owner: Platform_05 section11, Platform_10 section1.
-- Secrets are AEAD encrypted in the existing Core database; keys stay externally configured.
CREATE TABLE platform.credential_profile (
  tenant_id UUID NOT NULL REFERENCES platform.tenant(tenant_id),
  profile_id UUID NOT NULL,
  type VARCHAR(16) NOT NULL CHECK(type='SNMP'),
  display_name VARCHAR(255) NOT NULL,
  status VARCHAR(16) NOT NULL CHECK(status IN ('ACTIVE','REVOKED')),
  revision BIGINT NOT NULL CHECK(revision > 0),
  encrypted_secret_ref UUID NOT NULL,
  allowed_sensor_ids JSONB NOT NULL CHECK(jsonb_typeof(allowed_sensor_ids)='array'),
  nonsecret_parameters JSONB NOT NULL CHECK(jsonb_typeof(nonsecret_parameters)='object'),
  created_by VARCHAR(256) NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY(tenant_id,profile_id)
);
CREATE TABLE platform.credential_secret (
  tenant_id UUID NOT NULL,
  profile_id UUID NOT NULL,
  secret_id UUID NOT NULL,
  secret_revision BIGINT NOT NULL CHECK(secret_revision > 0),
  key_id CHAR(64) NOT NULL,
  nonce BYTEA NOT NULL CHECK(octet_length(nonce)=12),
  ciphertext BYTEA NOT NULL CHECK(octet_length(ciphertext) BETWEEN 17 AND 16400),
  PRIMARY KEY(tenant_id,profile_id,secret_id),
  FOREIGN KEY(tenant_id,profile_id) REFERENCES platform.credential_profile(tenant_id,profile_id)
);
ALTER TABLE platform.credential_profile ADD CONSTRAINT fk_credential_secret_reference
 FOREIGN KEY(tenant_id,profile_id,encrypted_secret_ref)
 REFERENCES platform.credential_secret(tenant_id,profile_id,secret_id) DEFERRABLE INITIALLY DEFERRED;
CREATE TABLE platform.credential_profile_audit (
  audit_id UUID PRIMARY KEY,
  tenant_id UUID NOT NULL,
  profile_id UUID NOT NULL,
  action VARCHAR(24) NOT NULL CHECK(action IN ('CREATE','ROTATE','REVOKE','RESOLVE_DISCOVERY')),
  actor_id VARCHAR(256) NOT NULL,
  operation_ref VARCHAR(256) NOT NULL,
  profile_revision BIGINT NOT NULL,
  occurred_at TIMESTAMPTZ NOT NULL,
  FOREIGN KEY(tenant_id,profile_id) REFERENCES platform.credential_profile(tenant_id,profile_id)
);
CREATE INDEX idx_credential_profile_tenant ON platform.credential_profile(tenant_id,status,profile_id);
