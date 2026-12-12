package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.*;
import com.platform.core.domain.licensing.EntitlementAdmissionService;
import com.platform.core.domain.provisioningprofile.*;
import com.platform.core.persistence.EntityManagementEndpointRepository;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Composition unit tests. Real PostgreSQL rollback/concurrency remain separate obligations. */
class ProductionProvisioningAuthorityTest {
    final UUID tenant=UUID.randomUUID(),entity=UUID.randomUUID(),profileId=UUID.randomUUID();
    final Instant start=Instant.parse("2026-12-08T00:00:00Z");
    final AtomicReference<Instant> clock=new AtomicReference<>(start);
    final MonitoringProfileService profiles=mock(MonitoringProfileService.class);
    final ProvisioningCapacityService capacity=mock(ProvisioningCapacityService.class);
    final ProvisioningDevicePreflightService device=mock(ProvisioningDevicePreflightService.class);
    final ProvisioningAssignmentInstaller installer=mock(ProvisioningAssignmentInstaller.class);
    final EntitlementAdmissionService licensing=mock(EntitlementAdmissionService.class);
    final CoreProvisioningResourceProbe probe=mock(CoreProvisioningResourceProbe.class);
    final EntityManagementEndpointRepository endpoints=mock(EntityManagementEndpointRepository.class);
    final NamedParameterJdbcTemplate jdbc=mock(NamedParameterJdbcTemplate.class);
    final ProductionProvisioningAuthority service=new ProductionProvisioningAuthority(profiles,capacity,device,installer,licensing,probe,endpoints,jdbc);
    final ProvisioningAuthority.Selection selection=new ProvisioningAuthority.Selection(profileId,1,"sensor",null);
    OnboardingCandidate candidate(){return new OnboardingCandidate(UUID.randomUUID(),tenant,"DISCOVERY","source","key",UUID.randomUUID(),"192.0.2.1",entity,"PROVISIONING","NONE",null,null,null,2,start,start);}
    MonitoringProfileService.ProfileSnapshot profile(String digest){
        var monitor=new MonitoringProfileService.MonitorTemplate("icmp","LIVENESS","NETWORK_POLL",60000,60000,1,1000,"ICMP",null,new MonitoringProfileService.IcmpTemplate(4,1,1000));
        var demand=new MonitoringProfileService.Demand("core",100,"sensor-volume",100,BigDecimal.ONE,"test-cost-model",new BigDecimal("1.20"));
        return new MonitoringProfileService.ProfileSnapshot(tenant,profileId,1,digest,new MonitoringProfileService.ProfileDefinition(List.of(monitor),demand,60000));
    }
    final ProvisioningDevicePreflightService.Verified proof=new ProvisioningDevicePreflightService.Verified(2,3,"discovery-receipt",start.plusSeconds(60));
    EntitlementAdmissionService.Admission admission(String deploymentHash,String tenantHash){return new EntitlementAdmissionService.Admission(UUID.randomUUID(),tenant,entity,"test-module","test-meter",deploymentHash,tenantHash,start.plusSeconds(40));}
    @BeforeEach void setup(){
        TransactionSynchronizationManager.initSynchronization();
        var profile=profile("profile-digest");
        when(profiles.lockedProfile(tenant,profileId,1)).thenReturn(profile);
        var endpoint=new EntityManagementEndpoint(UUID.randomUUID(),tenant,entity,ManagementEndpointAddressType.IPV4,"192.0.2.1",ManagementEndpointState.ACTIVE,ManagementEndpointSource.PROVISIONING,true,"reviewer",start,"reviewer",start);
        when(endpoints.findActivePrimary(tenant,entity)).thenReturn(Optional.of(endpoint));
        when(endpoints.findByTenantEntityAndIdForShare(tenant,entity,endpoint.endpointId())).thenReturn(Optional.of(endpoint));
        when(jdbc.queryForObject(eq("SELECT clock_timestamp()"),anyMap(),eq(Timestamp.class))).thenAnswer(call->Timestamp.from(clock.get()));
        when(device.require(any(),eq(selection),anyList(),eq(profile.maximumPreflightAge()),any())).thenReturn(proof);
        var commercial=admission("deployment-grant","tenant-grant");
        when(licensing.inspectForProfile(tenant,entity,profileId,1)).thenReturn(commercial);
        when(licensing.reserve(eq(commercial),anyString(),eq("provisioning-activation"))).thenReturn(new EntitlementAdmissionService.Reservation(UUID.randomUUID(),commercial,false));
        when(capacity.preview(tenant,entity,"sensor",profile,"provisioning-preflight")).thenReturn(new ProvisioningCapacityService.CapacityReservation("capacity-proof",start.plusSeconds(50)));
    }
    @AfterEach void cleanup(){if(TransactionSynchronizationManager.isSynchronizationActive())TransactionSynchronizationManager.clearSynchronization();}
    @Test void unavailableProfileBlocksBeforeTechnicalOrCommercialReservation(){
        when(profiles.lockedProfile(tenant,profileId,1)).thenThrow(new DomainException("PROFILE_UNAVAILABLE","missing"));
        assertEquals(List.of(ProvisioningAuthority.Requirement.MONITORING_PROFILE),assertThrows(ProvisioningAuthority.Blocked.class,()->service.inspect(candidate(),selection)).requirements());
        verifyNoInteractions(device,licensing,probe,capacity,installer);
    }
    @Test void integrityFailureIsNotDowngradedToMissingProfile(){
        var failure=new DomainException("PROFILE_INTEGRITY_FAILED","digest");when(profiles.lockedProfile(tenant,profileId,1)).thenThrow(failure);
        assertSame(failure,assertThrows(DomainException.class,()->service.inspect(candidate(),selection)));verifyNoInteractions(device,licensing,capacity);
    }
    @Test void missingEndpointCannotBecomeDeviceSuccess(){when(endpoints.findActivePrimary(tenant,entity)).thenReturn(Optional.empty());assertEquals(List.of(ProvisioningAuthority.Requirement.DEVICE_PREFLIGHT),assertThrows(ProvisioningAuthority.Blocked.class,()->service.inspect(candidate(),selection)).requirements());verifyNoInteractions(device,licensing,capacity);}
    @Test void unverifiedDeviceNeverReachesReservations(){var denied=new ProvisioningAuthority.Blocked(List.of(ProvisioningAuthority.Requirement.DEVICE_PREFLIGHT));when(device.require(any(),any(),anyList(),any(),any())).thenThrow(denied);assertSame(denied,assertThrows(ProvisioningAuthority.Blocked.class,()->service.inspect(candidate(),selection)));verifyNoInteractions(licensing,probe,capacity,installer);}
    @Test void missingEntitlementLeavesCapacityAndAssignmentsUntouched(){when(licensing.inspectForProfile(tenant,entity,profileId,1)).thenThrow(new DomainException("LICENCE_PROFILE_UNBOUND","missing binding"));assertEquals(List.of(ProvisioningAuthority.Requirement.ENTITLEMENT),assertThrows(ProvisioningAuthority.Blocked.class,()->service.inspect(candidate(),selection)).requirements());verifyNoInteractions(probe,capacity,installer);verify(licensing,never()).reserve(any(),anyString(),anyString());}
    @Test void capacityDenialDuringInspectionDoesNotReserveLicenceOrCapacity(){when(capacity.preview(any(),any(),anyString(),any(),anyString())).thenThrow(new DomainException("CAPACITY_OBSERVATION_UNAVAILABLE","stale"));assertEquals(List.of(ProvisioningAuthority.Requirement.SENSOR_CAPACITY),assertThrows(ProvisioningAuthority.Blocked.class,()->service.inspect(candidate(),selection)).requirements());verify(capacity,never()).reserve(any(),any(),anyString(),any(),anyString());verify(licensing,never()).reserve(any(),anyString(),anyString());verifyNoInteractions(installer);}
    @Test void inspectionBindsEveryRequirementToTheShortestRealAuthorityBound(){var result=service.inspect(candidate(),selection);assertEquals(3,result.generation());assertEquals(8,result.evidence().size());assertTrue(result.evidence().stream().allMatch(e->tenant.equals(e.tenantId())&&entity.equals(e.entityId())&&start.plusSeconds(40).equals(e.validUntil())));assertTrue(result.evidence().stream().anyMatch(e->e.requirement()==ProvisioningAuthority.Requirement.ENTITLEMENT&&e.reference().equals("grants:deployment-grant:tenant-grant")));verify(capacity,never()).reserve(any(),any(),anyString(),any(),anyString());verifyNoInteractions(installer);}
    @Test void profileDigestDriftRejectsBeforeInstalling(){var c=candidate();var reservation=service.inspect(c,selection);when(profiles.lockedProfile(tenant,profileId,1)).thenReturn(profile("changed-digest"));assertEquals("PREFLIGHT_PROFILE_CHANGED",assertThrows(DomainException.class,()->service.install(c,selection,reservation)).getCode());verifyNoInteractions(installer);verify(licensing,never()).reserve(any(),anyString(),anyString());}
    @Test void effectiveGrantDriftRejectsBeforeEitherReservation(){var c=candidate();var reservation=service.inspect(c,selection);when(licensing.inspectForProfile(tenant,entity,profileId,1)).thenReturn(admission("replacement","tenant-grant"));assertEquals("LICENCE_GRANT_REPLACED",assertThrows(DomainException.class,()->service.install(c,selection,reservation)).getCode());verify(licensing,never()).reserve(any(),anyString(),anyString());verify(capacity,never()).reserve(any(),any(),anyString(),any(),anyString());verifyNoInteractions(installer);}
    @Test void changedSensorGenerationRejectsBeforeReservations(){var c=candidate();var reservation=service.inspect(c,selection);when(device.require(any(),any(),anyList(),any(),any())).thenReturn(new ProvisioningDevicePreflightService.Verified(3,4,"new-receipt",start.plusSeconds(60)));assertEquals("STALE_VERSION",assertThrows(DomainException.class,()->service.install(c,selection,reservation)).getCode());verify(licensing,never()).reserve(any(),anyString(),anyString());verifyNoInteractions(installer);}
    @Test void successfulInstallReservesThenInstallsBeforeActivatingBothAuthorities(){var c=candidate();var reservation=service.inspect(c,selection);service.install(c,selection,reservation);var order=inOrder(licensing,capacity,installer);order.verify(licensing).reserve(any(),eq(c.candidateId()+":"+c.revision()),eq("provisioning-activation"));order.verify(capacity).reserve(eq(tenant),eq(entity),eq("sensor"),any(),eq("provisioning-activation"));order.verify(installer).install(eq(c),eq(selection),eq(proof),anyList());order.verify(capacity).activate(tenant,entity,"provisioning-activation");order.verify(licensing).activate(any(),eq("provisioning-activation"));assertEquals(1,TransactionSynchronizationManager.getSynchronizations().size());assertDoesNotThrow(()->TransactionSynchronizationManager.getSynchronizations().getFirst().beforeCommit(false));}
    @Test void installerFailurePropagatesWithoutActivatingEitherReservation(){var c=candidate();var reservation=service.inspect(c,selection);var failure=new DomainException("PREFLIGHT_ASSIGNMENT_UNVERIFIED","failed install");doThrow(failure).when(installer).install(any(),any(),any(),anyList());assertSame(failure,assertThrows(DomainException.class,()->service.install(c,selection,reservation)));verify(capacity,never()).activate(any(),any(),anyString());verify(licensing,never()).activate(any(),anyString());assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());}
    @Test void expiryAfterInstallationFailsBeforeCommit(){var c=candidate();var reservation=service.inspect(c,selection);service.install(c,selection,reservation);clock.set(start.plusSeconds(40));assertEquals("PREFLIGHT_AUTHORITY_EXPIRED",assertThrows(DomainException.class,()->TransactionSynchronizationManager.getSynchronizations().getFirst().beforeCommit(false)).getCode());}
    @Test void onlyMissingTrustIsDeferredUntilDurablePreflight(){doThrow(new DomainException("LICENCE_TRUST_UNAVAILABLE","not provisioned")).when(licensing).lockAuthority();assertDoesNotThrow(service::beforeTenantLock);var failure=new DomainException("LICENCE_IDENTITY_CONFLICT","contradiction");doThrow(failure).when(licensing).lockAuthority();assertSame(failure,assertThrows(DomainException.class,service::beforeTenantLock));}
    @Test void licenceReservationFailurePropagatesBeforeTechnicalReservation(){var c=candidate();var reservation=service.inspect(c,selection);var failure=new DomainException("LICENCE_LIMIT_REACHED","concurrent final slot");when(licensing.reserve(any(),anyString(),anyString())).thenThrow(failure);assertSame(failure,assertThrows(DomainException.class,()->service.install(c,selection,reservation)));verify(capacity,never()).reserve(any(),any(),anyString(),any(),anyString());verifyNoInteractions(installer);}
    @Test void technicalReservationFailurePropagatesForParentTransactionRollback(){var c=candidate();var reservation=service.inspect(c,selection);var failure=new DomainException("CAPACITY_STORAGE_GUARDED","capacity changed");when(capacity.reserve(any(),any(),anyString(),any(),anyString())).thenThrow(failure);assertSame(failure,assertThrows(DomainException.class,()->service.install(c,selection,reservation)));verifyNoInteractions(installer);verify(licensing,never()).activate(any(),anyString());verify(capacity,never()).activate(any(),any(),anyString());}
}
