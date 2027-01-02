package com.platform.core.telemetry.read;

import com.platform.core.domain.DomainException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Bounded list of interface selectors observed in stored telemetry.
 * These are window-scoped observations. SNMP ifIndex is not a canonical interface identity
 * (REQ-SNMP-005), and SNMP and Agent observations are never merged here.
 */
public final class EntityInterfaceRead {

    private EntityInterfaceRead() {}

    public static final String IDENTITY_KIND = "STORED_TELEMETRY_OBSERVATION";

    static final String SQL = """
            SELECT tenant_id, entity_id, source, identity, max(ts) AS last_ts, groupUniqArray(metric_id) AS metric_ids
            FROM (
                SELECT tenant_id, entity_id,
                       if(metric_id IN ('system.network.rx.bytes', 'system.network.tx.bytes'), 'AGENT', 'SNMP') AS source,
                       if(metric_id IN ('system.network.rx.bytes', 'system.network.tx.bytes'), labels['interface'], arrayElement(splitByChar('.', metric_id), -1)) AS identity,
                       metric_id, ts
                FROM platform.metric_counter
                WHERE tenant_id = {tenant_id:String}
                  AND entity_id = {entity_id:String}
                  AND ts >= toDateTime64({from_ts:String}, 3, 'UTC')
                  AND ts < toDateTime64({to_ts:String}, 3, 'UTC')
                  AND (
                      (metric_id IN ('system.network.rx.bytes', 'system.network.tx.bytes') AND labels['interface'] != '')
                      OR (match(metric_id, '^[.]1[.]3[.]6[.]1[.]2[.]1[.]31[.]1[.]1[.]1[.](6|10)[.][1-9][0-9]{0,9}$')
                          AND toUInt64OrZero(arrayElement(splitByChar('.', metric_id), -1)) <= 2147483647)
                  )
                UNION ALL
                SELECT tenant_id, entity_id, 'SNMP' AS source,
                       arrayElement(splitByChar('.', metric_id), -1) AS identity,
                       metric_id, ts
                FROM platform.metric_numeric
                WHERE tenant_id = {tenant_id:String}
                  AND entity_id = {entity_id:String}
                  AND ts >= toDateTime64({from_ts:String}, 3, 'UTC')
                  AND ts < toDateTime64({to_ts:String}, 3, 'UTC')
                  AND match(metric_id, '^[.]1[.]3[.]6[.]1[.]2[.]1[.]2[.]2[.]1[.](8|10|16)[.][1-9][0-9]{0,9}$')
                  AND toUInt64OrZero(arrayElement(splitByChar('.', metric_id), -1)) <= 2147483647
            )
            GROUP BY tenant_id, entity_id, source, identity
            ORDER BY source ASC,
                     if(source = 'SNMP', length(identity), toUInt64(0)) ASC,
                     identity ASC
            LIMIT {row_limit:UInt32}
            FORMAT JSONEachRow
            """.trim();

    public record Query(UUID tenantId, UUID entityId, Instant fromInclusive, Instant toExclusive, int limit) {
        public Query {
            Objects.requireNonNull(tenantId, "tenantId");
            Objects.requireNonNull(entityId, "entityId");
            if (fromInclusive == null || toExclusive == null) {
                throw new DomainException("VALIDATION_FAILED", "from and to must be supplied together");
            }
            if (!toExclusive.isAfter(fromInclusive)) {
                throw new DomainException("VALIDATION_FAILED", "to must be strictly after from");
            }
            if (Duration.between(fromInclusive, toExclusive).compareTo(MetricObservationQuery.MAX_WINDOW) > 0) {
                throw new DomainException("QUERY_LIMIT_EXCEEDED", "time window must be at most 24 hours");
            }
            if (limit < 1 || limit > MetricObservationQuery.MAX_LIMIT) {
                throw new DomainException("QUERY_LIMIT_EXCEEDED",
                        "limit must be between 1 and " + MetricObservationQuery.MAX_LIMIT);
            }
        }

        /** Omitting both bounds reads the 24 hours ending now. */
        public static Query parse(UUID tenantId, UUID entityId, Instant from, Instant to, Integer limit, Instant now) {
            int resolved = limit == null ? MetricObservationQuery.DEFAULT_LIMIT : limit;
            if (from == null && to == null) {
                return new Query(tenantId, entityId, now.minus(MetricObservationQuery.MAX_WINDOW), now, resolved);
            }
            return new Query(tenantId, entityId, from, to, resolved);
        }
    }

    public record Metric(String metricId, String valueKind) {}

    public record Item(
            String source,
            Long ifIndex,
            String interfaceName,
            String lastObservedAt,
            List<Metric> metrics
    ) {}

    public record Page(List<Item> items, boolean truncated) {}

    static Item item(String source, String identity, Instant last, List<String> metricIds) {
        if (identity == null || identity.isEmpty()) {
            throw integrity();
        }
        Long ifIndex = null;
        String name = null;
        if ("SNMP".equals(source)) {
            if (!identity.matches("[1-9][0-9]{0,9}")) {
                throw integrity();
            }
            ifIndex = Long.parseLong(identity);
            if (ifIndex > AllowedMetricSelector.MAX_SNMP_INSTANCE) {
                throw integrity();
            }
        } else if ("AGENT".equals(source)) {
            name = identity;
        } else {
            throw integrity();
        }

        List<Metric> metrics = new ArrayList<>();
        for (String id : metricIds.stream().sorted().toList()) {
            MetricValueKind kind = null;
            if ("AGENT".equals(source)) {
                if (AllowedMetricSelector.AGENT_NETWORK_RX_BYTES.equals(id)
                        || AllowedMetricSelector.AGENT_NETWORK_TX_BYTES.equals(id)) {
                    kind = MetricValueKind.COUNTER64;
                }
            } else {
                for (String prefix : List.of(".1.3.6.1.2.1.31.1.1.1.6.", ".1.3.6.1.2.1.31.1.1.1.10.")) {
                    if (id.equals(prefix + identity)) {
                        kind = MetricValueKind.COUNTER64;
                    }
                }
                for (String prefix : List.of(".1.3.6.1.2.1.2.2.1.8.", ".1.3.6.1.2.1.2.2.1.10.", ".1.3.6.1.2.1.2.2.1.16.")) {
                    if (id.equals(prefix + identity)) {
                        kind = MetricValueKind.NUMERIC;
                    }
                }
            }
            if (kind == null || AllowedMetricSelector.find(id, kind).isEmpty()) {
                throw integrity();
            }
            metrics.add(new Metric(id, kind.name()));
        }
        return new Item(source, ifIndex, name, last.toString(), List.copyOf(metrics));
    }

    private static DomainException integrity() {
        return new DomainException("DATA_INTEGRITY_ERROR", "Telemetry store returned malformed observation data");
    }
}
