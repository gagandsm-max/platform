-- One-time, short-lived authorities that let a new or renewing Linux Agent obtain a certificate.
-- Only the SHA-256 digest of the token is stored.
CREATE TABLE IF NOT EXISTS platform.agent_enrollment_authority (
    authority_id UUID PRIMARY KEY,
    token_sha256 CHAR(64) NOT NULL,
    tenant_id UUID NOT NULL REFERENCES platform.tenant (tenant_id),
    site_id UUID NULL,
    -- Set when the authority replaces the certificate of an existing Agent.
    renew_agent_id VARCHAR(128) NULL,
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ NULL,
    consumed_agent_id VARCHAR(128) NULL,
    CONSTRAINT uq_agent_enrollment_token UNIQUE (token_sha256),
    CONSTRAINT chk_agent_enrollment_window CHECK (expires_at > created_at)
);
