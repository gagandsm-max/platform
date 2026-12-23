package com.platform.core.domain.licensing.engineering;

import java.util.UUID;

/** Result returned by {@link EngineeringContextService#installOrSupersede}. */
public record ContextInstallResult(
        UUID contextUuid,
        long contextRevision,
        String headState,
        String contextSha256,
        ContextClockBounds clockBounds,
        boolean idempotentReplay
) {}
