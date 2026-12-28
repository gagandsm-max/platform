package com.platform.core.telemetry.read;

import com.platform.core.domain.DomainException;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Validated, bounded flow analytics read request scoped to a single tenant and time range.
 */
public record FlowQuery(
        UUID tenantId,
        Instant fromInclusive,
        Instant toExclusive,
        int limit,
        UUID exporterId
) {
    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 100;
    public static final Duration MAX_WINDOW = Duration.ofHours(24);
    public static final Duration DEFAULT_WINDOW = Duration.ofHours(1);

    public FlowQuery {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(fromInclusive, "fromInclusive");
        Objects.requireNonNull(toExclusive, "toExclusive");
        if (!toExclusive.isAfter(fromInclusive)) {
            throw new DomainException("VALIDATION_FAILED", "to must be strictly after from");
        }
        if (Duration.between(fromInclusive, toExclusive).compareTo(MAX_WINDOW) > 0) {
            throw new DomainException("QUERY_LIMIT_EXCEEDED",
                    "time window must be at most " + MAX_WINDOW.toHours() + " hours");
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new DomainException("QUERY_LIMIT_EXCEEDED",
                    "limit must be between 1 and " + MAX_LIMIT);
        }
    }

    public static FlowQuery parse(
            UUID tenantId,
            Instant from,
            Instant to,
            Integer limit,
            UUID exporterId,
            Instant now
    ) {
        Instant resolvedNow = now == null ? Instant.now() : now;
        Instant resolvedTo = to != null ? to : resolvedNow;
        Instant resolvedFrom = from != null ? from : resolvedTo.minus(DEFAULT_WINDOW);
        int resolvedLimit = limit == null ? DEFAULT_LIMIT : limit;
        return new FlowQuery(tenantId, resolvedFrom, resolvedTo, resolvedLimit, exporterId);
    }
}
