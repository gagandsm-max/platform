package com.platform.core.api;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.onboarding.AsyncBulkOnboardingService;
import com.platform.core.domain.onboarding.AsyncBulkOnboardingService.*;
import com.platform.core.security.authorization.*;
import com.platform.core.security.http.PlatformAuthenticationToken;
import org.junit.jupiter.api.*;
import org.springframework.security.core.context.SecurityContextHolder;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** HTTP accounting only; service/database/authorization execution is qualified separately. */
class AsyncBulkOnboardingControllerTest {
    final UUID tenant=UUID.randomUUID(),id=UUID.randomUUID(),correlation=UUID.randomUUID();
    final AsyncBulkOnboardingService service=mock(AsyncBulkOnboardingService.class);
    final AsyncBulkOnboardingController controller=new AsyncBulkOnboardingController(service);
    final PlatformAuthenticationToken token=mock(PlatformAuthenticationToken.class);
    final PrincipalContext actor=new PrincipalContext("reviewer",AuthenticationState.AUTHENTICATED,Set.of(tenant),Set.of());
    final Request input=new Request(List.of(new Candidate(UUID.randomUUID(),1)),"REJECT","Explicit review",null);
    @BeforeEach void authenticate(){when(token.principalContext()).thenReturn(actor);SecurityContextHolder.getContext().setAuthentication(token);}
    @AfterEach void clear(){SecurityContextHolder.clearContext();}
    Status status(String state,boolean cancel){return new Status(id,2,state,correlation.toString(),"/api/v1/tenants/"+tenant+"/operations/"+id,cancel,1,"SUCCEEDED".equals(state)?1:0,0,0,null,List.of());}
    @Test void newAdmissionReturnsQueued202LocationVersionAndNoStore(){
        var queued=status("QUEUED",false);when(service.submit(tenant,input,"key",token)).thenReturn(queued);
        var response=controller.submit(tenant,input,"key");assertEquals(202,response.getStatusCode().value());assertEquals(queued.statusUrl(),response.getHeaders().getLocation().toString());assertEquals("\"2\"",response.getHeaders().getETag());assertEquals("no-store",response.getHeaders().getCacheControl());
    }
    @Test void terminalReplayIsStatus200RatherThanNewAsyncAdmission(){
        var completed=status("SUCCEEDED",false);when(service.submit(tenant,input,"key",token)).thenReturn(completed);
        var response=controller.submit(tenant,input,"key");assertEquals(200,response.getStatusCode().value());assertSame(completed,response.getBody());
    }
    @Test void statusReadUsesAuthenticatedActorAndCannotBeCached(){
        when(service.get(tenant,id,actor)).thenReturn(status("RUNNING",false));var response=controller.get(tenant,id);
        assertEquals(200,response.getStatusCode().value());assertEquals("no-store",response.getHeaders().getCacheControl());verify(service).get(tenant,id,actor);
    }
    @Test void cancelRequestIsAcceptedUntilExecutorConfirmation(){
        var cancel=new Cancel("Stop pending");when(service.cancel(tenant,id,2,"cancel-key",cancel,actor)).thenReturn(status("RUNNING",true),status("CANCELLED",true));
        assertEquals(202,controller.cancel(tenant,id,cancel,"cancel-key","\"2\"").getStatusCode().value());
        assertEquals(200,controller.cancel(tenant,id,cancel,"cancel-key","\"2\"").getStatusCode().value());
    }
    @Test void malformedCancelRevisionNeverReachesService(){
        for(String match:Arrays.asList(null,"*","2","W/\"2\"","\"0\""))assertEquals("STALE_VERSION",assertThrows(DomainException.class,()->controller.cancel(tenant,id,new Cancel("Stop"),"key",match)).getCode());verifyNoInteractions(service);
    }
    @Test void operationWireUsesGovernedVersionAndCorrelationFields()throws Exception{
        var body=new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(status("QUEUED",false));
        assertEquals(2,body.get("version").asInt());assertFalse(body.has("revision"));assertEquals(correlation.toString(),body.get("correlation_id").asText());
    }

}
