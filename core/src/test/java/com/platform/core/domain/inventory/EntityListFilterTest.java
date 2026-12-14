package com.platform.core.domain.inventory;

import com.platform.core.api.PageResult;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.EntityAttributeRepository;
import com.platform.core.persistence.EntityIdentifierRepository;
import com.platform.core.persistence.EntityRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.SiteRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EntityListFilterTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID SITE = UUID.fromString("018f0e0a-0000-7000-8000-0000000000b1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");

    @Mock private EntityRepository entities;
    @Mock private EntityIdentifierRepository identifiers;
    @Mock private EntityAttributeRepository attributes;
    @Mock private MembershipRepository memberships;
    @Mock private SiteRepository sites;
    @Mock private EntityGroupService groups;
    @Mock private TagService tags;
    @Mock private TenantService tenants;

    private EntityService service;

    @BeforeEach
    void setUp() {
        service = new EntityService(entities, identifiers, attributes, memberships, sites, groups, tags, tenants);
        lenient().doNothing().when(tenants).requireExists(TENANT);
    }

    @Test
    void normalizeContainsQueryEscapesLikeMetacharacters() {
        assertEquals("%edge\\_sw\\%%", EntityService.normalizeContainsQuery("edge_sw%"));
        assertThrows(DomainException.class, () -> EntityService.normalizeContainsQuery("x".repeat(129)));
    }

    @Test
    void listAppliesSearchLifecycleAndSiteFilters() {
        Instant now = Instant.parse("2026-12-03T00:00:00Z");
        Entity entity = new Entity(
                ENTITY, TENANT, "network_device", "edge-sw-1", null, null,
                LifecycleState.ACTIVE, SITE, null, null, null, null,
                now, now, "system", now, now);
        when(sites.findByTenantAndId(TENANT, SITE)).thenReturn(Optional.of(
                new Site(SITE, TENANT, null, "Site A", null, null, now, now)));
        when(entities.countByTenantFiltered(eq(TENANT), eq("%edge%"), eq(LifecycleState.ACTIVE), eq(SITE)))
                .thenReturn(1L);
        when(entities.listByTenantFiltered(eq(TENANT), eq("%edge%"), eq(LifecycleState.ACTIVE), eq(SITE), anyInt(), anyLong()))
                .thenReturn(List.of(entity));

        PageResult<Entity> page = service.list(TENANT, 1, 50, "edge", LifecycleState.ACTIVE, SITE);
        assertEquals(1, page.items().size());
        assertEquals("edge-sw-1", page.items().get(0).displayName());
        verify(entities).listByTenantFiltered(eq(TENANT), eq("%edge%"), eq(LifecycleState.ACTIVE), eq(SITE), eq(50), eq(0L));
    }

    @Test
    void unknownSiteFailsClosed() {
        when(sites.findByTenantAndId(TENANT, SITE)).thenReturn(Optional.empty());
        DomainException ex = assertThrows(DomainException.class,
                () -> service.list(TENANT, 1, 50, null, null, SITE));
        assertEquals("SITE_NOT_FOUND", ex.getCode());
        assertTrue(ex.getMessage().toLowerCase().contains("site"));
    }
}
