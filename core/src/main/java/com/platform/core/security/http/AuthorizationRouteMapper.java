package com.platform.core.security.http;

import com.platform.core.security.authorization.AuthorizationDecision;
import com.platform.core.security.authorization.AuthorizationEvaluator;
import com.platform.core.security.authorization.AuthorizationRequest;
import com.platform.core.security.authorization.Permission;
import com.platform.core.security.authorization.PlatformPermissions;
import com.platform.core.security.authorization.PrincipalContext;
import com.platform.core.security.authorization.ResourceType;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps business API routes to Platform AuthorizationRequest values.
 * Tenant IDs in the path are resource selectors, never proof of authority.
 */
@Component
public class AuthorizationRouteMapper {

    private static final Pattern TENANT_SCOPED = Pattern.compile(
            "^/api/v1/tenants/([0-9a-fA-F-]{36})(/.*)?$"
    );

    // Any id segment: UUID parsing downstream also accepts short forms, which must not fall through to entity.read.
    private static final Pattern SSH_MONITOR_ROUTE = Pattern.compile("^/entities/[^/]+/ssh-monitor/?$");
    private static final Pattern NCM_ENTITY_ROUTE = Pattern.compile("^/entities/[^/]+/(ncm|configs)(/[^/]+)?/?$");

    private final AuthorizationEvaluator evaluator = new AuthorizationEvaluator();

    public Optional<AuthorizationDecision> evaluate(PrincipalContext principal, String method, String path) {
        String normalized = normalize(path);
        Matcher tenantScoped = TENANT_SCOPED.matcher(normalized);
        if (!tenantScoped.matches()) {
            if ("/api/v1/tenants".equals(normalized)) {
                return Optional.of(evaluateTenantCollection(principal, method));
            }
            // Unknown / unclassified authenticated business path: deny by default.
            // /api/v1/health/* has no canonical permission today — default-deny (no probe bypass).
            if (normalized.startsWith("/api/v1/")
                    && !normalized.startsWith("/api/v1/sensor/")
                    && !normalized.equals("/api/v1/telemetry")
                    && !normalized.equals("/api/v1/version")) {
                return Optional.of(AuthorizationDecision.deny(AuthorizationDecision.DenyReason.PERMISSION_DENIED));
            }
            return Optional.empty();
        }

        UUID tenantId = UUID.fromString(tenantScoped.group(1));
        String remainder = tenantScoped.group(2) == null ? "" : tenantScoped.group(2);
        Permission permission = mapTenantScopedPermission(method, remainder);
        if (permission == null) {
            return Optional.of(AuthorizationDecision.deny(AuthorizationDecision.DenyReason.PERMISSION_DENIED));
        }
        ResourceType resourceType = com.platform.core.security.authorization.PermissionResourceBindings
                .requiredResourceType(permission);
        UUID resourceId = extractResourceId(remainder, resourceType, tenantId);
        AuthorizationRequest request = new AuthorizationRequest(tenantId, permission, resourceType, resourceId);
        return Optional.of(evaluator.authorize(principal, request));
    }

    private AuthorizationDecision evaluateTenantCollection(PrincipalContext principal, String method) {
        Permission permission;
        if (HttpMethod.POST.matches(method)) {
            permission = PlatformPermissions.TENANT_CREATE;
        } else if (HttpMethod.GET.matches(method)) {
            permission = PlatformPermissions.TENANT_READ;
        } else {
            return AuthorizationDecision.deny(AuthorizationDecision.DenyReason.PERMISSION_DENIED);
        }
        boolean allowed = principal.permissionGrants().stream()
                .anyMatch(grant -> grant.permission().equals(permission));
        if (!allowed) {
            return AuthorizationDecision.deny(AuthorizationDecision.DenyReason.PERMISSION_DENIED);
        }
        return AuthorizationDecision.allow();
    }

