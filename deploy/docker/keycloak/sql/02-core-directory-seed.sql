-- Synthetic Core directory seed for the isolated Keycloak realm.
-- Apply only to the Core PostgreSQL database after migrations, never to keycloak-postgres.
-- External subject values are the fixed Keycloak user ids from platform-realm.json.
-- Secrets and production credentials must never be written into this file.
--
-- Tenants/entities/metrics themselves are seeded by the qualification fixture pack.
-- This file only establishes identity trust and directory grants.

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

-- Tenant A membership and TENANT_WIDE grants for the authorized operator only.
-- Tenant/entity rows must already exist (qualification fixture). Replace the
-- tenant_id below with the fixture tenant when binding a live dataset.
-- Default synthetic tenant id used by the campaign fixture pack:
--   018f0e11-0000-7000-8000-0000000000a1

INSERT INTO platform.subject_tenant_scope (subject_id, tenant_id, status)
VALUES
    (
        '018f0e11-0000-7000-8000-0000000000aa',
        '018f0e11-0000-7000-8000-0000000000a1',
        'ACTIVE'
    )
ON CONFLICT (subject_id, tenant_id) DO NOTHING;

INSERT INTO platform.permission_grant
    (grant_id, subject_id, tenant_id, permission, resource_type, scope_kind)
VALUES
    (
        '018f0e11-0000-7000-8000-0000000000c1',
        '018f0e11-0000-7000-8000-0000000000aa',
        '018f0e11-0000-7000-8000-0000000000a1',
        'tenant.read',
        'TENANT',
        'TENANT_WIDE'
    ),
    (
        '018f0e11-0000-7000-8000-0000000000c2',
        '018f0e11-0000-7000-8000-0000000000aa',
        '018f0e11-0000-7000-8000-0000000000a1',
        'entity.read',
        'ENTITY',
        'TENANT_WIDE'
    ),
    (
        '018f0e11-0000-7000-8000-0000000000c3',
        '018f0e11-0000-7000-8000-0000000000aa',
        '018f0e11-0000-7000-8000-0000000000a1',
        'health.read',
        'TENANT',
        'TENANT_WIDE'
    ),
    (
        '018f0e11-0000-7000-8000-0000000000c4',
        '018f0e11-0000-7000-8000-0000000000aa',
        '018f0e11-0000-7000-8000-0000000000a1',
        'alerts.read',
        'TENANT',
        'TENANT_WIDE'
    )
ON CONFLICT (grant_id) DO NOTHING;

COMMIT;
