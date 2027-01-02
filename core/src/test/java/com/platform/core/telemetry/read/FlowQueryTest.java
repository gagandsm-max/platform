package com.platform.core.telemetry.read;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FlowQueryTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final Instant FROM = Instant.parse("2026-12-28T09:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-28T10:00:00Z");

    @Test
    void defaultsAreSourceAndBytesWithBoundedLimit() {
        FlowQuery query = FlowQuery.parse(TENANT, FROM, TO, null, null, null);
        assertEquals(FlowQuery.Dimension.SOURCE, query.dimension());
        assertEquals(FlowQuery.RankMetric.BYTES, query.metric());
        assertEquals(FlowQuery.DEFAULT_LIMIT, query.limit());
    }

    @Test
    void rejectsMissingBoundsInvertedWindowOversizedWindowAndLimit() {
        assertEquals("VALIDATION_FAILED", assertThrows(DomainException.class,
                () -> FlowQuery.parse(TENANT, null, TO, null, null, null)).getCode());
        assertEquals("VALIDATION_FAILED", assertThrows(DomainException.class,
                () -> FlowQuery.parse(TENANT, TO, FROM, null, null, null)).getCode());
        assertEquals("QUERY_LIMIT_EXCEEDED", assertThrows(DomainException.class,
                () -> FlowQuery.parse(TENANT, FROM, FROM.plusSeconds(25 * 3600), null, null, null)).getCode());
        assertEquals("QUERY_LIMIT_EXCEEDED", assertThrows(DomainException.class,
                () -> FlowQuery.parse(TENANT, FROM, TO, null, null, 101)).getCode());
    }

    @Test
    void rejectsUnknownDimensionAndMetric() {
        assertEquals("VALIDATION_FAILED", assertThrows(DomainException.class,
                () -> FlowQuery.parse(TENANT, FROM, TO, "application", null, 10)).getCode());
        assertEquals("VALIDATION_FAILED", assertThrows(DomainException.class,
                () -> FlowQuery.parse(TENANT, FROM, TO, "source", "flows", 10)).getCode());
    }
}
