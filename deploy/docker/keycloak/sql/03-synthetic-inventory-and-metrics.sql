-- Synthetic tenant and entity inventory for VERT-023 qualification.
-- Apply to Core PostgreSQL after migrations and after 02-core-directory-seed.sql.
-- Metric observation rows are seeded separately into ClickHouse
-- (see 04-synthetic-metric-observations.sql).

BEGIN;

INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at)
VALUES
    (
        '018f0e11-0000-7000-8000-0000000000a1',
        'Synthetic Tenant A',
        'SINGLE',
        'ACTIVE',
        'UTC',
        NOW(),
        NOW()
    ),
    (
        '018f0e11-0000-7000-8000-0000000000b1',
        'Synthetic Tenant B',
        'SINGLE',
        'ACTIVE',
        'UTC',
        NOW(),
        NOW()
    )
ON CONFLICT (tenant_id) DO NOTHING;

INSERT INTO platform.entity (
    entity_id,
    tenant_id,
    entity_type,
    display_name,
    lifecycle_state,
    first_seen_at,
    last_seen_at,
    created_at,
    updated_at
)
VALUES
    (
        '018f0e11-0000-7000-8000-0000000000e1',
        '018f0e11-0000-7000-8000-0000000000a1',
        'NETWORK_DEVICE',
        'synthetic-router-a1',
        'ACTIVE',
        NOW(),
        NOW(),
        NOW(),
        NOW()
    )
ON CONFLICT (entity_id) DO NOTHING;

COMMIT;
