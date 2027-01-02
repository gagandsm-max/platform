package com.platform.core.telemetry.read;

import com.platform.core.domain.DomainException;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Validated, bounded Top Talkers read. Bounds are enforced before any ClickHouse call.
 * The query reads observed counters only; it does not invent estimated totals.
 */
public record FlowQuery(
        UUID tenantId,
        Instant fromInclusive,
        Instant toExclusive,
        Dimension dimension,
        RankMetric metric,
        int limit
) {
    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 100;
    public static final Duration MAX_WINDOW = Duration.ofHours(24);

    public enum Dimension {
        SOURCE,
        DESTINATION,
        CONVERSATION,
        PORT_PROTOCOL
    }

    public enum RankMetric {
        BYTES,
        PACKETS
    }

    public FlowQuery {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(fromInclusive, "fromInclusive");
        Objects.requireNonNull(toExclusive, "toExclusive");
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(metric, "metric");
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
            String dimensionRaw,
            String metricRaw,
            Integer limit
    ) {
        if (from == null || to == null) {
            throw new DomainException("VALIDATION_FAILED", "from and to Instant bounds are required");
        }
        return new FlowQuery(
                tenantId,
                from,
                to,
                parseDimension(dimensionRaw),
                parseMetric(metricRaw),
                limit == null ? DEFAULT_LIMIT : limit
        );
    }

    private static Dimension parseDimension(String raw) {
        if (raw == null || raw.isBlank()) {
            return Dimension.SOURCE;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "source", "sources" -> Dimension.SOURCE;
            case "destination", "destinations" -> Dimension.DESTINATION;
            case "conversation", "conversations" -> Dimension.CONVERSATION;
            case "port_protocol", "ports", "protocols" -> Dimension.PORT_PROTOCOL;
            default -> throw new DomainException("VALIDATION_FAILED",
                    "dimension must be source, destination, conversation, or port_protocol");
        };
    }

    private static RankMetric parseMetric(String raw) {
        if (raw == null || raw.isBlank()) {
            return RankMetric.BYTES;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "bytes" -> RankMetric.BYTES;
            case "packets" -> RankMetric.PACKETS;
            default -> throw new DomainException("VALIDATION_FAILED", "metric must be bytes or packets");
        };
    }
}
