package com.platform.core.domain.credential;
import java.time.Instant;
import java.util.*;
/** Secret reference and bounded public metadata only; no reusable material. */
public record CredentialProfile(UUID profileId,UUID tenantId,String type,String displayName,String status,
        long revision,Set<String> allowedSensorIds,Map<String,Object> nonsecretParameters,String createdBy,Instant updatedAt) {
    public CredentialProfile {allowedSensorIds=Set.copyOf(allowedSensorIds);nonsecretParameters=Map.copyOf(nonsecretParameters);}
}
