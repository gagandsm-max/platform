package com.platform.core.telemetry.read;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Bounded tenant-scoped Top Talkers read over the canonical flow FINAL view.
 */
@Service
public class FlowQueryService {

    private final ClickHouseFlowReader flowReader;

    public FlowQueryService(ClickHouseFlowReader flowReader) {
        this.flowReader = flowReader;
    }

    public TopTalkersResult topTalkers(
            UUID tenantId,
            Instant from,
            Instant to,
            String dimension,
            String metric,
            Integer limit
    ) {
        FlowQuery query = FlowQuery.parse(tenantId, from, to, dimension, metric, limit);
        ClickHouseFlowReader.FlowPage page = flowReader.readTopTalkers(query);
        return new TopTalkersResult(
                query.tenantId(),
                query.fromInclusive().toString(),
                query.toExclusive().toString(),
                query.dimension().name(),
                query.metric().name(),
                query.limit(),
                ClickHouseFlowReader.SOURCE_VIEW,
                "observed",
                page.truncated(),
                page.items()
        );
    }

    public record TopTalkersResult(
            UUID tenantId,
            String from,
            String to,
            String dimension,
            String metric,
            int limit,
            String sourceView,
            String counterClass,
            boolean truncated,
            List<FlowTalkerRow> items
    ) {
    }
}