    private static Permission mapTenantScopedPermission(String method, String remainder) {
        boolean isGet = HttpMethod.GET.matches(method);
        boolean isPost = HttpMethod.POST.matches(method);
        boolean isPut = HttpMethod.PUT.matches(method);

        if (remainder.contains("/poll-assignments")) {
            if (!POLL_ASSIGNMENTS.matcher(remainder).matches()) {
                return null;
            }
            if (isGet) {
                return PlatformPermissions.ENTITY_READ;
            }
            if (isPut || HttpMethod.DELETE.matches(method)) {
                return PlatformPermissions.ENTITY_UPDATE;
            }
            return null;
        }

        if (remainder.isEmpty() || remainder.equals("/")) {
            // GET/PUT /api/v1/tenants/{id}
            if (isGet) {
                return PlatformPermissions.TENANT_READ;
            }
            if (isPut) {
                return PlatformPermissions.TENANT_UPDATE;
            }
            return null;
        }
        if (remainder.startsWith("/sites")) {
            if (isGet) {
                return PlatformPermissions.SITE_READ;
            }
            if (isPost) {
                return PlatformPermissions.SITE_CREATE;
            }
            if (isPut) {
                return PlatformPermissions.SITE_UPDATE;
            }
            return null;
        }
        if (remainder.startsWith("/groups")) {
            if (isGet) {
                return PlatformPermissions.GROUP_READ;
            }
            if (isPost) {
                return PlatformPermissions.GROUP_CREATE;
            }
            if (isPut) {
                return PlatformPermissions.GROUP_UPDATE;
            }
            return null;
        }
        if (remainder.startsWith("/tags")) {
            if (isGet) {
                return PlatformPermissions.TAG_READ;
            }
            if (isPost) {
                return PlatformPermissions.TAG_CREATE;
            }
            return null;
        }
        if (NCM_ENTITY_ROUTE.matcher(remainder).matches() || remainder.equals("/ncm") || remainder.startsWith("/ncm/")) {
            if (isGet) {
                return PlatformPermissions.NCM_READ;
            }
            if (isPost || isPut) {
                return PlatformPermissions.NCM_BACKUP;
            }
            return null;
        }
        // Configuring an SSH monitor decides which host receives a credential, so it needs credential rights.
        if (remainder.equals("/ssh-monitors") || SSH_MONITOR_ROUTE.matcher(remainder).matches()) {
            if (isGet) {
                return PlatformPermissions.CREDENTIAL_USE;
            }
            if (isPut) {
                return PlatformPermissions.CREDENTIAL_EDIT;
            }
            return null;
        }
        if (remainder.equals("/credential-profiles")) {
            if (isGet) {
                return PlatformPermissions.CREDENTIAL_USE;
            }
            if (isPost) {
                return PlatformPermissions.CREDENTIAL_EDIT;
            }
            return null;
        }
        if (remainder.equals("/snmp-credentials")) {
            if (isGet) {
                return PlatformPermissions.CREDENTIAL_USE;
            }
            if (isPost) {
                return PlatformPermissions.CREDENTIAL_EDIT;
            }
            return null;
        }
        if (SNMP_CREDENTIAL_NAMED.matcher(remainder).matches()) {
            return HttpMethod.DELETE.matches(method) ? PlatformPermissions.CREDENTIAL_EDIT : null;
        }
        if (remainder.equals("/sensors")) {
            return isGet ? PlatformPermissions.TENANT_READ : null;
        }
        if (remainder.equals("/poll-devices")) {
            if (isGet) {
                return PlatformPermissions.ENTITY_READ;
            }
            if (isPost) {
                // DevicePollingService also requires credential.use on the profile of an SNMP device.
                return PlatformPermissions.ENTITY_CREATE;
            }
            return null;
        }
        if (POLL_DEVICE_NAMED.matcher(remainder).matches()) {
            return isPut ? PlatformPermissions.ENTITY_UPDATE : null;
        }
        if (POLL_DEVICE_TOGGLE.matcher(remainder).matches()) {
            return isPost ? PlatformPermissions.ENTITY_UPDATE : null;
        }
        if (remainder.startsWith("/entities")) {
            if (remainder.contains("/identifiers")) {
                if (isGet) {
                    return PlatformPermissions.ENTITY_IDENTIFIER_READ;
                }
                if (isPost) {
                    return PlatformPermissions.ENTITY_IDENTIFIER_CREATE;
                }
                if (HttpMethod.DELETE.matches(method)) {
                    return PlatformPermissions.ENTITY_IDENTIFIER_REMOVE;
                }
                return null;
            }
            if (remainder.contains("/groups")) {
                if (isGet) {
                    return PlatformPermissions.ENTITY_GROUP_READ;
                }
                if (isPost || isPut) {
                    return PlatformPermissions.ENTITY_GROUP_ASSIGN;
                }
                if (HttpMethod.DELETE.matches(method)) {
                    return PlatformPermissions.ENTITY_GROUP_REMOVE;
                }
                return null;
            }
            if (remainder.contains("/tags")) {
                if (isGet) {
                    return PlatformPermissions.ENTITY_TAG_READ;
                }
                if (isPost || isPut) {
                    return PlatformPermissions.ENTITY_TAG_ASSIGN;
                }
                if (HttpMethod.DELETE.matches(method)) {
                    return PlatformPermissions.ENTITY_TAG_REMOVE;
                }
                return null;
            }
            if (remainder.endsWith("/flow-exporter")) {
                // Widens what a Sensor may report for: tenant administration.
                return isPut ? PlatformPermissions.TENANT_UPDATE : null;
            }
            if (remainder.contains("/management-endpoints")) {
                // Read uses entity.read; mutations use entity.update (no new permissions).
                if (isGet) {
                    return PlatformPermissions.ENTITY_READ;
                }
                if (isPost || isPut) {
                    return PlatformPermissions.ENTITY_UPDATE;
                }
                return null;
            }
            if (isGet) {
                return PlatformPermissions.ENTITY_READ;
            }
            if (isPost) {
                return PlatformPermissions.ENTITY_CREATE;
            }
            if (isPut) {
                return PlatformPermissions.ENTITY_UPDATE;
            }
            return null;
        }
        if (remainder.equals("/alert-notifications") || remainder.equals("/alert-notifications/test")) {
            // Tenant notification settings are administration. Read, save, and test use tenant.update.
            // No new permission. alerts.read does not grant this route.
            if (remainder.equals("/alert-notifications/test")) {
                return isPost ? PlatformPermissions.TENANT_UPDATE : null;
            }
            if (isGet || isPut) {
                return PlatformPermissions.TENANT_UPDATE;
            }
            return null;
        }
        if (remainder.equals("/agent-enrollment-authorities")) {
            return isPost ? PlatformPermissions.TENANT_UPDATE : null;
        }
        if (remainder.equals("/sensor-enrollment-authorities")) {
            return isPost ? PlatformPermissions.TENANT_UPDATE : null;
        }
        if (remainder.startsWith("/alerts")) {
            if (isGet) {
                return PlatformPermissions.ALERTS_READ;
            }
            return null;
        }
        if (remainder.equals("/threshold-rules")) {
            if (isGet) {
                return PlatformPermissions.ALERTS_READ;
            }
            if (isPost) {
                return PlatformPermissions.TENANT_UPDATE;
            }
            return null;
        }
        if (THRESHOLD_RULE_NAMED.matcher(remainder).matches()) {
            if (isGet) {
                return PlatformPermissions.ALERTS_READ;
            }
            if (isPut) {
                return PlatformPermissions.TENANT_UPDATE;
            }
            return null;
        }
        if (THRESHOLD_RULE_TOGGLE.matcher(remainder).matches()) {
            return isPost ? PlatformPermissions.TENANT_UPDATE : null;
        }
        if (remainder.equals("/flows/top-talkers")) {
            // Tenant flow analytics. flow.read does not grant writes, and tenant.read does not grant this route.
            return isGet ? PlatformPermissions.FLOW_READ : null;
        }
        if (remainder.startsWith("/capability-packs")) {
            if (isGet) {
                return PlatformPermissions.CAPABILITY_PACK_READ;
            }
            if (isPut || HttpMethod.DELETE.matches(method)) {
                return PlatformPermissions.CAPABILITY_PACK_MANAGE;
            }
            return null;
        }
        return null;
    }

