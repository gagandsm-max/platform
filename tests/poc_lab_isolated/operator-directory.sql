-- Isolated poc-lab only. Apply to the poc-lab PostgreSQL database after Core migrations.
-- Contains no credentials. Existing disabled identities and revoked grants are preserved.
BEGIN;

INSERT INTO platform.identity_provider_instance
    (provider_instance_id, provider_type, issuer_uri, audience, status)
VALUES
    ('poc-lab-keycloak', 'OIDC', 'https://keycloak:8443/realms/poc-lab', 'platform-core-api', 'ACTIVE')
ON CONFLICT DO NOTHING;

INSERT INTO platform.platform_subject (subject_id, status)
VALUES
    ('018f0e12-0000-7000-8000-000000000101', 'ACTIVE'),
    ('018f0e12-0000-7000-8000-000000000102', 'ACTIVE')
ON CONFLICT DO NOTHING;

INSERT INTO platform.identity_mapping
    (provider_type, provider_instance_id, external_subject, subject_id, disabled)
VALUES
    ('OIDC', 'poc-lab-keycloak', 'a1000000-0000-4000-8000-000000000101',
     '018f0e12-0000-7000-8000-000000000101', FALSE),
    ('OIDC', 'poc-lab-keycloak', 'a1000000-0000-4000-8000-000000000102',
     '018f0e12-0000-7000-8000-000000000102', FALSE)
ON CONFLICT DO NOTHING;

INSERT INTO platform.subject_tenant_scope (subject_id, tenant_id, status)
VALUES
    ('018f0e12-0000-7000-8000-000000000101', '018f0e0a-0000-7000-8000-000000000001', 'ACTIVE'),
    ('018f0e12-0000-7000-8000-000000000102', '018f0e0a-0000-7000-8000-000000000001', 'ACTIVE')
ON CONFLICT DO NOTHING;

INSERT INTO platform.permission_grant
    (grant_id, subject_id, tenant_id, permission, resource_type, scope_kind)
SELECT g.grant_id::uuid,
       '018f0e12-0000-7000-8000-000000000101'::uuid,
       '018f0e0a-0000-7000-8000-000000000001'::uuid,
       g.permission, g.resource_type, 'TENANT_WIDE'
FROM (VALUES
    ('018f0e12-0000-7000-8000-000000000201', 'tenant.read', 'TENANT'),
    ('018f0e12-0000-7000-8000-000000000202', 'entity.read', 'ENTITY'),
    ('018f0e12-0000-7000-8000-000000000203', 'entity.create', 'ENTITY'),
    ('018f0e12-0000-7000-8000-000000000204', 'entity.update', 'ENTITY'),
    ('018f0e12-0000-7000-8000-000000000205', 'entity.identifier.read', 'ENTITY'),
    ('018f0e12-0000-7000-8000-000000000206', 'entity.identifier.create', 'ENTITY'),
    ('018f0e12-0000-7000-8000-000000000207', 'credential.edit', 'CREDENTIAL'),
    ('018f0e12-0000-7000-8000-000000000208', 'credential.use', 'CREDENTIAL'),
    ('018f0e12-0000-7000-8000-000000000209', 'ncm.backup', 'TENANT'),
    ('018f0e12-0000-7000-8000-000000000210', 'ncm.read', 'TENANT'),
    ('018f0e12-0000-7000-8000-000000000211', 'alerts.read', 'TENANT'),
    ('018f0e12-0000-7000-8000-000000000212', 'tenant.update', 'TENANT'),
    ('018f0e12-0000-7000-8000-000000000213', 'flow.read', 'TENANT')
) AS g(grant_id, permission, resource_type)
ON CONFLICT DO NOTHING;

-- Fail closed if an existing row conflicts with the expected lab identity.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM platform.identity_provider_instance
        WHERE provider_instance_id = 'poc-lab-keycloak'
          AND provider_type = 'OIDC'
          AND issuer_uri = 'https://keycloak:8443/realms/poc-lab'
          AND audience = 'platform-core-api'
          AND status = 'ACTIVE'
    ) THEN
        RAISE EXCEPTION 'poc-lab identity provider conflicts with the expected configuration';
    END IF;
    IF (SELECT count(*) FROM platform.identity_mapping
        WHERE provider_type = 'OIDC' AND provider_instance_id = 'poc-lab-keycloak'
          AND ((external_subject = 'a1000000-0000-4000-8000-000000000101'
                AND subject_id = '018f0e12-0000-7000-8000-000000000101')
            OR (external_subject = 'a1000000-0000-4000-8000-000000000102'
                AND subject_id = '018f0e12-0000-7000-8000-000000000102'))
    ) <> 2 THEN
        RAISE EXCEPTION 'poc-lab identity mapping conflicts with the expected configuration';
    END IF;
END;
$$;

COMMIT;
