package com.platform.core.sensorcontrol.pollgrant;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.sensorcontrol.SensorControlException;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.security.cert.X509Certificate;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
class SensorPollGrantControllerTest {
 SensorAuthorityResolver resolver;SensorBoundPollGrantService service;MockMvc mvc;
 @BeforeEach void setup() {
  resolver=mock(SensorAuthorityResolver.class);service=mock(SensorBoundPollGrantService.class);
  mvc=MockMvcBuilders.standaloneSetup(new SensorPollGrantController(resolver,service)).setControllerAdvice(new ApiExceptionHandler()).build();
 }
 @Test void certificateRequiredEvenWithBearerClaim() throws Exception {
  mvc.perform(get("/api/v1/sensor/poll-grants/"+SensorBoundPollGrantServiceTest.GRANT).header("Authorization","Bearer arbitrary"))
   .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("ERR_AUTH_CLIENT_CERT_REQUIRED"));
  verifyNoInteractions(service,resolver);
 }
 @Test void boundSnapshotNeverClaimsExecutionAdmissionOrRevealsCredential() throws Exception {
  var f=new SensorBoundPollGrantServiceTest();f.setup();
  var cert=mock(X509Certificate.class);when(resolver.resolveAuthority(cert)).thenReturn(f.authority);
  var bound=f.service.requireBoundGrant(f.authority,SensorBoundPollGrantServiceTest.GRANT);
  when(service.requireBoundGrant(f.authority,SensorBoundPollGrantServiceTest.GRANT)).thenReturn(bound);
  mvc.perform(get("/api/v1/sensor/poll-grants/"+SensorBoundPollGrantServiceTest.GRANT).requestAttr("jakarta.servlet.request.X509Certificate",new X509Certificate[]{cert}))
   .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
   .andExpect(jsonPath("$.incarnationGeneration").value(3)).andExpect(jsonPath("$.executionAdmissionAuthorized").value(false))
   .andExpect(jsonPath("$.credentialProfileRef").doesNotExist()).andExpect(jsonPath("$.credentials").doesNotExist());
 }
 @Test void unboundAndOutOfScopeAreOpaque() throws Exception {
  var f=new SensorBoundPollGrantServiceTest();var cert=mock(X509Certificate.class);
  when(resolver.resolveAuthority(cert)).thenReturn(f.authority);
  when(service.requireBoundGrant(any(),any())).thenThrow(new SensorControlException("ERR_BOUND_POLL_GRANT_UNAVAILABLE","not visible"));
  mvc.perform(get("/api/v1/sensor/poll-grants/"+SensorBoundPollGrantServiceTest.GRANT).requestAttr("jakarta.servlet.request.X509Certificate",new X509Certificate[]{cert}))
   .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
 }
}
