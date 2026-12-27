package com.platform.core.api;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.domain.DomainException;
import com.platform.core.sensorcontrol.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;
class SensorInventoryControllerTest {
    @Test void boundedInventoryUsesExactTenantAndNeverClaimsExecutionCapability() {
        var repository=mock(SensorControlRepository.class);var tenants=mock(TenantService.class);var tenant=UUID.randomUUID();
        when(repository.listPrincipalsByTenant(tenant,10,10L)).thenReturn(List.of());when(repository.countPrincipalsByTenant(tenant)).thenReturn(25L);
        var page=new SensorInventoryController(repository,tenants).list(tenant,2,10);
        assertEquals(25L,page.total());assertTrue(page.hasMore());assertEquals(0,page.items().size());
        verify(tenants).requireExists(tenant);verify(repository).listPrincipalsByTenant(tenant,10,10L);verify(repository).countPrincipalsByTenant(tenant);
        verifyNoMoreInteractions(repository);
    }
    @Test void invalidPagesFailBeforeDatabaseAccess() {
        var repository=mock(SensorControlRepository.class);var tenants=mock(TenantService.class);var controller=new SensorInventoryController(repository,tenants);
        assertThrows(DomainException.class,()->controller.list(UUID.randomUUID(),0,10));
        assertThrows(DomainException.class,()->controller.list(UUID.randomUUID(),1,201));
        verifyNoInteractions(repository,tenants);
    }
    @Test void detailExposesRoleCompatibilityWithoutClaimingInstalledRuntimeCapability() {
        var repository=mock(SensorControlRepository.class);var tenants=mock(TenantService.class);
        var tenant=UUID.randomUUID();var now=java.time.Instant.parse("2026-12-08T00:00:00Z");
        when(repository.findPrincipalByTenantAndId(tenant,"sensor-1")).thenReturn(Optional.of(
            new SensorPrincipal("sensor-1",tenant,null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,false,now,now)));
        var result=new SensorInventoryController(repository,tenants).get(tenant,"sensor-1");
        assertEquals("NOT_REPORTED",result.capabilityState());assertFalse(result.executionCapabilityVerified());
        assertTrue(result.roleCapabilities().containsAll(List.of("SNMP","ICMP","DISCOVERY")));
        assertFalse(result.roleCapabilities().contains("WINRM"));
        verify(repository).findPrincipalByTenantAndId(tenant,"sensor-1");verifyNoMoreInteractions(repository);
    }
    @Test void detailNeverFallsBackToGlobalSensorLookup() {
        var repository=mock(SensorControlRepository.class);var tenants=mock(TenantService.class);var tenant=UUID.randomUUID();
        when(repository.findPrincipalByTenantAndId(tenant,"foreign")).thenReturn(Optional.empty());
        assertThrows(DomainException.class,()->new SensorInventoryController(repository,tenants).get(tenant,"foreign"));
        verify(repository).findPrincipalByTenantAndId(tenant,"foreign");verifyNoMoreInteractions(repository);
    }
    @Test void malformedSensorDetailFailsBeforeDatabaseAccess() {
        var repository=mock(SensorControlRepository.class);var tenants=mock(TenantService.class);
        assertThrows(DomainException.class,()->new SensorInventoryController(repository,tenants).get(UUID.randomUUID(),"../sensor"));
        verifyNoInteractions(repository,tenants);
    }
}
