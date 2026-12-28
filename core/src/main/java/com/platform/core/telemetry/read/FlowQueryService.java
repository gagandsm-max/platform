package com.platform.core.telemetry.read;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Bounded read service for tenant-scoped top talkers and flow conversations.
 */
@Service
public class FlowQueryService {

    private final ClickHouseFlowReader flowReader;

    public FlowQueryService(ClickHouseFlowReader flowReader) {
        this.flowReader = flowReader;
    }

    public TopTalkersResult topTalkers(UUID tenantId, Instant from, Instant to, Integer limit, UUID exporterId) {
        FlowQuery query = FlowQuery.parse(tenantId, from, to, limit, exporterId, Instant.now());
        ClickHouseFlowReader.FlowPage<FlowTopTalkerRow> page = flowReader.readTopTalkers(query);
        return new TopTalkersResult(
                query.tenantId(),
                query.fromInclusive(),
                query.toExclusive(),
                query.limit(),
                query.exporterId(),
                ClickHouseFlowReader.SOURCE_VIEW,
                page.truncated(),
                page.items()
        );
    }

    public ConversationsResult conversations(UUID tenantId, Instant from, Instant to, Integer limit, UUID exporterId) {
        FlowQuery query = FlowQuery.parse(tenantId, from, to, limit, exporterId, Instant.now());
        ClickHouseFlowReader.FlowPage<FlowConversationRow> page = flowReader.readConversations(query);
        return new ConversationsResult(
                query.tenantId(),
                query.fromInclusive(),
                query.toExclusive(),
                query.limit(),
                query.exporterId(),
                ClickHouseFlowReader.SOURCE_VIEW,
                page.truncated(),
                page.items()
        );
    }

    public record TopTalkersResult(
            UUID tenantId,
            Instant from,
            Instant to,
            int limit,
            UUID exporterId,
            String sourceView,
            boolean truncated,
            List<FlowTopTalkerRow> items
    ) {
    }

    public record ConversationsResult(
            UUID tenantId,
            Instant from,
            Instant to,
            int limit,
            UUID exporterId,
            String sourceView,
            boolean truncated,
            List<FlowConversationRow> items
    ) {
    }
}
