package com.platform.core.domain.topology;

import com.platform.core.domain.DomainException;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

@Tag("postgres")
class DependencyIntegrationTest {

    private PostgresTestSupport pg;
    private DependencyService dependencies;
    private UUID tenant;
    private UUID otherTenant;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        dependencies = new DependencyService(pg.namedJdbc(), mock(SecurityAuditEmitter.class));
        tenant = tenant("dep-a");
        otherTenant = tenant("dep-b");
    }

    @AfterEach
    void tearDown() {
        if (pg != null) {
            pg.stop();
        }
    }

    private UUID tenant(String name) {
        UUID id = UUID.randomUUID();
        pg.jdbc().update("INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, "
                + "updated_at) VALUES (?, ?, 'SINGLE', 'ACTIVE', 'UTC', NOW(), NOW())", id, name);
        return id;
    }

    private UUID device(UUID owner) {
        UUID id = UUID.randomUUID();
        pg.jdbc().update("INSERT INTO platform.entity (entity_id, tenant_id, entity_type, display_name, "
                + "lifecycle_state, first_seen_at, last_seen_at, created_by, created_at, updated_at) "
                + "VALUES (?, ?, 'NETWORK_DEVICE', ?, 'ACTIVE', NOW(), NOW(), 'tester', NOW(), NOW())", id, owner, id.toString());
        return id;
    }

    private List<UUID> set(UUID device, UUID... upstreams) {
        return dependencies.replace(tenant, device, List.of(upstreams), "tester");
    }

    @Test
    void linksAreReplacedAndHistoryIsKept() {
        UUID access = device(tenant);
        UUID coreOne = device(tenant);
        UUID coreTwo = device(tenant);
        set(access, coreOne, coreTwo);
        assertEquals(2, dependencies.upstreams(tenant, access).size());
        set(access, coreTwo);
        assertEquals(List.of(coreTwo), dependencies.upstreams(tenant, access));
        set(access);
        assertEquals(List.of(), dependencies.links(tenant));
        assertEquals(2, pg.jdbc().queryForObject("SELECT COUNT(*) FROM platform.entity_dependency "
                + "WHERE valid_to IS NOT NULL", Integer.class));
    }

    @Test
    void loopsSelfStrangersAndTooManyUpstreamsAreRefused() {
        UUID a = device(tenant);
        UUID b = device(tenant);
        UUID c = device(tenant);
        set(b, a);
        set(c, b);
        assertThrows(DomainException.class, () -> set(a, c), "loop");
        assertThrows(DomainException.class, () -> set(a, b), "loop of two");
        assertThrows(DomainException.class, () -> set(a, a), "self");
        assertThrows(DomainException.class, () -> set(a, device(otherTenant)), "another tenant");
        assertThrows(DomainException.class, () -> set(device(otherTenant), a), "another tenant's device");
        assertThrows(DomainException.class, () -> set(device(tenant), a, b, c), "three upstreams");
    }

    @Test
    void chainsStopAtSixteenLinksWhicheverEndGrows() {
        List<UUID> chain = new ArrayList<>(List.of(device(tenant)));
        for (int i = 0; i < 16; i++) {
            UUID next = device(tenant);
            set(next, chain.get(chain.size() - 1));
            chain.add(next);
        }
        assertThrows(DomainException.class, () -> set(device(tenant), chain.get(16)), "below the last");
        assertThrows(DomainException.class, () -> set(chain.get(0), device(tenant)), "above the first");
    }
}
