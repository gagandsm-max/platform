package com.platform.core.domain.provisioningprofile;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.*;
import java.math.BigDecimal;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Stops at authority refusal: proves scope forwarding before any reservation, not admission. */
class AdmissionScopePropagationTest {
    @Test @SuppressWarnings({"unchecked","rawtypes"}) void callerEntityAndExactProfileReachAuthorityBeforeReservationWrites() throws Exception {
        UUID tenant=UUID.randomUUID(),entity=UUID.randomUUID(),profileId=UUID.randomUUID();
        var jdbc=mock(NamedParameterJdbcTemplate.class);var authority=mock(WorkloadCapacityAuthority.class);
        when(jdbc.query(anyString(),anyMap(),any(RowMapper.class))).thenAnswer(call->{
            String sql=call.getArgument(0);Map<String,Object> params=call.getArgument(1);RowMapper mapper=call.getArgument(2);var row=mock(ResultSet.class);
            if(sql.startsWith("SELECT tenant_id")){when(row.getObject(1)).thenReturn(tenant);}
            else if(sql.startsWith("SELECT resource_key,kind")){
                String key=(String)params.get("key");when(row.getString(1)).thenReturn(key);when(row.getString(2)).thenReturn(key.substring(0,key.indexOf(':')));
                when(row.getBigDecimal(3)).thenReturn(new BigDecimal("10000"));when(row.getBigDecimal(4)).thenReturn(BigDecimal.ZERO);when(row.getTimestamp(5)).thenReturn(Timestamp.from(Instant.now().plusSeconds(60)));
            }else throw new AssertionError("unexpected SQL before scope refusal");
            return List.of(mapper.mapRow(row,0));
        });
        var monitor=new MonitoringProfileService.MonitorTemplate("fixture-icmp","LIVENESS","NETWORK_POLL",30000,60000,1,1000,"ICMP",null,new MonitoringProfileService.IcmpTemplate(4,1,500));
        var definition=new MonitoringProfileService.ProfileDefinition(List.of(monitor),new MonitoringProfileService.Demand("core",300,"spool",100,BigDecimal.ONE,"fixture",new BigDecimal("1.20")),60000);
        var profile=new MonitoringProfileService.ProfileSnapshot(tenant,profileId,7,"c".repeat(64),definition);
        var snapshot=new WorkloadCapacitySnapshot(WorkloadCapacitySnapshot.Origin.MEASURED,"fixture","a".repeat(64),"TEST_ONLY_SCOPE_REFUSAL",BigDecimal.TEN,Instant.now().plusSeconds(60),QualifiedWorkloadFixtures.control(),"d".repeat(64),List.of(),new Object());
        when(authority.require(definition)).thenReturn(snapshot);when(authority.planSha256(definition)).thenReturn("b".repeat(64));
        var refusal=new DomainException("SCOPE_SENTINEL","fixture refusal before reservation");
        doThrow(refusal).when(authority).requireCurrentCapacityBinding(any(AdmissionScope.class),same(snapshot));
        assertSame(refusal,assertThrows(DomainException.class,()->new ProvisioningCapacityService(jdbc,authority).reserve(tenant,entity,"fixture-sensor",profile,"fixture-actor")));
        var captured=org.mockito.ArgumentCaptor.forClass(AdmissionScope.class);verify(authority).requireCurrentCapacityBinding(captured.capture(),same(snapshot));
        assertEquals(new AdmissionScope(tenant,entity,"fixture-sensor",profileId,7,profile.digest(),"b".repeat(64)),captured.getValue());
        verify(jdbc,never()).update(anyString(),any(SqlParameterSource.class));
    }
}
