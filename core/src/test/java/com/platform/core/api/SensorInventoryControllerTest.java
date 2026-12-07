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
}
