package com.platform.core.api;

import com.platform.core.agentcontrol.AgentInventoryRecord;
import com.platform.core.agentcontrol.AgentInventoryRepository;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentInventoryControllerTest {
    @Test
    void listUsesBoundedTenantPaginationAndNoStore() {
        var repository = mock(AgentInventoryRepository.class);
        var tenants = mock(TenantService.class);
        var tenant = UUID.randomUUID();
        when(repository.list(tenant, 10, 10L)).thenReturn(List.of());
        when(repository.count(tenant)).thenReturn(25L);
        var response = new AgentInventoryController(repository, tenants).list(tenant, 2, 10, null);
        var page = response.getBody();
        assertNotNull(page);
        assertEquals(25L, page.total());
        assertTrue(page.hasMore());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        verify(tenants).requireExists(tenant);
        verify(repository).list(tenant, 10, 10L);
        verify(repository).count(tenant);
        verifyNoMoreInteractions(repository);
    }

    @Test
    void invalidPageAndLimitFailBeforeDatabaseAccess() {
        var repository = mock(AgentInventoryRepository.class);
        var tenants = mock(TenantService.class);
        var controller = new AgentInventoryController(repository, tenants);
        assertThrows(DomainException.class, () -> controller.list(UUID.randomUUID(), 0, 10, null));
        assertThrows(DomainException.class, () -> controller.list(UUID.randomUUID(), 1, 0, null));
        assertThrows(DomainException.class, () -> controller.list(UUID.randomUUID(), 1, 201, null));
        assertThrows(DomainException.class, () -> controller.list(UUID.randomUUID(), 1, 10, " "));
        assertThrows(DomainException.class, () -> controller.list(UUID.randomUUID(), 1, 10, "x".repeat(129)));
        verifyNoInteractions(repository, tenants);
    }

    @Test
    void opaqueIdentityFilterUsesExactTenantLookupAndNeverFallsBackToEnumeration() {
        var repository = mock(AgentInventoryRepository.class);
        var tenants = mock(TenantService.class);
        var tenant = UUID.randomUUID();
        var record = new AgentInventoryRecord("branch/@ node", tenant, null, "ACTIVE", null, null,
                null, null, null, null, null, null);
        when(repository.find(tenant, record.agentId())).thenReturn(Optional.of(record));
        var controller = new AgentInventoryController(repository, tenants);
        var first = controller.list(tenant, 1, 10, " branch/@ node ").getBody();
        var second = controller.list(tenant, 2, 10, "branch/@ node").getBody();
        assertNotNull(first);
        assertEquals(List.of(record), first.items());
        assertEquals(1L, first.total());
        assertFalse(first.hasMore());
        assertNotNull(second);
        assertTrue(second.items().isEmpty());
        assertEquals(1L, second.total());
        verify(repository, times(2)).find(tenant, record.agentId());
        verifyNoMoreInteractions(repository);
    }

    @Test
    void unboundControlIdentityDoesNotBecomeAHealthyMonitoredEndpoint() {
        var repository = mock(AgentInventoryRepository.class);
        var tenants = mock(TenantService.class);
        var tenant = UUID.randomUUID();
        var unbound = new AgentInventoryRecord("agent-1", tenant, null, "ACTIVE", null, null,
                null, null, null, null, null, null);
        when(repository.find(tenant, "agent-1")).thenReturn(Optional.of(unbound));
        var response = new AgentInventoryController(repository, tenants).get(tenant, "agent-1");
        assertEquals(unbound, response.getBody());
        assertNull(response.getBody().entityId());
        assertNull(response.getBody().lastHeartbeatAt());
        assertNull(response.getBody().assignmentGeneration());
        assertEquals("no-store", response.getHeaders().getCacheControl());
    }

    @Test
    void foreignAgentUsesOnlyTenantBoundLookupAndConcealedNotFound() {
        var repository = mock(AgentInventoryRepository.class);
        var tenants = mock(TenantService.class);
        var tenant = UUID.randomUUID();
        when(repository.find(tenant, "foreign")).thenReturn(Optional.empty());
        var error = assertThrows(DomainException.class,
                () -> new AgentInventoryController(repository, tenants).get(tenant, "foreign"));
        assertEquals("RESOURCE_NOT_FOUND", error.getCode());
        verify(repository).find(tenant, "foreign");
        verifyNoMoreInteractions(repository);
    }

    @Test
    void malformedIdentityFailsBeforeDatabaseAccess() {
        var repository = mock(AgentInventoryRepository.class);
        var tenants = mock(TenantService.class);
        var controller = new AgentInventoryController(repository, tenants);
        for (String identity : List.of("../agent", "agent/credentials", "%2e", "x".repeat(129))) {
            assertThrows(DomainException.class, () -> controller.get(UUID.randomUUID(), identity));
        }
        verifyNoInteractions(repository, tenants);
    }
}
