package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.credential.*;
import com.platform.core.sensorcontrol.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExistingSourceProvisioningAuthorityTest {
    final UUID tenant=UUID.randomUUID(),entity=UUID.randomUUID(),profileId=UUID.randomUUID();
    final SensorControlRepository sensors=mock(SensorControlRepository.class);
    final CredentialProfileRepository credentials=mock(CredentialProfileRepository.class);
    final ExistingSourceProvisioningAuthority authority=new ExistingSourceProvisioningAuthority(sensors,credentials);
    final ProvisioningAuthority.Selection selection=new ProvisioningAuthority.Selection(UUID.randomUUID(),1,"sensor-1",profileId.toString());
    OnboardingCandidate candidate(){return new OnboardingCandidate(UUID.randomUUID(),tenant,"NETWORK_DISCOVERY","serial:1","key",null,"192.0.2.1",entity,"PROVISIONING","NONE","device",null,null,2,Instant.now(),Instant.now());}
    void available(){
        when(sensors.lockPrincipalForShare(tenant,"sensor-1")).thenReturn(new SensorPrincipal("sensor-1",tenant,null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,true,Instant.now(),Instant.now()));
        credential("ACTIVE",Set.of("sensor-1"));
    }
    void credential(String status,Set<String> allowed){
        var profile=new CredentialProfile(profileId,tenant,"SNMP","snmp",status,1,allowed,Map.of(),"operator",Instant.now());
        when(credentials.find(tenant,profileId,CredentialProfileRepository.Lock.SHARE)).thenReturn(Optional.of(new CredentialProfileRepository.Snapshot(profile,UUID.randomUUID(),1,null)));
    }
    List<ProvisioningAuthority.Requirement> blocked(){return assertThrows(ProvisioningAuthority.Blocked.class,()->authority.inspect(candidate(),selection)).requirements();}
    @Test void actualSensorAndCredentialMetadataCannotSubstituteForMissingAuthorities(){
        available();assertEquals(List.of(ProvisioningAuthority.Requirement.ENTITLEMENT,ProvisioningAuthority.Requirement.MONITORING_PROFILE,ProvisioningAuthority.Requirement.CORE_STORAGE,ProvisioningAuthority.Requirement.SENSOR_STORAGE,ProvisioningAuthority.Requirement.SENSOR_CAPACITY,ProvisioningAuthority.Requirement.DEVICE_PREFLIGHT),blocked());
        var order=inOrder(sensors,credentials);order.verify(sensors).lockPrincipalForShare(tenant,"sensor-1");order.verify(credentials).find(tenant,profileId,CredentialProfileRepository.Lock.SHARE);
    }
    @Test void missingSensorIsActionableButNeverCrossTenantLookup(){
        available();when(sensors.lockPrincipalForShare(tenant,"sensor-1")).thenThrow(new SensorControlException(SensorControlException.ERR_SENSOR_NOT_FOUND,"missing"));
        assertTrue(blocked().contains(ProvisioningAuthority.Requirement.SENSOR_ASSIGNMENT));verifyNoInteractions(credentials);
    }
    @Test void revokedAndUnauthorizedCredentialRemainUnverified(){
        available();credential("REVOKED",Set.of("sensor-1"));assertTrue(blocked().contains(ProvisioningAuthority.Requirement.CREDENTIAL));
        credential("ACTIVE",Set.of("other"));assertTrue(blocked().contains(ProvisioningAuthority.Requirement.CREDENTIAL));
    }
    @Test void inactiveSensorCannotSupplyAnyAssignmentAuthority(){
        available();when(sensors.lockPrincipalForShare(tenant,"sensor-1")).thenReturn(new SensorPrincipal("sensor-1",tenant,null,SensorRole.NETWORK,SensorLifecycleStatus.REVOKED,true,Instant.now(),Instant.now()));
        assertTrue(blocked().contains(ProvisioningAuthority.Requirement.SENSOR_ASSIGNMENT));verifyNoInteractions(credentials);
    }
    @Test void explicitEntityScopeCannotBeAssumed(){
        available();when(sensors.lockPrincipalForShare(tenant,"sensor-1")).thenReturn(new SensorPrincipal("sensor-1",tenant,null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,false,Instant.now(),Instant.now()));
        when(sensors.listAllowedEntityIds(tenant,"sensor-1")).thenReturn(Set.of(UUID.randomUUID()));assertTrue(blocked().contains(ProvisioningAuthority.Requirement.SENSOR_ASSIGNMENT));
    }
    @Test void missingProfileCredentialCannotBecomeImplicitCredentialSuccess(){available();when(credentials.find(tenant,profileId,CredentialProfileRepository.Lock.SHARE)).thenReturn(Optional.empty());assertTrue(blocked().contains(ProvisioningAuthority.Requirement.CREDENTIAL));}
    @Test void contradictoryTenantSensorAndProfileIdentityFailClosed(){
        available();when(sensors.lockPrincipalForShare(tenant,"sensor-1")).thenReturn(new SensorPrincipal("sensor-1",UUID.randomUUID(),null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,true,Instant.now(),Instant.now()));
        assertTrue(blocked().contains(ProvisioningAuthority.Requirement.SENSOR_ASSIGNMENT));
        available();var foreign=new CredentialProfile(profileId,UUID.randomUUID(),"SNMP","snmp","ACTIVE",1,Set.of("sensor-1"),Map.of(),"operator",Instant.now());
        when(credentials.find(tenant,profileId,CredentialProfileRepository.Lock.SHARE)).thenReturn(Optional.of(new CredentialProfileRepository.Snapshot(foreign,UUID.randomUUID(),1,null)));
        assertTrue(blocked().contains(ProvisioningAuthority.Requirement.CREDENTIAL));
    }
    @Test void missingCredentialReferenceDoesNotBorrowAnotherProfile(){available();var input=new ProvisioningAuthority.Selection(selection.profileId(),1,"sensor-1",null);assertTrue(assertThrows(ProvisioningAuthority.Blocked.class,()->authority.inspect(candidate(),input)).requirements().contains(ProvisioningAuthority.Requirement.CREDENTIAL));verifyNoInteractions(credentials);}
    @Test void databaseFailureIsNotConvertedIntoAuthoritativeBlockedReceipt(){available();when(credentials.find(tenant,profileId,CredentialProfileRepository.Lock.SHARE)).thenThrow(new IllegalStateException("database unavailable"));assertThrows(IllegalStateException.class,()->authority.inspect(candidate(),selection));}
    @Test void productionAdapterCannotInstallWithoutTheMissingAuthorities(){assertEquals("PROVISIONING_AUTHORITY_UNAVAILABLE",assertThrows(DomainException.class,()->authority.install(candidate(),selection,null)).getCode());verifyNoInteractions(sensors,credentials);}
    @org.junit.jupiter.api.Test void knownIncompleteAuthorityDoesNotPoisonReceiptTransaction() throws Exception {
        var source=new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource();
        var method=ExistingSourceProvisioningAuthority.class.getMethod("inspect",OnboardingCandidate.class,ProvisioningAuthority.Selection.class);
        var rule=source.getTransactionAttribute(method,ExistingSourceProvisioningAuthority.class);
        org.junit.jupiter.api.Assertions.assertNotNull(rule);
        org.junit.jupiter.api.Assertions.assertFalse(rule.rollbackOn(new ProvisioningAuthority.Blocked(java.util.List.of(ProvisioningAuthority.Requirement.ENTITLEMENT))));
        org.junit.jupiter.api.Assertions.assertTrue(rule.rollbackOn(new IllegalStateException("database failure")));
        org.junit.jupiter.api.Assertions.assertEquals(org.springframework.transaction.TransactionDefinition.PROPAGATION_MANDATORY,rule.getPropagationBehavior());
    }
}
