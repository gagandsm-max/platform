package com.platform.core.controller;
import com.platform.core.domain.credential.*;
import com.platform.core.ingestion.authority.*;
import com.platform.core.ingestion.IngestionException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class SensorCredentialControllerTest {
 @Test void noCertificateCannotCallCredentialProvider(){
  var resolver=mock(SensorAuthorityResolver.class);var service=mock(SensorCredentialResolutionService.class);
  var result=new SensorCredentialController(resolver,service).discovery(null,new MockHttpServletRequest());
  assertEquals(401,result.getStatusCode().value());assertEquals("no-store",result.getHeaders().getCacheControl());verifyNoInteractions(resolver,service);
 }
 @Test void identityComesFromCurrentCertificateAndSecretsAreNeverCacheable(){
  var resolver=mock(SensorAuthorityResolver.class);var service=mock(SensorCredentialResolutionService.class);var cert=mock(X509Certificate.class);
  var authority=new ResolvedSensorAuthority(new SensorScope("sensor",UUID.randomUUID(),null,Set.of(),false),UUID.randomUUID(),"a".repeat(64));
  when(resolver.resolveAuthority(cert)).thenReturn(authority);
  var input=new SensorCredentialResolutionService.Request(UUID.randomUUID(),2,"192.0.2.1");
  var resolved=new SensorCredentialResolutionService.Resolved(authority.scope().tenantId(),"sensor",input.requestId(),2,UUID.randomUUID().toString(),input.target(),Instant.now().plusSeconds(1),new SnmpCredentialMaterial("2c","synthetic",null,null,null,null,null,null,null,true));
  when(service.resolveDiscovery(authority,input)).thenReturn(resolved);
  var request=new MockHttpServletRequest();request.setAttribute("jakarta.servlet.request.X509Certificate",new X509Certificate[]{cert});
  var result=new SensorCredentialController(resolver,service).discovery(input,request);
  assertEquals(200,result.getStatusCode().value());assertSame(resolved,result.getBody());assertEquals("no-store",result.getHeaders().getCacheControl());assertEquals("no-cache",result.getHeaders().getFirst("Pragma"));verify(resolver).resolveAuthority(cert);verify(service).resolveDiscovery(authority,input);
 }
 @Test void revokedCertificatePreservesTypedRefusal(){
  var resolver=mock(SensorAuthorityResolver.class);var service=mock(SensorCredentialResolutionService.class);var cert=mock(X509Certificate.class);
  when(resolver.resolveAuthority(cert)).thenThrow(new IngestionException(HttpStatus.FORBIDDEN,"ERR_AUTH_SENSOR_REVOKED","refused"));
  var request=new MockHttpServletRequest();request.setAttribute("jakarta.servlet.request.X509Certificate",new X509Certificate[]{cert});
  assertEquals(403,new SensorCredentialController(resolver,service).discovery(null,request).getStatusCode().value());verifyNoInteractions(service);
 }
}
