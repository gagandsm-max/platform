package com.platform.core.domain.provisioningprofile;

import com.platform.core.domain.DomainException;
import com.platform.core.ingestion.authority.*;
import com.platform.core.sensorcontrol.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProvisioningResourceBudgetServiceTest {
    private final UUID tenant=UUID.randomUUID(),credential=UUID.randomUUID();
    private final Instant now=Instant.parse("2026-12-08T06:00:00Z");
    private final NamedParameterJdbcTemplate jdbc=mock(NamedParameterJdbcTemplate.class);
    private final SensorControlRepository sensors=mock(SensorControlRepository.class);
    private final ResolvedSensorAuthority authority=new ResolvedSensorAuthority(new SensorScope("sensor",tenant,null,Set.of(),true),credential,"a".repeat(64));
    private ProvisioningResourceBudgetService service;
    @SuppressWarnings({"unchecked","rawtypes"})
    @BeforeEach void setup(){
        service=new ProvisioningResourceBudgetService(jdbc,sensors,Duration.ofMinutes(1));
        when(jdbc.query(anyString(),anyMap(),any(RowMapper.class))).thenReturn(List.of(tenant));
        when(jdbc.queryForObject(eq("SELECT clock_timestamp()"),anyMap(),eq(Timestamp.class))).thenReturn(Timestamp.from(now));
        when(sensors.lockPrincipalForShare(tenant,"sensor")).thenReturn(new SensorPrincipal("sensor",tenant,null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,true,now,now));
        when(sensors.lockCredentialForShare(credential)).thenReturn(cert(tenant,"sensor","a".repeat(64),SensorCredentialStatus.ACTIVE));
    }
    SensorCertificateCredential cert(UUID owner,String sensor,String fingerprint,SensorCredentialStatus status){return new SensorCertificateCredential(credential,owner,sensor,fingerprint,null,"serial","issuer",null,now.minusSeconds(600),now.plusSeconds(600),status,now.minusSeconds(600),null,now,now);}
    @Test void rejectsRotatedFingerprintBeforeAcceptingObservation(){when(sensors.lockCredentialForShare(credential)).thenReturn(cert(tenant,"sensor","b".repeat(64),SensorCredentialStatus.ACTIVE));assertEquals("SENSOR_AUTHORITY_INVALID",assertThrows(DomainException.class,()->service.recordSensorStorage(authority,"spool",1000,100,now,now.plusSeconds(60))).getCode());verify(jdbc,never()).update(anyString(),any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class));}
    @Test void rejectsCredentialFromAnotherTenant(){when(sensors.lockCredentialForShare(credential)).thenReturn(cert(UUID.randomUUID(),"sensor","a".repeat(64),SensorCredentialStatus.ACTIVE));assertEquals("SENSOR_AUTHORITY_INVALID",assertThrows(DomainException.class,()->service.recordSensorStorage(authority,"spool",1000,100,now,now.plusSeconds(60))).getCode());}
    @Test void rejectsRevokedCredential(){when(sensors.lockCredentialForShare(credential)).thenReturn(cert(tenant,"sensor","a".repeat(64),SensorCredentialStatus.REVOKED));assertThrows(DomainException.class,()->service.recordSensorStorage(authority,"spool",1000,100,now,now.plusSeconds(60)));}
    @Test void rejectsMissingAuthenticatedAuthority(){assertThrows(DomainException.class,()->service.recordSensorStorage(null,"spool",1000,100,now,now.plusSeconds(60)));verifyNoInteractions(sensors);}
    @Test void rejectsExpiredAndFutureStorageMeasurements(){assertThrows(DomainException.class,()->service.recordCoreStorage("core",1000,100,now.minusSeconds(120),now.plusSeconds(600)));assertThrows(DomainException.class,()->service.recordCoreStorage("core",1000,100,now.plusSeconds(1),now.plusSeconds(600)));}
    @Test void rejectsNegativeOrImpossibleUsage(){assertThrows(DomainException.class,()->service.recordCoreStorage("core",1000,1001,now,now.plusSeconds(60)));assertThrows(DomainException.class,()->service.recordCoreStorage("core",1000,-1,now,now.plusSeconds(60)));}
    @Test void rejectsUnboundedServerObservationAge(){assertThrows(DomainException.class,()->new ProvisioningResourceBudgetService(jdbc,sensors,Duration.ofDays(1)));}
}
