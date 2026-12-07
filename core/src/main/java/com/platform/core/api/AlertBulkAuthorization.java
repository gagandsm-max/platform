package com.platform.core.api;
import com.platform.core.domain.DomainException;
import com.platform.core.security.authorization.*;
import java.util.Locale;
import java.util.UUID;
/** Bulk payload actions retain the same authority as their individual endpoints. */
final class AlertBulkAuthorization {
    private AlertBulkAuthorization() {}
    static void require(PrincipalContext principal, UUID tenantId, String action) {
        Permission permission=switch(action==null ? "" : action.trim().toUpperCase(Locale.ROOT)) {
            case "ACKNOWLEDGE" -> PlatformPermissions.ALERTS_ACK;
            case "ASSIGN" -> PlatformPermissions.ALERTS_ASSIGN;
            case "RESOLVE", "CLOSE" -> PlatformPermissions.ALERTS_CLOSE;
            default -> throw new DomainException("VALIDATION_FAILED","Unsupported bulk action");
        };
        if(!new AuthorizationEvaluator().authorize(principal,new AuthorizationRequest(tenantId,permission,ResourceType.TENANT,tenantId)).allowed())
            throw new DomainException("SCOPE_NOT_AUTHORIZED","Bulk action requires its individual action permission");
    }
}
