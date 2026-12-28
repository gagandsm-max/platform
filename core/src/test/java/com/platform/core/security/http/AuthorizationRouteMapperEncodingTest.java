package com.platform.core.security.http;

import com.platform.core.security.authorization.AuthenticationState;
import com.platform.core.security.authorization.PermissionGrant;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.authorization.ResourceScope;
import com.platform.core.security.authorization.ResourceType;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthorizationRouteMapperEncodingTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");

    private final AuthorizationRouteMapper mapper = new AuthorizationRouteMapper();

    private final PrincipalContext entityReader = new PrincipalContext(
            "subject", AuthenticationState.AUTHENTICATED, Set.of(TENANT),
            Set.of(new PermissionGrant(TENANT, PlatformPermissions.ENTITY_READ,
                    ResourceScope.tenantWide(ResourceType.ENTITY))));

    @Test
    void escapedSubresourceKeepsItsOwnPermission() {
        String entity = "/api/v1/tenants/" + TENANT + "/entities/" + ENTITY;
        assertTrue(mapper.evaluate(entityReader, "GET", entity).orElseThrow().allowed());
        for (String segment : new String[]{"identifiers", "%69dentifiers", "%67roups", "%74ags"}) {
            assertFalse(mapper.evaluate(entityReader, "GET", entity + "/" + segment).orElseThrow().allowed(),
                    segment);
        }
    }

    @Test
    void onlyUnreservedCharactersAreDecoded() {
        assertEquals("/api/a-b.c_d~9", AuthorizationRouteMapper.decodeUnreserved("/%61pi/a%2Db%2ec%5Fd%7e%39"));
        assertEquals("/a%2Fb%25c%3Bd%", AuthorizationRouteMapper.decodeUnreserved("/a%2Fb%25c%3Bd%"));
        assertEquals("/%zz", AuthorizationRouteMapper.decodeUnreserved("/%zz"));
    }
}
