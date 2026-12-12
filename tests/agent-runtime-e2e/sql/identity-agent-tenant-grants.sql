-- Identity-enabled Agent E2E: authorize synthetic-operator for the Agent tenant.
-- Apply only to Core PostgreSQL after Agent authority seed. Not a telemetry INSERT.
-- Tenant 018f0e0a-0000-7000-8000-000000000001 is the Agent runtime E2E tenant.
-- Tenant 018f0e0a-0000-7000-8000-000000000002 is a disposable peer tenant for
-- genuine cross-tenant denial (CUR21-TEST-001). synthetic-operator has no grants there.

BEGIN;

INSERT INTO platform.identity_provider_instance
    (provider_instance_id, provider_type, issuer_uri, audience, status)
VALUES
    (
        'platform-keycloak-synthetic',
        'OIDC',
        'https://auth.platform.test:28445/realms/platform',
        'platform-core-api',
        'ACTIVE'
    )
ON CONFLICT (provider_instance_id) DO NOTHING;

INSERT INTO platform.platform_subject (subject_id, status)
VALUES
    ('018f0e11-0000-7000-8000-0000000000aa', 'ACTIVE'),
    ('018f0e11-0000-7000-8000-0000000000ab', 'ACTIVE')
ON CONFLICT (subject_id) DO NOTHING;

INSERT INTO platform.identity_mapping
    (provider_type, provider_instance_id, external_subject, subject_id, disabled)
VALUES
    (
        'OIDC',
        'platform-keycloak-synthetic',
        'a1000000-0000-4000-8000-000000000001',
        '018f0e11-0000-7000-8000-0000000000aa',
        FALSE
    ),
    (
        'OIDC',
        'platform-keycloak-synthetic',
        'a1000000-0000-4000-8000-000000000002',
        '018f0e11-0000-7000-8000-0000000000ab',
        FALSE
    )
ON CONFLICT (provider_type, provider_instance_id, external_subject) DO NOTHING;

-- Peer disposable tenant + owned entity (exists; operator has no scope/grants).
INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
VALUES
    (
        '018f0e0a-0000-7000-8000-000000000002',
        'Agent E2E Peer Tenant',
        'SINGLE',
        'ACTIVE',
        'UTC',
        NOW(),
        NOW()
    )
ON CONFLICT (tenant_id) DO NOTHING;

INSERT INTO platform.entity (
    entity_id, tenant_id, entity_type, display_name, lifecycle_state,
    first_seen_at, last_seen_at, created_at, updated_at
)
VALUES
    (
        '018f0e0a-0000-7000-8000-00000000be01',
        '018f0e0a-0000-7000-8000-000000000002',
        'HOST',
        'agent-e2e-peer-01',
        'ACTIVE',
        NOW(),
        NOW(),
        NOW(),
        NOW()
    )
ON CONFLICT (entity_id) DO NOTHING;

-- Operator: full read on Agent E2E tenant only.
INSERT INTO platform.subject_tenant_scope (subject_id, tenant_id, status)
VALUES
    (
        '018f0e11-0000-7000-8000-0000000000aa',
        '018f0e0a-0000-7000-8000-000000000001',
        'ACTIVE'
    )
ON CONFLICT (subject_id, tenant_id) DO NOTHING;

INSERT INTO platform.permission_grant
    (grant_id, subject_id, tenant_id, permission, resource_type, scope_kind)
VALUES
    (
        '018f0e0a-0000-7000-8000-00000000c101',
        '018f0e11-0000-7000-8000-0000000000aa',
        '018f0e0a-0000-7000-8000-000000000001',
        'tenant.read',
        'TENANT',
        'TENANT_WIDE'
    ),
    (
        '018f0e0a-0000-7000-8000-00000000c102',
        '018f0e11-0000-7000-8000-0000000000aa',
        '018f0e0a-0000-7000-8000-000000000001',
        'entity.read',
        'ENTITY',
        'TENANT_WIDE'
    ),
    (
        '018f0e0a-0000-7000-8000-00000000c103',
        '018f0e11-0000-7000-8000-0000000000aa',
        '018f0e0a-0000-7000-8000-000000000001',
        'health.read',
        'TENANT',
        'TENANT_WIDE'
    ),
    (
        '018f0e0a-0000-7000-8000-00000000c104',
        '018f0e11-0000-7000-8000-0000000000aa',
        '018f0e0a-0000-7000-8000-000000000001',
        'alerts.read',
        'TENANT',
        'TENANT_WIDE'
    )
ON CONFLICT (grant_id) DO NOTHING;

-- synthetic-denied: tenant scope on Agent tenant but NO entity.read (missing-permission case).
INSERT INTO platform.subject_tenant_scope (subject_id, tenant_id, status)
VALUES
    (
        '018f0e11-0000-7000-8000-0000000000ab',
        '018f0e0a-0000-7000-8000-000000000001',
        'ACTIVE'
    )
ON CONFLICT (subject_id, tenant_id) DO NOTHING;

INSERT INTO platform.permission_grant
    (grant_id, subject_id, tenant_id, permission, resource_type, scope_kind)
VALUES
    (
        '018f0e0a-0000-7000-8000-00000000c201',
        '018f0e11-0000-7000-8000-0000000000ab',
        '018f0e0a-0000-7000-8000-000000000001',
        'tenant.read',
        'TENANT',
        'TENANT_WIDE'
    )
ON CONFLICT (grant_id) DO NOTHING;

COMMIT;
