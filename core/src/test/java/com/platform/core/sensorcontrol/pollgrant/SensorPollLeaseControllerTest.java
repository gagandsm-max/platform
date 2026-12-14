package com.platform.core.sensorcontrol.pollgrant;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.domain.credential.RecurringCredentialResolutionService;
import com.platform.core.sensorcontrol.SensorControlException;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.security.cert.X509Certificate;
import java.util.UUID;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
class SensorPollLeaseControllerTest {
 SensorAuthorityResolver resolver=mock(SensorAuthorityResolver.class);SensorPollExecutionService service=mock(SensorPollExecutionService.class);RecurringCredentialResolutionService credentials=mock(RecurringCredentialResolutionService.class);MockMvc mvc;
 @BeforeEach void setup(){mvc=MockMvcBuilders.standaloneSetup(new SensorPollLeaseController(resolver,service,credentials)).setControllerAdvice(new ApiExceptionHandler()).build();}
 @Test void bearerCannotClaimWithoutEnrolledCertificate()throws Exception{mvc.perform(post("/api/v1/sensor/poll-leases:claim").contentType("application/json").content("{}").header("Authorization","Bearer client-claim")).andExpect(status().isUnauthorized()).andExpect(header().string("Cache-Control","no-store"));verifyNoInteractions(service,credentials,resolver);}
 @Test void credentialDeliveryRequiresAuthenticatedLease()throws Exception{mvc.perform(post("/api/v1/sensor/poll-leases/"+UUID.randomUUID()+":credentials").contentType("application/json").content("{}")).andExpect(status().isUnauthorized());verifyNoInteractions(credentials,service);}
 @Test void contentionIsNonAdmissionConflict()throws Exception{var f=new SensorBoundPollGrantServiceTest();var cert=mock(X509Certificate.class);when(resolver.resolveAuthority(cert)).thenReturn(f.authority);when(service.claim(any(),any())).thenThrow(new SensorControlException("ERR_POLL_LEASE_BUSY","busy"));mvc.perform(post("/api/v1/sensor/poll-leases:claim").requestAttr("jakarta.servlet.request.X509Certificate",new X509Certificate[]{cert}).contentType("application/json").content("{}")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ERR_POLL_LEASE_BUSY")).andExpect(jsonPath("$.token").doesNotExist());}
 @Test void invalidProofIsNeverReflectedInResponse()throws Exception{var f=new SensorBoundPollGrantServiceTest();var cert=mock(X509Certificate.class);when(resolver.resolveAuthority(cert)).thenReturn(f.authority);when(service.renew(any(),any(),any())).thenThrow(new SensorControlException("ERR_POLL_LEASE_UNAVAILABLE","unavailable"));mvc.perform(post("/api/v1/sensor/poll-leases/"+UUID.randomUUID()+":renew").requestAttr("jakarta.servlet.request.X509Certificate",new X509Certificate[]{cert}).contentType("application/json").content("{\"ownerId\":\""+UUID.randomUUID()+"\",\"token\":\""+UUID.randomUUID()+"\"}")).andExpect(status().isForbidden()).andExpect(jsonPath("$.token").doesNotExist());}
}
