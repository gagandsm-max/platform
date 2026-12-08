package com.platform.core.domain.provisioningprofile;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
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
}
