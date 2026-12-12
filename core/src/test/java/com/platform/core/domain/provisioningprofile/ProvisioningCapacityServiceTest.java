package com.platform.core.domain.provisioningprofile;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import com.platform.core.domain.DomainException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class ProvisioningCapacityServiceTest {
    private BigDecimal n(String value){return new BigDecimal(value);}
    @Test void storageEmergencyEqualityIsRejectedIncludingUncertainty(){assertFalse(ProvisioningCapacityService.fits("CORE_STORAGE",n("1000"),n("500"),n("80"),n("120"),n("1.20")));}
    @Test void storageStrictlyBelowEmergencyIsAdmitted(){assertTrue(ProvisioningCapacityService.fits("SENSOR_STORAGE",n("1000"),n("500"),n("79"),n("120"),n("1.20")));}
    @Test void allOtherTenantReservationsConsumeSharedPhysicalVolume(){assertFalse(ProvisioningCapacityService.fits("CORE_STORAGE",n("1000"),n("500"),n("160"),n("60"),n("1.20")));}
    @Test void largerJustifiedUncertaintyIsPreserved(){assertFalse(ProvisioningCapacityService.fits("CORE_STORAGE",n("1000"),n("500"),n("0"),n("60"),n("1.50")));}
    @Test void noLongOverflowOrRoundedDownEmergencyComparison(){assertFalse(ProvisioningCapacityService.fits("CORE_STORAGE",n("9223372036854775807"),n("9223372036854775806"),n("9223372036854775806"),n("1"),n("1.20")));}
    @Test void unknownOrNegativeCapacityFailsClosed(){assertFalse(ProvisioningCapacityService.fits("CORE_STORAGE",null,n("1"),n("0"),n("1"),n("1.20")));assertFalse(ProvisioningCapacityService.fits("CORE_STORAGE",n("100"),n("-1"),n("0"),n("1"),n("1.20")));}
    @Test void sensorUsesExplicitCertifiedUnitsWithoutStorageThresholdMasquerade(){assertTrue(ProvisioningCapacityService.fits("SENSOR_CAPACITY",n("120"),n("50"),n("30"),n("30"),n("1.20")));assertFalse(ProvisioningCapacityService.fits("SENSOR_CAPACITY",n("119"),n("50"),n("30"),n("30"),n("1.20")));}
    @Test void resourceIdentitySeparatesTenantsAndUsesSharedCoreKey(){var t=java.util.UUID.randomUUID();assertEquals("CORE_STORAGE:CORE:volume",ProvisioningResourceBudgetService.key("CORE_STORAGE",null,null,"volume"));assertNotEquals(ProvisioningResourceBudgetService.key("SENSOR_STORAGE",t,"sensor","volume"),ProvisioningResourceBudgetService.key("SENSOR_STORAGE",java.util.UUID.randomUUID(),"sensor","volume"));}

    @Test void activeAssignmentBlocksReleaseBeforeAnyLedgerMutation(){releaseBlockedByRetainedCustody(true);}
    @Test void heldLeaseBlocksReleaseBeforeAnyLedgerMutation(){releaseBlockedByRetainedCustody(false);}
    @Test void expiredHeldLeaseCannotBeExcludedByWallClockFromReleaseGuard(){
        // A true HELD lookup models retained custody even after its expiry. The SQL must not
        // remove it using expires_at or the current wall clock; expiry is not executor completion.
        var jdbc=releaseBlockedByRetainedCustody(false);
        verify(jdbc).queryForObject(argThat(sql->sql.contains("sensor_poll_execution_lease") && sql.contains("status='HELD'") && !sql.contains("expires_at") && !sql.contains("clock_timestamp")),anyMap(),eq(Boolean.class));
    }
    @SuppressWarnings({"unchecked","rawtypes"})
    private NamedParameterJdbcTemplate releaseBlockedByRetainedCustody(boolean retainedAssignment){
        UUID tenant=UUID.randomUUID(),entity=UUID.randomUUID();var jdbc=mock(NamedParameterJdbcTemplate.class);
        when(jdbc.query(anyString(),anyMap(),any(RowMapper.class))).thenReturn(List.of(tenant));
        when(jdbc.queryForObject(anyString(),anyMap(),eq(Boolean.class))).thenAnswer(call->{
            String sql=call.getArgument(0);Map<String,Object> parameters=call.getArgument(1);
            assertEquals(tenant,parameters.get("tenant"));assertEquals(entity,parameters.get("entity"));
            return sql.contains("sensor_recurring_assignment")?retainedAssignment:sql.contains("sensor_poll_execution_lease");
        });
        var exception=assertThrows(DomainException.class,()->new ProvisioningCapacityService(jdbc).release(tenant,entity,"reviewer","Explicit deactivation"));
        assertEquals("CAPACITY_RELEASE_UNSAFE",exception.getCode());
        verify(jdbc,never()).update(anyString(),anyMap());
        verify(jdbc,never()).update(anyString(),any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class));
        return jdbc;
    }
}
