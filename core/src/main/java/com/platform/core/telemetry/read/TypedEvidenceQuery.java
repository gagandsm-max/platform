package com.platform.core.telemetry.read;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Tenant/entity authorization is established by the caller before this bounded historical read. */
public record TypedEvidenceQuery(UUID tenantId, UUID entityId, Family family,
                                 Instant fromInclusive, Instant toExclusive, int limit) {
    public enum Family { ICMP, FLOW, SYSLOG }
    public TypedEvidenceQuery {
        Objects.requireNonNull(tenantId);Objects.requireNonNull(entityId);Objects.requireNonNull(family);
        Objects.requireNonNull(fromInclusive);Objects.requireNonNull(toExclusive);
        if(!fromInclusive.isBefore(toExclusive) || Duration.between(fromInclusive,toExclusive).compareTo(Duration.ofDays(1))>0 || limit<1 || limit>100)
            throw new IllegalArgumentException("Typed evidence query requires a positive window <=24h and limit1..100");
    }
}
