package com.platform.core.domain.provisioningprofile;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MonitoringProfileServiceTest {
    private MonitoringProfileService.MonitorTemplate icmp(){return new MonitoringProfileService.MonitorTemplate("icmp.reachability","LIVENESS","NETWORK_POLL",60_000,120_000,1,1000,"ICMP",null,new MonitoringProfileService.IcmpTemplate(4,1,1000));}
    private MonitoringProfileService.Demand demand(String multiplier){return new MonitoringProfileService.Demand("core-data",100,"sensor-spool",100,new BigDecimal("1.5"),"certified-v1",new BigDecimal(multiplier));}
    @Test void acceptsExplicitVersionedCostsWithoutInventingWeights(){assertDoesNotThrow(()->MonitoringProfileService.validate(new MonitoringProfileService.ProfileDefinition(List.of(icmp()),demand("1.20"),60_000)));}
    @Test void rejectsMissingDemand(){assertThrows(DomainException.class,()->MonitoringProfileService.validate(new MonitoringProfileService.ProfileDefinition(List.of(icmp()),null,60_000)));}
    @Test void rejectsInsufficientUncertainty(){assertThrows(DomainException.class,()->MonitoringProfileService.validate(new MonitoringProfileService.ProfileDefinition(List.of(icmp()),demand("1.19"),60_000)));}
    @Test void rejectsDuplicateMonitorIdentity(){assertThrows(DomainException.class,()->MonitoringProfileService.validate(new MonitoringProfileService.ProfileDefinition(List.of(icmp(),icmp()),demand("1.20"),60_000)));}
    @Test void rejectsUnboundedPreflightEvidence(){assertThrows(DomainException.class,()->MonitoringProfileService.validate(new MonitoringProfileService.ProfileDefinition(List.of(icmp()),demand("1.20"),0)));}
    @Test void bindsActualEndpointAndStableEntityScopedAssignmentIdentity(){
        var p=new MonitoringProfileService.ProfileSnapshot(UUID.randomUUID(),UUID.randomUUID(),3,"a".repeat(64),new MonitoringProfileService.ProfileDefinition(List.of(icmp()),demand("1.20"),60_000));
        UUID entity=UUID.randomUUID();
        var first=p.bind(entity,"192.0.2.10",null).get(0);var second=p.bind(entity,"192.0.2.10",null).get(0);
        assertEquals(first.assignmentId(),second.assignmentId());assertEquals("192.0.2.10",first.icmp().target());assertEquals("none",first.credentialProfileRef());
        assertNotEquals(first.assignmentId(),p.bind(UUID.randomUUID(),"192.0.2.10",null).get(0).assignmentId());
    }
    @Test void invalidEndpointCannotBeBound(){
        var p=new MonitoringProfileService.ProfileSnapshot(UUID.randomUUID(),UUID.randomUUID(),1,"a".repeat(64),new MonitoringProfileService.ProfileDefinition(List.of(icmp()),demand("1.20"),60_000));
        assertThrows(DomainException.class,()->p.bind(UUID.randomUUID(),"device.example",null));
    }
}
