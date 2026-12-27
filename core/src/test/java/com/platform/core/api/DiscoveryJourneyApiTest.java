package com.platform.core.api;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.discovery.*;
import com.platform.core.security.authorization.*;
import com.platform.core.security.http.PlatformAuthenticationToken;
import com.platform.core.security.identity.ResolvedAuthenticatedIdentity;
import org.junit.jupiter.api.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.time.Instant;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
class DiscoveryJourneyApiTest {
    final UUID tenant=UUID.randomUUID(), id=UUID.randomUUID();
    DiscoveryService service=mock(DiscoveryService.class);
    com.platform.core.sensorcontrol.DiscoveryPlacementService placement=mock(com.platform.core.sensorcontrol.DiscoveryPlacementService.class);
    MockMvc mvc;
    @BeforeEach void setup() {
        mvc=MockMvcBuilders.standaloneSetup(new DiscoveryController(service, placement)).setControllerAdvice(new ApiExceptionHandler()).build();
        var principal=new PrincipalContext("authenticated-operator",AuthenticationState.AUTHENTICATED,Set.of(tenant),Set.of());
        SecurityContextHolder.getContext().setAuthentication(new PlatformAuthenticationToken(mock(ResolvedAuthenticatedIdentity.class),principal));
        when(service.createDiscovery(any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any()))
            .thenReturn(new DiscoveryRequest(id,tenant,"scan",DiscoveryStatus.PENDING,"corr","key",null,null,null,List.of(DiscoveryMethod.ICMP),null,161,1000,0,"authenticated-operator",Instant.now(),null,null,Map.of(),null));
    }
    @AfterEach void cleanup(){ SecurityContextHolder.clearContext(); }
    @Test void canonicalRequestIsAcceptedUsingAuthenticatedActor() throws Exception {
        when(placement.placePendingRequest(tenant,id)).thenAnswer(invocation ->
            new DiscoveryRequest(id,tenant,"scan",DiscoveryStatus.ASSIGNED,"corr","key",null,null,"sensor-a",List.of(DiscoveryMethod.ICMP),null,161,1000,0,"authenticated-operator",Instant.now(),null,null,Map.of(),null));
        mvc.perform(post("/api/v1/tenants/"+tenant+"/discovery/requests").contentType("application/json")
            .header("Idempotency-Key","key").content("{\"name\":\"scan\",\"targets\":[\"192.0.2.1\"],\"requestedMethods\":[\"ICMP\"],\"createdBy\":\"spoofed\"}"))
            .andExpect(status().isAccepted()).andExpect(jsonPath("$.assignedSensorId").value("sensor-a"));
        verify(service).createDiscovery(eq(tenant),eq("scan"),any(),any(),any(),any(),any(),any(),any(),any(),eq("key"),any(),eq("authenticated-operator"));
    }
    @Test void unavailablePlacementRemainsPendingWithExplicitReason() throws Exception {
        when(placement.placePendingRequest(tenant,id)).thenThrow(new com.platform.core.sensorcontrol.SensorControlException("ERR_NO_ELIGIBLE_SENSOR","none"));
        when(service.recordPlacementDeferred(tenant,id,"ERR_NO_ELIGIBLE_SENSOR")).thenReturn(
            new DiscoveryRequest(id,tenant,"scan",DiscoveryStatus.PENDING,"corr","key",null,null,null,List.of(DiscoveryMethod.ICMP),null,161,1000,0,"authenticated-operator",Instant.now(),null,null,Map.of(),"ERR_NO_ELIGIBLE_SENSOR"));
        mvc.perform(post("/api/v1/tenants/"+tenant+"/discovery/requests").contentType("application/json")
            .header("Idempotency-Key","key").content("{\"name\":\"scan\",\"targets\":[\"192.0.2.1\"],\"requestedMethods\":[\"ICMP\"]}"))
            .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("PENDING"))
            .andExpect(jsonPath("$.failureReason").value("ERR_NO_ELIGIBLE_SENSOR"));
    }
    @Test void canonicalRequestWithoutPlatformPrincipalDoesNotCreateOrPlace() throws Exception {
        SecurityContextHolder.clearContext();
        mvc.perform(post("/api/v1/tenants/"+tenant+"/discovery/requests").contentType("application/json")
            .header("Idempotency-Key","key").content("{\"name\":\"scan\",\"targets\":[\"192.0.2.1\"],\"requestedMethods\":[\"ICMP\"]}"))
            .andExpect(status().isUnauthorized());
        verifyNoInteractions(service,placement);
    }
    @Test void concurrentPlacementConflictReadsCurrentAssignment() throws Exception {
        when(placement.placePendingRequest(tenant,id)).thenThrow(new com.platform.core.sensorcontrol.SensorControlException("ERR_DISCOVERY_PLACEMENT_CONFLICT","concurrent placement"));
        when(service.getRequest(tenant,id)).thenReturn(new DiscoveryRequest(id,tenant,"scan",DiscoveryStatus.ASSIGNED,"corr","key",null,null,"sensor-b",List.of(DiscoveryMethod.ICMP),null,161,1000,0,"authenticated-operator",Instant.now(),null,null,Map.of(),null));
        mvc.perform(post("/api/v1/tenants/"+tenant+"/discovery/requests").contentType("application/json")
            .header("Idempotency-Key","key").content("{\"name\":\"scan\",\"targets\":[\"192.0.2.1\"],\"requestedMethods\":[\"ICMP\"]}"))
            .andExpect(status().isAccepted()).andExpect(jsonPath("$.assignedSensorId").value("sensor-b"));
    }
    @Test void canonicalRequestRequiresIdempotencyHeader() throws Exception {
        mvc.perform(post("/api/v1/tenants/"+tenant+"/discovery/requests").contentType("application/json")
            .content("{\"name\":\"scan\",\"targets\":[\"192.0.2.1\"],\"requestedMethods\":[\"ICMP\"]}"))
            .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
    @Test void canonicalRequestRequiresExplicitProtocolsBeforeWrite() throws Exception {
        mvc.perform(post("/api/v1/tenants/"+tenant+"/discovery/requests").contentType("application/json").header("Idempotency-Key","key")
            .content("{\"name\":\"scan\",\"targets\":[\"192.0.2.1\"]}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        verifyNoInteractions(service,placement);
    }
    @Test void reasonBearingCancelUsesAuthenticatedActor() throws Exception {
        when(service.cancelRequest(tenant,id,"Stop scan","authenticated-operator")).thenReturn(new DiscoveryRequest(id,tenant,"scan",DiscoveryStatus.CANCELLED,"corr","key",null,null,null,List.of(DiscoveryMethod.ICMP),null,161,1000,0,"authenticated-operator",Instant.now(),null,Instant.now(),Map.of(),"Stop scan"));
        mvc.perform(post("/api/v1/tenants/"+tenant+"/discovery/"+id+"/cancel").contentType("application/json").content("{\"reason\":\"Stop scan\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.failureReason").value("Stop scan"));
        verify(service).cancelRequest(tenant,id,"Stop scan","authenticated-operator");
    }
}
