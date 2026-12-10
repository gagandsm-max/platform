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

import java.util.List;
import java.util.Locale;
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

    private final AuthorizationEvaluator evaluator = new AuthorizationEvaluator();

    public Optional<AuthorizationDecision> evaluate(PrincipalContext principal, String method, String path) {
        String normalized = normalize(path);
        Matcher tenantScoped = TENANT_SCOPED.matcher(normalized);
        if (!tenantScoped.matches()) {
            if ("/api/v1/me".equals(normalized)) {
                if (!HttpMethod.GET.matches(method)) {
                    return Optional.of(AuthorizationDecision.deny(AuthorizationDecision.DenyReason.PERMISSION_DENIED));
                }
                // Authenticated self-read: any Platform principal may read own subject/scopes.
                return Optional.of(AuthorizationDecision.allow());
            }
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
        if (OperationalApiPaths.family(remainder) && !OperationalApiPaths.matches(method, normalized)) {
            return Optional.of(AuthorizationDecision.deny(AuthorizationDecision.DenyReason.PERMISSION_DENIED));
        }
        List<Permission> anyPermissions = mapTenantScopedAnyPermissions(method, remainder);
        if (!anyPermissions.isEmpty()) {
            AuthorizationDecision lastDenial = AuthorizationDecision.deny(AuthorizationDecision.DenyReason.PERMISSION_DENIED);
            for (Permission p : anyPermissions) {
                ResourceType rt = com.platform.core.security.authorization.PermissionResourceBindings
                        .requiredResourceType(p);
                UUID rid = extractResourceId(remainder, rt, tenantId);
                AuthorizationDecision d = evaluator.authorize(principal, new AuthorizationRequest(tenantId, p, rt, rid));
                if (d.allowed()) {
                    return Optional.of(d);
                }
                lastDenial = d;
            }
            return Optional.of(lastDenial);
        }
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

        if(remainder.equals("/licence"))return isGet?PlatformPermissions.LICENCE_READ:isPost?PlatformPermissions.LICENCE_MANAGE:null;
        if(remainder.equals("/licence:reconcile"))return isPost?PlatformPermissions.LICENCE_MANAGE:null;
        String profileUuid="[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
        if(remainder.matches("/monitoring-profiles/"+profileUuid+"/versions/[1-9][0-9]{0,9}"))
            return isGet ? PlatformPermissions.PROFILE_READ : isPut ? PlatformPermissions.PROFILE_MANAGE : null;
        if(remainder.matches("/credential-profiles(?:/"+profileUuid+")?"))
            return isGet ? PlatformPermissions.CREDENTIAL_USE : isPost && remainder.equals("/credential-profiles") ? PlatformPermissions.CREDENTIAL_EDIT : null;
        if(remainder.matches("/credential-profiles/"+profileUuid+":(?:rotate|revoke)"))
            return isPost ? PlatformPermissions.CREDENTIAL_EDIT : null;

        if (JOURNEY_DISCOVERY_READ.matcher(remainder).matches() && isGet
                || JOURNEY_DISCOVERY_CREATE.matcher(remainder).matches() && isPost
                || JOURNEY_DISCOVERY_CANCEL.matcher(remainder).matches() && isPost) {
            return PlatformPermissions.DISCOVERY_RUN;
        }
        if (isPost && remainder.equals("/onboarding/candidates:bulk-decide")
                || isGet && remainder.matches("/(?:operations|onboarding/bulk-decisions)/"+JOURNEY_UUID)
                || isPost && remainder.matches("/(?:operations|onboarding/bulk-decisions)/"+JOURNEY_UUID+":cancel")) {
            // This initial common-operation kind is ONBOARDING_BULK_DECIDE only.
            // The controller refuses other kinds; future kinds need their creating permission.
            return PlatformPermissions.ONBOARDING_REVIEW;
        }
        if (JOURNEY_ONBOARDING_READ.matcher(remainder).matches() && isGet
                || JOURNEY_ONBOARDING_DECIDE.matcher(remainder).matches() && isPost) {
            return PlatformPermissions.ONBOARDING_REVIEW;
        }
        if (remainder.matches("/agents(?:/[a-zA-Z0-9][a-zA-Z0-9._-]{0,127})?")) return isGet ? PlatformPermissions.AGENT_READ : null;
        if (remainder.matches("/sensors(?:/[a-zA-Z0-9][a-zA-Z0-9._-]{0,127})?")) return isGet ? PlatformPermissions.MONITORING_SCHEDULE_READ : null;
        if (remainder.matches("/sensors/[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}/recurring-assignments/execution-admission")) return isGet ? PlatformPermissions.MONITORING_SCHEDULE_READ : null;
        if (JOURNEY_RECURRING.matcher(remainder).matches()) {
            return isGet ? PlatformPermissions.MONITORING_SCHEDULE_READ
                    : isPut ? PlatformPermissions.MONITORING_SCHEDULE_ASSIGN : null;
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
        if (remainder.startsWith("/capability-packs")) {
            if (isGet) {
                return PlatformPermissions.CAPABILITY_PACK_READ;
            }
            if (isPut || HttpMethod.DELETE.matches(method)) {
                return PlatformPermissions.CAPABILITY_PACK_MANAGE;
            }
            return null;
        }
        if (remainder.equals("/query/health:summary") || remainder.equals("/query/health:grid")
                || remainder.equals("/operational-intelligence/status")
                || remainder.equals("/operational-intelligence/value-summary")) {
            if (isGet) {
                return PlatformPermissions.HEALTH_READ;
            }
            return null;
        }
        if (remainder.equals("/operational-intelligence:run")) return isPost ? PlatformPermissions.POLICY_MANAGE : null;
        if (remainder.matches("/report-runs/"+profileUuid+"/artifact:revoke")) return isPost ? PlatformPermissions.REPORTS_MANAGE : null;
        if (remainder.equals("/alerts") || remainder.startsWith("/alerts/") || remainder.equals("/alerts:bulk-action")) {
            if (isGet) {
                return PlatformPermissions.ALERTS_READ;
            }
            if (isPost) {
                if (remainder.equals("/alerts:bulk-action") || remainder.endsWith(":acknowledge")) {
                    return PlatformPermissions.ALERTS_ACK;
                }
                if (remainder.endsWith(":assign")) {
                    return PlatformPermissions.ALERTS_ASSIGN;
                }
                if (remainder.endsWith(":note")) {
                    return PlatformPermissions.ALERTS_NOTE;
                }
                if (remainder.endsWith(":close") || remainder.endsWith(":resolve")) {
                    return PlatformPermissions.ALERTS_CLOSE;
                }
                if (remainder.endsWith(":mute")) {
                    return PlatformPermissions.ALERTS_MUTE;
                }
                return null;
            }
            if (HttpMethod.DELETE.matches(method) && remainder.endsWith("/mute")) {
                return PlatformPermissions.ALERTS_MUTE;
            }
            return null;
        }
        if (remainder.startsWith("/maintenance-windows")) {
            if (isGet) {
                return PlatformPermissions.ALERTS_READ;
            }
            if (isPost || HttpMethod.PATCH.matches(method)) {
                return PlatformPermissions.MAINTENANCE_MANAGE;
            }
            return null;
        }
        if (remainder.startsWith("/suppression-rules")) {
            if (isGet) {
                return PlatformPermissions.POLICY_READ;
            }
            if (isPost || HttpMethod.PATCH.matches(method)) {
                return PlatformPermissions.POLICY_MANAGE;
            }
            return null;
        }
        if (remainder.equals("/alert-policies") || remainder.startsWith("/alert-policies/") || remainder.equals("/alert-policies:evaluate")) {
            if (isGet) {
                return PlatformPermissions.POLICY_READ;
            }
            if (isPost) {
                return PlatformPermissions.POLICY_MANAGE;
            }
            return null;
        }
        if (remainder.equals("/incidents") || remainder.startsWith("/incidents/") || remainder.equals("/incidents:correlate")) {
            if (isGet) {
                return remainder.endsWith("/rca") ? PlatformPermissions.RCA_VIEW : PlatformPermissions.INCIDENTS_READ;
            }
            if (isPost) {
                if (remainder.endsWith(":reopen")) {
                    return PlatformPermissions.INCIDENTS_REOPEN;
                }
                if (remainder.endsWith("/rca:evaluate")) {
                    return PlatformPermissions.RCA_FEEDBACK;
                }
                return PlatformPermissions.INCIDENTS_MANAGE;
            }
            return null;
        }
        if (remainder.startsWith("/rca/")) {
            if (isGet) {
                return PlatformPermissions.RCA_VIEW;
            }
            if (isPost) {
                return PlatformPermissions.RCA_FEEDBACK;
            }
            return null;
        }
        if (remainder.startsWith("/query/topology") || remainder.startsWith("/topology") || remainder.startsWith("/services")) {
            if (isGet) {
                return PlatformPermissions.TOPOLOGY_READ;
            }
            if (isPost) {
                return PlatformPermissions.ENTITY_UPDATE;
            }
            return null;
        }
        if (remainder.equals("/report-definitions") || remainder.startsWith("/report-definitions/")
                || remainder.equals("/report-obligations") || remainder.startsWith("/report-obligations/")) {
            if (isGet) {
                return PlatformPermissions.REPORTS_RUN;
            }
            if (isPost || HttpMethod.PATCH.matches(method)) {
                return PlatformPermissions.REPORTS_MANAGE;
            }
            return null;
        }
        if (remainder.equals("/report-runs") || remainder.startsWith("/report-runs/")) {
            if (isGet) {
                return remainder.endsWith("/artifact")
                        ? PlatformPermissions.REPORTS_DOWNLOAD
                        : PlatformPermissions.REPORTS_RUN;
            }
            if (isPost) {
                return remainder.endsWith("/artifact:revoke")
                        ? PlatformPermissions.REPORTS_MANAGE
                        : PlatformPermissions.REPORTS_RUN;
            }
            return null;
        }
        return null;
    }

    private static final String JOURNEY_UUID = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
    private static final Pattern JOURNEY_DISCOVERY_READ = Pattern.compile("^/discovery(?:/requests)?(?:/" + JOURNEY_UUID + "(?:/(?:candidates|evidence))?)?$");
    private static final Pattern JOURNEY_DISCOVERY_CREATE = Pattern.compile("^/discovery(?:/requests)?$");
    private static final Pattern JOURNEY_DISCOVERY_CANCEL = Pattern.compile("^/discovery/" + JOURNEY_UUID + "/cancel$");
    private static final Pattern JOURNEY_ONBOARDING_READ = Pattern.compile("^/onboarding/candidates(?:/" + JOURNEY_UUID + ")?$");
    private static final Pattern JOURNEY_ONBOARDING_DECIDE = Pattern.compile("^/onboarding/candidates/" + JOURNEY_UUID + ":(?:decide|activate)$");
    private static final Pattern JOURNEY_RECURRING = Pattern.compile("^/sensors/[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}/recurring-assignments$");
    private static List<Permission> mapTenantScopedAnyPermissions(String method, String remainder) {
        boolean isGet = HttpMethod.GET.matches(method);
        boolean isPost = HttpMethod.POST.matches(method);
        if (isPost && remainder.equals("/alerts:bulk-action")) {
            // Route gate admits callers holding at least one alert mutation grant;
            // AlertController.bulkAction enforces exact per-action permission via AuthorizationEvaluator.
            return List.of(
                    PlatformPermissions.ALERTS_ACK,
                    PlatformPermissions.ALERTS_ASSIGN,
                    PlatformPermissions.ALERTS_NOTE,
                    PlatformPermissions.ALERTS_CLOSE,
                    PlatformPermissions.ALERTS_MUTE
            );
        }
        if (isPost && remainder.startsWith("/incidents/") && remainder.endsWith("/rca:evaluate")) {
            return List.of(PlatformPermissions.RCA_FEEDBACK, PlatformPermissions.INCIDENTS_MANAGE);
        }
        if (isGet && (remainder.equals("/report-definitions") || remainder.startsWith("/report-definitions/")
                || remainder.equals("/report-obligations") || remainder.startsWith("/report-obligations/"))) {
            return List.of(PlatformPermissions.REPORTS_MANAGE, PlatformPermissions.REPORTS_RUN);
        }
        if (isGet && (remainder.equals("/report-runs") || (remainder.startsWith("/report-runs/") && !remainder.endsWith("/artifact")))) {
            return List.of(PlatformPermissions.REPORTS_RUN, PlatformPermissions.REPORTS_DOWNLOAD);
        }
        return List.of();
    }

    private static final Pattern ALERT_NAMED = Pattern.compile(
            "^/alerts/[0-9a-fA-F-]{36}$"
    );
    private static final Pattern ENTITY_IDENTIFIER_NAMED = Pattern.compile(
            "^/entities/[0-9a-fA-F-]{36}/identifiers/([0-9a-fA-F-]{36})$"
    );
    private static final Pattern NAMED_PARENT = Pattern.compile(
            "^/(sites|groups|tags|entities)/([0-9a-fA-F-]{36})(?:/.*)?$"
    );

    private static UUID extractResourceId(String remainder, ResourceType resourceType, UUID tenantId) {
        if (resourceType == ResourceType.TENANT) {
            return tenantId;
        }
        if(resourceType==ResourceType.CREDENTIAL) {
            var match=Pattern.compile("^/credential-profiles/([0-9a-fA-F-]{36})(?::(?:rotate|revoke))?$").matcher(remainder);
            return match.matches() ? UUID.fromString(match.group(1)) : null;
        }
        // ENTITY_IDENTIFIER decisions must use the identifier UUID, never the parent entity UUID.
        if (resourceType == ResourceType.ENTITY_IDENTIFIER) {
            Matcher identifier = ENTITY_IDENTIFIER_NAMED.matcher(remainder);
            if (identifier.matches()) {
                return UUID.fromString(identifier.group(1));
            }
            return null;
        }
        // /sites/{uuid}, /groups/{uuid}, /tags/{uuid}, /entities/{uuid} (parent for nested ops)
        Matcher m = NAMED_PARENT.matcher(remainder);
        if (m.matches()) {
            return UUID.fromString(m.group(2));
        }
        return null;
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
        return value.toLowerCase(Locale.ROOT).contains("%") ? value : value;
    }
}