    private static final Pattern POLL_ASSIGNMENTS = Pattern.compile(
            "^/entities/[0-9a-fA-F-]{36}/poll-assignments$"
    );

    private static final Pattern ENTITY_IDENTIFIER_NAMED = Pattern.compile(
            "^/entities/[0-9a-fA-F-]{36}/identifiers/([0-9a-fA-F-]{36})$"
    );
    private static final Pattern NAMED_PARENT = Pattern.compile(
            "^/(sites|groups|tags|entities|poll-devices)/([0-9a-fA-F-]{36})(?:/.*)?$"
    );
    private static final Pattern SNMP_CREDENTIAL_NAMED = Pattern.compile(
            "^/snmp-credentials/([0-9a-fA-F-]{36})$"
    );
    private static final Pattern POLL_DEVICE_NAMED = Pattern.compile(
            "^/poll-devices/[0-9a-fA-F-]{36}$"
    );
    private static final Pattern POLL_DEVICE_TOGGLE = Pattern.compile(
            "^/poll-devices/[0-9a-fA-F-]{36}/(enable|disable)$"
    );
    private static final Pattern THRESHOLD_RULE_NAMED = Pattern.compile(
            "^/threshold-rules/[0-9a-fA-F-]{36}$"
    );
    private static final Pattern THRESHOLD_RULE_TOGGLE = Pattern.compile(
            "^/threshold-rules/[0-9a-fA-F-]{36}/(enable|disable)$"
    );

