package com.platform.core.api;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.telemetry.read.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;
class EntityTypedEvidenceControllerTest {
    @Test void entityValidationPrecedesReadAndEmptyHistoryIsNoData() {
        var entities=mock(EntityService.class);var reader=mock(ClickHouseTypedEvidenceReader.class);var tenant=UUID.randomUUID();var entity=UUID.randomUUID();
        when(reader.read(any())).thenReturn(List.of());var from=Instant.parse("2026-12-07T00:00:00Z");
        var response=new EntityTypedEvidenceController(entities,reader).read(tenant,entity,TypedEvidenceQuery.Family.ICMP,from,from.plusSeconds(60),10);
        assertEquals("NO_DATA",response.state());var order=inOrder(entities,reader);order.verify(entities).get(tenant,entity);order.verify(reader).read(any());
    }
    @Test void contradictoryStoreIdentityNeverEscapesSelectedTenant() {
        var entities=mock(EntityService.class);var reader=mock(ClickHouseTypedEvidenceReader.class);var tenant=UUID.randomUUID();var entity=UUID.randomUUID();var from=Instant.parse("2026-12-07T00:00:00Z");
        var foreign=new com.platform.core.ingestion.typed.CanonicalTypedObservation("TYPED_EVIDENCE",1,UUID.randomUUID().toString(),"sensor-1",entity.toString(),"sequence-1",from,"icmp_observation_v1","ICMP","GOOD","COMPLETE","{}");
        when(reader.read(any())).thenReturn(List.of(foreign));
        assertThrows(DomainException.class,()->new EntityTypedEvidenceController(entities,reader).read(tenant,entity,TypedEvidenceQuery.Family.ICMP,from,from.plusSeconds(60),10));
    }
    @Test void inventoryVisibilityDoesNotGrantRawLogOrConversationAccess() {
        var entities=mock(EntityService.class);var reader=mock(ClickHouseTypedEvidenceReader.class);var controller=new EntityTypedEvidenceController(entities,reader);var from=Instant.parse("2026-12-07T00:00:00Z");
        for(var family:java.util.List.of(TypedEvidenceQuery.Family.FLOW,TypedEvidenceQuery.Family.SYSLOG)) {
            var error=assertThrows(DomainException.class,()->controller.read(UUID.randomUUID(),UUID.randomUUID(),family,from,from.plusSeconds(60),10));
            assertEquals("SCOPE_NOT_AUTHORIZED",error.getCode());
        }
        verifyNoInteractions(entities,reader);
    }
    @Test void missingEntityAndUnboundedQueriesNeverReachTelemetryStore() {
        var entities=mock(EntityService.class);var reader=mock(ClickHouseTypedEvidenceReader.class);var tenant=UUID.randomUUID();var entity=UUID.randomUUID();var controller=new EntityTypedEvidenceController(entities,reader);var from=Instant.parse("2026-12-07T00:00:00Z");
        assertThrows(DomainException.class,()->controller.read(tenant,entity,TypedEvidenceQuery.Family.FLOW,from,from.plusSeconds(86401),10));
        when(entities.get(tenant,entity)).thenThrow(new DomainException("ENTITY_NOT_FOUND","missing"));
        assertThrows(DomainException.class,()->controller.read(tenant,entity,TypedEvidenceQuery.Family.ICMP,from,from.plusSeconds(60),10));verifyNoInteractions(reader);
    }
}
