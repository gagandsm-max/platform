package com.platform.core.domain.provisioningprofile;

import java.util.UUID;

/** Immutable caller identity, not a permission. Each compiled authority owns its scope checks. */
public record AdmissionScope(UUID tenant,UUID entity,String sensor,UUID profileId,long profileVersion,
                             String profileDigest,String planSha256) {}
