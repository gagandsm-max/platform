package com.platform.core.domain.credential;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.security.authorization.*;
import com.platform.core.sensorcontrol.*;
import org.junit.jupiter.api.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class CredentialProfileServiceTest {
 final UUID tenant=UUID.randomUUID(),id=UUID.randomUUID();
 final CredentialProfileRepository repository=mock(CredentialProfileRepository.class);
 final CredentialCipher cipher=mock(CredentialCipher.class);
 final SensorControlRepository sensors=mock(SensorControlRepository.class);
 final CredentialProfileService service=new CredentialProfileService(repository,cipher,sensors,new ObjectMapper());
 PrincipalContext actor(Permission permission){return new PrincipalContext("operator",AuthenticationState.AUTHENTICATED,Set.of(tenant),Set.of(new PermissionGrant(tenant,permission,ResourceScope.tenantWide(ResourceType.CREDENTIAL))));}
 SnmpCredentialMaterial material(){return new SnmpCredentialMaterial("3",null,"operator","AUTH_PRIV","SHA256","synthetic-auth-secret","AES","synthetic-priv-secret",null,false);}
 CredentialProfile profile(){return new CredentialProfile(id,tenant,"SNMP","router","ACTIVE",1,Set.of("sensor"),material().publicParameters(),"operator",Instant.now());}
 @Test void useDoesNotGrantEditOrReveal(){
  assertThrows(DomainException.class,()->service.create(actor(PlatformPermissions.CREDENTIAL_USE),tenant,new CredentialProfileService.Write("router",Set.of("sensor"),material())));
  service.authorize(actor(PlatformPermissions.CREDENTIAL_USE),tenant,id,PlatformPermissions.CREDENTIAL_USE);
  assertThrows(DomainException.class,()->service.authorize(actor(PlatformPermissions.CREDENTIAL_USE),tenant,id,PlatformPermissions.CREDENTIAL_REVEAL));
  verifyNoInteractions(repository,cipher,sensors);
 }
 @Test void crossTenantAndNamedScopeDoNotBecomeTenantWide(){
  assertThrows(DomainException.class,()->service.get(actor(PlatformPermissions.CREDENTIAL_USE),UUID.randomUUID(),id));
  var named=new PrincipalContext("operator",AuthenticationState.AUTHENTICATED,Set.of(tenant),Set.of(new PermissionGrant(tenant,PlatformPermissions.CREDENTIAL_EDIT,ResourceScope.named(ResourceType.CREDENTIAL,Set.of(id)))));
  assertThrows(DomainException.class,()->service.create(named,tenant,new CredentialProfileService.Write("router",Set.of("sensor"),material())));verifyNoInteractions(repository);
 }
 @Test void createEncryptsAndAuditsWithoutReturningSecrets()throws Exception{
  when(sensors.lockPrincipalForShare(tenant,"sensor")).thenReturn(new SensorPrincipal("sensor",tenant,null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,false,Instant.now(),Instant.now()));
  when(cipher.encrypt(eq(tenant),any(),eq(1L),any())).thenReturn(new CredentialCipher.Sealed("a".repeat(64),new byte[12],new byte[32]));
  var profile=service.create(actor(PlatformPermissions.CREDENTIAL_EDIT),tenant,new CredentialProfileService.Write("router",Set.of("sensor"),material()));
  String body=new ObjectMapper().findAndRegisterModules().writeValueAsString(profile);assertFalse(body.contains("synthetic-auth"));assertFalse(body.contains("synthetic-priv"));assertFalse(body.contains("authSecret"));
  verify(repository).create(eq(profile),any(),any());verify(repository).audit(eq(profile),eq("CREATE"),eq("operator"),anyString(),any());
 }
 @Test void staleRotationAndRevokedUseFailClosed(){
  var profile=profile();when(repository.find(tenant,id,CredentialProfileRepository.Lock.UPDATE)).thenReturn(Optional.of(new CredentialProfileRepository.Snapshot(profile,UUID.randomUUID(),1,new CredentialCipher.Sealed("a",new byte[12],new byte[32]))));
  // Revocation is conditional on a quoted API revision and the held DB row revision.
  assertEquals("CREDENTIAL_REVISION_CONFLICT",assertThrows(DomainException.class,()->service.revoke(actor(PlatformPermissions.CREDENTIAL_EDIT),tenant,id,2)).getCode());
  verify(repository,never()).revoke(any(),any());
  var revoked=new CredentialProfile(id,tenant,"SNMP","router","REVOKED",2,Set.of("sensor"),Map.of(),"operator",Instant.now());
  when(repository.find(tenant,id,CredentialProfileRepository.Lock.NONE)).thenReturn(Optional.of(new CredentialProfileRepository.Snapshot(revoked,UUID.randomUUID(),1,new CredentialCipher.Sealed("a",new byte[12],new byte[32]))));
  assertThrows(DomainException.class,()->service.authorizeReferenceForUse(actor(PlatformPermissions.CREDENTIAL_USE),tenant,id.toString()));
 }
 @Test void nullSensorScopeIsValidationFailureBeforePersistence(){
  var ids=new HashSet<String>();ids.add(null);
  assertEquals("VALIDATION_FAILED",assertThrows(DomainException.class,()->service.create(actor(PlatformPermissions.CREDENTIAL_EDIT),tenant,new CredentialProfileService.Write("router",ids,material()))).getCode());verifyNoInteractions(repository,cipher,sensors);
 }
 @Test void legacyModesRequireExplicitAcknowledgment(){
  assertThrows(DomainException.class,()->new SnmpCredentialMaterial("2c","synthetic",null,null,null,null,null,null,null,false).validate());
  new SnmpCredentialMaterial("2c","synthetic",null,null,null,null,null,null,null,true).validate();material().validate();
  assertThrows(DomainException.class,()->new SnmpCredentialMaterial("3",null,"user","AUTH_PRIV","SHA1","synthetic-auth","AES","synthetic-privacy",null,false).validate());
 }
}
