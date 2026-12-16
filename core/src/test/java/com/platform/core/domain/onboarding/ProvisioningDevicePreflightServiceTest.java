package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import com.platform.core.sensorcontrol.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProvisioningDevicePreflightServiceTest {
    final UUID tenant=UUID.randomUUID(),entity=UUID.randomUUID();
    final Instant now=Instant.parse("2026-12-08T00:00:00Z");
    final String credential=UUID.randomUUID().toString();
    final Duration age=Duration.ofSeconds(60);
    OnboardingCandidate candidate(){return new OnboardingCandidate(UUID.randomUUID(),tenant,"DISCOVERY","ref","key",UUID.randomUUID(),"192.0.2.1",entity,"PROVISIONING","NONE",null,null,null,2,now,now);}
    ProvisioningAuthority.Selection selection(){return new ProvisioningAuthority.Selection(UUID.randomUUID(),1,"sensor",credential);}
    SensorPrincipal sensor(UUID t,SensorRole role,SensorLifecycleStatus status){return new SensorPrincipal("sensor",t,null,role,status,true,now.minusSeconds(90),now.minusSeconds(90));}
    ProvisioningDevicePreflightService.ProtocolProof proof(String protocol,Instant observed,Instant claimed,String ref){return new ProvisioningDevicePreflightService.ProtocolProof(protocol,observed,claimed,ref);}
    @Test void selectedActiveCompatibleSensorIsRequired(){assertTrue(ProvisioningDevicePreflightService.compatible(candidate(),selection(),sensor(tenant,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE),Set.of("SNMP","ICMP")));assertFalse(ProvisioningDevicePreflightService.compatible(candidate(),selection(),sensor(UUID.randomUUID(),SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE),Set.of("SNMP")));assertFalse(ProvisioningDevicePreflightService.compatible(candidate(),selection(),sensor(tenant,SensorRole.STREAMING_EVENT,SensorLifecycleStatus.ACTIVE),Set.of("SNMP")));}
    @Test void successfulCurrentCredentialEvidenceIsFresh(){assertTrue(ProvisioningDevicePreflightService.fresh(proof("SNMP",now.minusSeconds(2),now.minusSeconds(5),credential),credential,now.minusSeconds(10),now.minusSeconds(20),age,now));}
    @Test void rotatedCredentialCannotReusePriorSuccess(){assertFalse(ProvisioningDevicePreflightService.fresh(proof("SNMP",now.minusSeconds(2),now.minusSeconds(5),credential),credential,now.minusSeconds(4),now.minusSeconds(20),age,now));}
    @Test void wrongCredentialCannotQualify(){assertFalse(ProvisioningDevicePreflightService.fresh(proof("SNMP",now.minusSeconds(2),now.minusSeconds(5),UUID.randomUUID().toString()),credential,now.minusSeconds(10),now.minusSeconds(20),age,now));}
    @Test void expiryBoundaryAndFutureEvidenceAreRejected(){for(Instant observed:List.of(now.minus(age),now.plusSeconds(1)))assertFalse(ProvisioningDevicePreflightService.fresh(proof("ICMP",observed,now.minusSeconds(120),null),null,null,now.minusSeconds(180),age,now));}
    @Test void sensorConfigurationChangeFencesPriorExecution(){assertFalse(ProvisioningDevicePreflightService.fresh(proof("ICMP",now.minusSeconds(2),now.minusSeconds(5),null),null,null,now.minusSeconds(4),age,now));}
    @Test void resultBeforeClaimIsRejected(){assertFalse(ProvisioningDevicePreflightService.fresh(proof("ICMP",now.minusSeconds(7),now.minusSeconds(5),null),null,null,now.minusSeconds(20),age,now));}
    @Test void callerMustSupplyBoundedExplicitProfilePolicy(){assertDoesNotThrow(()->ProvisioningDevicePreflightService.validatePolicy(Set.of("SNMP"),age));for(Duration invalid:List.of(Duration.ZERO,Duration.ofSeconds(-1),Duration.ofDays(2)))assertThrows(DomainException.class,()->ProvisioningDevicePreflightService.validatePolicy(Set.of("ICMP"),invalid));assertThrows(DomainException.class,()->ProvisioningDevicePreflightService.validatePolicy(Set.of("FLOW"),age));}
    @Test void completeProviderRequiresCurrentCertificateAndAcceptedExecutionAndFencesGeneration() throws Exception {
        var sensors=org.mockito.Mockito.mock(SensorControlRepository.class);
        var credentials=org.mockito.Mockito.mock(com.platform.core.domain.credential.CredentialProfileRepository.class);
        var assignments=org.mockito.Mockito.mock(com.platform.core.persistence.SensorRecurringAssignmentRepository.class);
        var jdbc=org.mockito.Mockito.mock(org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate.class);
        org.mockito.Mockito.when(sensors.lockPrincipalForUpdate(tenant,"sensor")).thenReturn(sensor(tenant,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE));
        org.mockito.Mockito.when(assignments.findStateForUpdate(tenant,"sensor")).thenReturn(Optional.empty());
        var sql=new ArrayList<String>();
        org.mockito.Mockito.when(jdbc.query(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class),org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<Object>>any())).thenAnswer(call->{
            String text=call.getArgument(0);sql.add(text);
            org.springframework.jdbc.core.RowMapper<?> mapper=call.getArgument(2);
            var rs=org.mockito.Mockito.mock(java.sql.ResultSet.class);
            org.mockito.Mockito.when(rs.getTimestamp(org.mockito.ArgumentMatchers.anyString())).thenAnswer(get->{String key=get.getArgument(0);return java.sql.Timestamp.from(switch(key){case "not_after"->now.plusSeconds(30);case "claimed_at"->now.minusSeconds(5);default->now.minusSeconds(2);});});
            org.mockito.Mockito.when(rs.getString("protocol")).thenReturn("ICMP");
            org.mockito.Mockito.when(rs.getString("request_id")).thenReturn(UUID.randomUUID().toString());
            org.mockito.Mockito.when(rs.getString("receipt_id")).thenReturn(UUID.randomUUID().toString());
            org.mockito.Mockito.when(rs.getLong("assignment_version")).thenReturn(7L);
            return List.of(mapper.mapRow(rs,0));
        });
        var input=new com.platform.core.domain.recurring.SensorRecurringAssignmentService.AssignmentInput("new",entity.toString(),"icmp","LIVENESS","NETWORK_POLL",60000,60000,1,1000,null,"ICMP",null,null,new com.platform.core.domain.recurring.IcmpParams("192.0.2.1",4,1,1000));
        var result=new ProvisioningDevicePreflightService(sensors,credentials,assignments,jdbc).require(candidate(),new ProvisioningAuthority.Selection(UUID.randomUUID(),1,"sensor",null),List.of(input),age,now);
        assertEquals(0,result.currentGeneration());assertEquals(1,result.installedGeneration());assertEquals(now.plusSeconds(30),result.validUntil());
        assertTrue(sql.get(1).contains("r.result_sha256=rr.result_sha256"));assertTrue(sql.get(1).contains("rr.disposition='ACCEPTED'"));assertTrue(sql.get(1).contains("c.assignment_version=r.assignment_version"));
        org.mockito.Mockito.verifyNoInteractions(credentials);
    }
    @Test void missingCurrentCertificateBlocksBeforeDiscoveryEvidence() {
        var sensors=org.mockito.Mockito.mock(SensorControlRepository.class);
        var credentials=org.mockito.Mockito.mock(com.platform.core.domain.credential.CredentialProfileRepository.class);
        var assignments=org.mockito.Mockito.mock(com.platform.core.persistence.SensorRecurringAssignmentRepository.class);
        var jdbc=org.mockito.Mockito.mock(org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate.class);
        org.mockito.Mockito.when(sensors.lockPrincipalForUpdate(tenant,"sensor")).thenReturn(sensor(tenant,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE));
        var input=new com.platform.core.domain.recurring.SensorRecurringAssignmentService.AssignmentInput("new",entity.toString(),"icmp","LIVENESS","NETWORK_POLL",60000,60000,1,1000,null,"ICMP",null,null,new com.platform.core.domain.recurring.IcmpParams("192.0.2.1",4,1,1000));
        assertEquals(List.of(ProvisioningAuthority.Requirement.SENSOR_ASSIGNMENT),assertThrows(ProvisioningAuthority.Blocked.class,()->new ProvisioningDevicePreflightService(sensors,credentials,assignments,jdbc).require(candidate(),new ProvisioningAuthority.Selection(UUID.randomUUID(),1,"sensor",null),List.of(input),age,now)).requirements());
        org.mockito.Mockito.verifyNoInteractions(credentials,assignments);
    }
}