    private static UUID extractResourceId(String remainder, ResourceType resourceType, UUID tenantId) {
        if (resourceType == ResourceType.TENANT) {
            return tenantId;
        }
        // ENTITY_IDENTIFIER decisions must use the identifier UUID, never the parent entity UUID.
        if (resourceType == ResourceType.ENTITY_IDENTIFIER) {
            Matcher identifier = ENTITY_IDENTIFIER_NAMED.matcher(remainder);
            if (identifier.matches()) {
                return UUID.fromString(identifier.group(1));
            }
            return null;
        }
        if (resourceType == ResourceType.CREDENTIAL) {
            Matcher credential = SNMP_CREDENTIAL_NAMED.matcher(remainder);
            if (credential.matches()) {
                return UUID.fromString(credential.group(1));
            }
        }
        // /sites/{uuid}, /groups/{uuid}, /tags/{uuid}, /entities/{uuid} (parent for nested ops)
        Matcher m = NAMED_PARENT.matcher(remainder);
        if (m.matches()) {
            return UUID.fromString(m.group(2));
        }
        return null;
    }

    /**
     * Decodes percent-escapes of RFC 3986 unreserved characters. Request matching decodes them before choosing a
     * handler, so authorization must classify the same text; otherwise "%61pi" reaches the handler for "api"
     * without being recognised here.
     */
    static String decodeUnreserved(String path) {
        if (path == null || path.indexOf('%') < 0) {
            return path;
        }
        StringBuilder out = new StringBuilder(path.length());
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '%' && i + 2 < path.length()) {
                int high = Character.digit(path.charAt(i + 1), 16);
                int low = Character.digit(path.charAt(i + 2), 16);
                if (high >= 0 && low >= 0 && isUnreserved((char) (high * 16 + low))) {
                    out.append((char) (high * 16 + low));
                    i += 2;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    private static boolean isUnreserved(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '-' || c == '.' || c == '_' || c == '~';
    }

    private static String normalize(String path) {
        if (path == null || path.isBlank()) {
            return "/";
        }
        String value = path;
        int q = value.indexOf('?');
        if (q >= 0) {
            value = value.substring(0, q);
        }
        if (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return decodeUnreserved(value);
    }
}
