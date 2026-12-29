package com.platform.core.telemetry.read;

import com.platform.core.domain.inventory.EntityService;
import org.springframework.stereotype.Service;

@Service
public class EntityInterfaceReadService {

    private final EntityService entities;
    private final ClickHouseMetricObservationReader reader;

    public EntityInterfaceReadService(EntityService entities, ClickHouseMetricObservationReader reader) {
        this.entities = entities;
        this.reader = reader;
    }

    public EntityInterfaceRead.Page read(EntityInterfaceRead.Query query) {
        // Prove the parent entity belongs to the tenant before querying telemetry.
        entities.get(query.tenantId(), query.entityId());
        return reader.readInterfaces(query);
    }
}
