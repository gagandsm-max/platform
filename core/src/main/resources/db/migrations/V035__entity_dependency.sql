-- "This device depends on that one", entered by an operator. The first edges of the canonical graph.
-- Rows are closed and never overwritten, so a past incident can be explained with the links it had.

CREATE TABLE IF NOT EXISTS platform.entity_dependency (
    dependency_id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    upstream_entity_id UUID NOT NULL,
    relation VARCHAR(16) NOT NULL DEFAULT 'DEPENDS_ON',
    source VARCHAR(16) NOT NULL DEFAULT 'USER',
    valid_from TIMESTAMPTZ NOT NULL,
    valid_to TIMESTAMPTZ NULL,
    created_by VARCHAR(256) NOT NULL,
    CONSTRAINT fk_dependency_entity
        FOREIGN KEY (tenant_id, entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT fk_dependency_upstream
        FOREIGN KEY (tenant_id, upstream_entity_id) REFERENCES platform.entity (tenant_id, entity_id),
    CONSTRAINT chk_dependency_self CHECK (entity_id <> upstream_entity_id),
    CONSTRAINT chk_dependency_relation CHECK (relation IN ('DEPENDS_ON')),
    CONSTRAINT chk_dependency_source CHECK (source IN ('USER'))
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_dependency_current
    ON platform.entity_dependency (tenant_id, entity_id, upstream_entity_id) WHERE valid_to IS NULL;
