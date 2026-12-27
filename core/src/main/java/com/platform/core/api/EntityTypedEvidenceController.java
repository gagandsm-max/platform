package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.ingestion.typed.CanonicalTypedObservation;
import com.platform.core.telemetry.read.ClickHouseTypedEvidenceReader;
import com.platform.core.telemetry.read.TypedEvidenceQuery;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Historical typed evidence; empty/failed collection never implies device-down. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/entities/{entityId}/typed-evidence")
public class EntityTypedEvidenceController {
    private final EntityService entities;
    private final ClickHouseTypedEvidenceReader reader;
    public EntityTypedEvidenceController(EntityService entities,ClickHouseTypedEvidenceReader reader){this.entities=entities;this.reader=reader;}
    public record EvidenceResponse(UUID tenantId,UUID entityId,String family,Instant from,Instant to,int limit,String state,List<CanonicalTypedObservation> observations) {}
    @GetMapping public EvidenceResponse read(@PathVariable UUID tenantId,@PathVariable UUID entityId,@RequestParam TypedEvidenceQuery.Family family,
            @RequestParam Instant from,@RequestParam Instant to,@RequestParam(defaultValue="50") int limit) {
        TypedEvidenceQuery query;
        try {query=new TypedEvidenceQuery(tenantId,entityId,family,from,to,limit);}
        catch(IllegalArgumentException|NullPointerException ex){throw new DomainException("VALIDATION_FAILED","Typed evidence requires family, a positive time window <=24h and limit 1..100");}
        // Generic inventory visibility cannot grant access to raw conversations or logs.
        // Flow's distinct flow.read contract and raw-Syslog read authority require their governed bindings.
        if (family != TypedEvidenceQuery.Family.ICMP)
            throw new DomainException("SCOPE_NOT_AUTHORIZED","Raw Flow/Syslog evidence is not enabled by entity.read");
        entities.get(tenantId,entityId);
        var observations=reader.read(query);
        if(observations==null || observations.size()>limit || observations.stream().anyMatch(row->row==null || !tenantId.toString().equals(row.tenantId()) || !entityId.toString().equals(row.entityId())))
            throw new DomainException("DATA_INTEGRITY_ERROR","Telemetry store returned inconsistent typed evidence");
        return new EvidenceResponse(tenantId,entityId,family.name(),from,to,limit,observations.isEmpty()?"NO_DATA":"OBSERVED",List.copyOf(observations));
    }
}
