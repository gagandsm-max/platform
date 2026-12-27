package com.platform.core.telemetry.read;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import com.platform.core.domain.health.TelemetryHealthEvidencePort;
import com.platform.core.ingestion.icmp.IcmpObservationDecoder;
import com.platform.core.ingestion.icmp.IcmpObservationV1;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded ClickHouse reader for per-entity telemetry health snapshots.
 * Reads ONLY canonical {@code FINAL} views ({@code platform.metric_numeric} and {@code platform.metric_counter}),
 * never {@code *_raw}, with static SQL and an absolute completion timeout.
 */
@Component
public class ClickHouseTelemetryHealthReader implements TelemetryHealthEvidencePort {

    private static final Logger log = LoggerFactory.getLogger(ClickHouseTelemetryHealthReader.class);
    private static final DateTimeFormatter CH_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
            .withZone(ZoneOffset.UTC);
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_ROWS_PER_BATCH = 2000;

    private final String baseUrl;
    private final String authHeader;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Duration requestTimeout;

    @Autowired
    public ClickHouseTelemetryHealthReader(
            @Value("${platform.clickhouse.host:clickhouse}") String host,
            @Value("${platform.clickhouse.port:8123}") int port,
            @Value("${platform.clickhouse.user:platform_app}") String user,
            @Value("${platform.clickhouse.password:platform_dev_ch_password_change_in_prod}") String password,
            ObjectMapper objectMapper
    ) {
        this(
                "http://" + host + ":" + port,
                basicAuth(user, password),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
                objectMapper,
                Duration.ofSeconds(4)
        );
    }

    ClickHouseTelemetryHealthReader(
            String baseUrl,
            String authHeader,
            HttpClient httpClient,
            ObjectMapper objectMapper,
            Duration requestTimeout
    ) {
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
        this.authHeader = Objects.requireNonNull(authHeader, "authHeader");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
    }

    @Override
    public TelemetryEvidenceBatch readLatestForEntities(
            UUID tenantId,
            List<UUID> entityIds,
            Instant fromInclusive,
            Instant toExclusive
    ) {
        if (tenantId == null || entityIds == null || entityIds.isEmpty()) {
            return new TelemetryEvidenceBatch(true, Map.of());
        }
        Map<UUID, EntityTelemetrySnapshot> merged = new LinkedHashMap<>();
        for (int start = 0; start < entityIds.size(); start += 200) {
            List<UUID> chunk = entityIds.subList(start, Math.min(entityIds.size(), start + 200));
            TelemetryEvidenceBatch batch = readChunkForEntities(tenantId, chunk, fromInclusive, toExclusive);
            if (!batch.storeAvailable()) {
                return new TelemetryEvidenceBatch(false, Map.of());
            }
            merged.putAll(batch.snapshotsByEntity());
        }
        return new TelemetryEvidenceBatch(true, merged);
    }

    private TelemetryEvidenceBatch readChunkForEntities(
            UUID tenantId,
            List<UUID> chunk,
            Instant fromInclusive,
            Instant toExclusive
    ) {
        String sql = buildStaticLatestSql();
        String uri = baseUrl
                + "/?param_tenant_id=" + enc(tenantId.toString())
                + "&param_entity_ids=" + enc(formatUuidArray(chunk))
                + "&param_from_ts=" + enc(CH_TS.format(fromInclusive))
                + "&param_to_ts=" + enc(CH_TS.format(toExclusive))
                + "&param_row_limit=" + MAX_ROWS_PER_BATCH
                + "&output_format_json_quote_64bit_integers=1"
                + "&max_execution_time=3";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(uri))
                .header("Authorization", authHeader)
                .header("Content-Type", "text/plain; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8))
                .build();

        long deadlineNanos = System.nanoTime() + requestTimeout.toNanos();
        CompletableFuture<HttpResponse<String>> future = httpClient.sendAsync(request, boundedStringHandler());
        try {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0L) {
                future.cancel(true);
                return new TelemetryEvidenceBatch(false, Map.of());
            }
            HttpResponse<String> response = future.get(remaining, TimeUnit.NANOSECONDS);
            if (response.statusCode() != 200
                    || response.headers().firstValue("X-ClickHouse-Exception-Code").isPresent()) {
                log.warn("ClickHouse health snapshot read failed status={}", response.statusCode());
                return new TelemetryEvidenceBatch(false, Map.of());
            }
            return new TelemetryEvidenceBatch(true, parseSnapshots(response.body()));
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return new TelemetryEvidenceBatch(false, Map.of());
        } catch (Exception ex) {
            future.cancel(true);
            log.warn("ClickHouse health snapshot unavailable failureClass={}", ex.getClass().getSimpleName());
            return new TelemetryEvidenceBatch(false, Map.of());
        }
    }

    /**
     * Static SQL querying latest metric & typed ICMP sample per (entity_id, metric_id/sensor_id)
     * across canonical FINAL views ({@code metric_numeric}, {@code metric_counter}, {@code icmp_observation}).
     */
    static String buildStaticLatestSql() {
        return """
                SELECT entity_id,
                       metric_id,
                       argMax(ts, ts) AS latest_ts,
                       argMax(value_num, ts) AS latest_value,
                       argMax(counter_raw, ts) AS latest_counter_value,
                       argMax(quality, ts) AS latest_quality,
                       argMax(sensor_id, ts) AS latest_sensor_id,
                       argMax(source_protocol, ts) AS latest_protocol,
                       count() AS sample_count
                  FROM (
                        SELECT entity_id, metric_id, ts, value AS value_num, '' AS counter_raw, quality, sensor_id, source_protocol
                          FROM platform.metric_numeric
                         WHERE tenant_id = {tenant_id:String}
                           AND has({entity_ids:Array(String)}, entity_id)
                           AND ts >= toDateTime64({from_ts:String}, 3, 'UTC')
                           AND ts < toDateTime64({to_ts:String}, 3, 'UTC')
                        UNION ALL
                        SELECT entity_id, metric_id, ts, toFloat64(value) AS value_num, toString(value) AS counter_raw, quality, sensor_id, source_protocol
                          FROM platform.metric_counter
                         WHERE tenant_id = {tenant_id:String}
                           AND has({entity_ids:Array(String)}, entity_id)
                           AND ts >= toDateTime64({from_ts:String}, 3, 'UTC')
                           AND ts < toDateTime64({to_ts:String}, 3, 'UTC')
                        UNION ALL
                        SELECT toString(entity_id) AS entity_id,
                               concat('icmp.observation@', sensor_id) AS metric_id,
                               toDateTime64(ts, 3, 'UTC') AS ts,
                               if(status = 'COLLECTED', 1.0, 0.0) AS value_num,
                               payload_json AS counter_raw,
                               multiIf(quality = 'GOOD', 1, quality = 'PARTIAL', 2, 0) AS quality,
                               sensor_id,
                               source_protocol
                          FROM platform.icmp_observation
                         WHERE tenant_id = toUUID({tenant_id:String})
                           AND has({entity_ids:Array(String)}, toString(entity_id))
                           AND ts >= toDateTime64({from_ts:String}, 3, 'UTC')
                           AND ts < toDateTime64({to_ts:String}, 3, 'UTC')
                  )
                 GROUP BY entity_id, metric_id
                 ORDER BY entity_id ASC, metric_id ASC
                 LIMIT {row_limit:UInt32}
                 FORMAT JSONEachRow
                """.trim();
    }

    public Map<UUID, EntityTelemetrySnapshot> parseSnapshots(String body) throws IOException {
        Map<UUID, Accumulator> byEntity = new LinkedHashMap<>();
        if (body == null || body.isBlank()) {
            return Map.of();
        }
        IcmpObservationDecoder icmpDecoder = new IcmpObservationDecoder(objectMapper);
        try (BufferedReader reader = new BufferedReader(new StringReader(body))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node = objectMapper.readTree(line);
                UUID entityId = UUID.fromString(node.path("entity_id").asText());
                String metricId = node.path("metric_id").asText();
                Instant latestTs = parseClickHouseTs(node.path("latest_ts").asText());
                double value = node.path("latest_value").asDouble();
                String counterRaw = node.path("latest_counter_value").asText("");
                int quality = node.path("latest_quality").asInt(0);
                String sensorId = node.path("latest_sensor_id").asText("");
                String protocol = node.path("latest_protocol").asText("");
                int count = node.path("sample_count").asInt(1);

                Accumulator acc = byEntity.computeIfAbsent(entityId, Accumulator::new);
                acc.sampleCount += Math.max(1, count);
                if (acc.latestTimestamp == null || latestTs.isAfter(acc.latestTimestamp)) {
                    acc.latestTimestamp = latestTs;
                    if (!sensorId.isBlank()) {
                        acc.latestSensorId = sensorId;
                    }
                    if (!protocol.isBlank()) {
                        acc.sourceProtocol = protocol;
                    }
                }

                if (metricId.startsWith("icmp.observation@")) {
                    projectTypedIcmpObservation(acc, icmpDecoder, sensorId, metricId, value, quality, counterRaw, latestTs);
                    continue;
                }

                acc.worstQuality = combineQuality(acc.worstQuality, quality);
                acc.metrics.put(metricId, value);
                acc.qualities.put(metricId, quality);
                if (latestTs != null) {
                    acc.metricTimestamps.put(metricId, latestTs);
                }
                if (!sensorId.isBlank()) {
                    acc.metricSensors.put(metricId, sensorId);
                }
                if (counterRaw != null && !counterRaw.isBlank()) {
                    acc.counters.put(metricId, counterRaw.trim());
                }
            }
        }
        Map<UUID, EntityTelemetrySnapshot> snapshots = new LinkedHashMap<>();
        for (Map.Entry<UUID, Accumulator> entry : byEntity.entrySet()) {
            Accumulator acc = entry.getValue();
            snapshots.put(entry.getKey(), new EntityTelemetrySnapshot(
                    entry.getKey(),
                    acc.sampleCount,
                    acc.latestTimestamp,
                    acc.worstQuality == -1 ? 0 : acc.worstQuality,
                    acc.latestSensorId,
                    acc.sourceProtocol,
                    acc.metrics,
                    acc.qualities,
                    acc.counters,
                    acc.metricTimestamps,
                    acc.metricSensors
            ));
        }
        return snapshots;
    }

    private static void projectTypedIcmpObservation(
            Accumulator acc,
            IcmpObservationDecoder icmpDecoder,
            String sensorId,
            String metricId,
            double fallbackReachable,
            int fallbackQuality,
            String payloadJson,
            Instant latestTs
    ) {
        String effectiveSensor = (sensorId != null && !sensorId.isBlank())
                ? sensorId.trim()
                : metricId.substring("icmp.observation@".length());
        double reachability = fallbackReachable;
        int projectedQuality = fallbackQuality;
        Double lossPct = null;
        Double avgRttMs = null;

        if (payloadJson != null && !payloadJson.isBlank()) {
            try {
                IcmpObservationV1 decoded = icmpDecoder.decode(payloadJson);
                String status = decoded.status();
                var ev = decoded.evidence();
                if ("COLLECTED".equals(status)) {
                    reachability = 1.0;
                    projectedQuality = 1;
                } else if ("COLLECTED_WITH_LOSS".equals(status)) {
                    if (ev != null && ev.received() > 0) {
                        reachability = 1.0;
                        projectedQuality = 2; // partial loss: target reachable, quality degraded
                    } else {
                        reachability = 0.0;
                        projectedQuality = (ev != null && ev.packetLossPct() != null && ev.packetLossPct() >= 100.0)
                                ? 1 // observed 100% loss without local collection error
                                : 0;
                    }
                } else {
                    // COLLECTION_FAILED or PARTIAL (ICMP_UNREACHABLE / socket error)
                    reachability = 0.0;
                    projectedQuality = 0;
                }
                if (ev != null) {
                    lossPct = ev.packetLossPct();
                    if (ev.avgRttMicros() != null) {
                        avgRttMs = ev.avgRttMicros() / 1000.0;
                    }
                }
            } catch (RuntimeException ex) {
                log.debug("Failed to decode typed ICMP payload for sensor={} failureClass={}",
                        effectiveSensor, ex.getClass().getSimpleName());
                reachability = 0.0;
                projectedQuality = 0;
            }
        }

        acc.worstQuality = combineQuality(acc.worstQuality, projectedQuality);
        String scopedReachKey = "icmp.reachability@" + effectiveSensor;
        acc.metrics.put(scopedReachKey, reachability);
        acc.qualities.put(scopedReachKey, projectedQuality);
        if (latestTs != null) {
            acc.metricTimestamps.put(scopedReachKey, latestTs);
        }
        if (!effectiveSensor.isBlank()) {
            acc.metricSensors.put(scopedReachKey, effectiveSensor);
        }
        // Preserve positive reachability if another vantage succeeded, and bind icmp.reachability's
        // own per-metric timestamp & sensor rather than falling back to unrelated entity telemetry.
        Double existingReach = acc.metrics.get("icmp.reachability");
        Instant existingReachTs = acc.metricTimestamps.get("icmp.reachability");
        boolean promoteAggregateReach = existingReach == null
                || reachability > existingReach
                || (Double.compare(reachability, existingReach) == 0
                && latestTs != null
                && (existingReachTs == null || latestTs.isAfter(existingReachTs)));
        if (promoteAggregateReach) {
            acc.metrics.put("icmp.reachability", reachability);
            acc.qualities.put("icmp.reachability", projectedQuality);
            if (latestTs != null) {
                acc.metricTimestamps.put("icmp.reachability", latestTs);
            }
            if (!effectiveSensor.isBlank()) {
                acc.metricSensors.put("icmp.reachability", effectiveSensor);
            }
        }
        if (lossPct != null) {
            acc.metrics.put("icmp.packet_loss_pct", lossPct);
            acc.qualities.put("icmp.packet_loss_pct", projectedQuality);
            if (latestTs != null) {
                acc.metricTimestamps.put("icmp.packet_loss_pct", latestTs);
            }
            if (!effectiveSensor.isBlank()) {
                acc.metricSensors.put("icmp.packet_loss_pct", effectiveSensor);
            }
        }
        if (avgRttMs != null) {
            acc.metrics.put("icmp.avg_rtt_ms", avgRttMs);
            acc.qualities.put("icmp.avg_rtt_ms", projectedQuality);
            if (latestTs != null) {
                acc.metricTimestamps.put("icmp.avg_rtt_ms", latestTs);
            }
            if (!effectiveSensor.isBlank()) {
                acc.metricSensors.put("icmp.avg_rtt_ms", effectiveSensor);
            }
        }
    }

    private static int combineQuality(int current, int next) {
        if (next == 2 || current == 2) {
            return 2; // DEGRADED takes precedence over UNKNOWN/GOOD
        }
        if (next == 0 || current == 0) {
            return 0; // UNKNOWN beats GOOD
        }
        return next == 1 ? 1 : current;
    }

    private static String formatUuidArray(List<UUID> entityIds) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < entityIds.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('\'').append(entityIds.get(i)).append('\'');
        }
        sb.append(']');
        return sb.toString();
    }

    private static Instant parseClickHouseTs(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            return Instant.parse(trimmed.replace(' ', 'T') + "Z");
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String basicAuth(String user, String password) {
        String raw = (user == null ? "" : user) + ":" + (password == null ? "" : password);
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static HttpResponse.BodyHandler<String> boundedStringHandler() {
        return responseInfo -> new HttpResponse.BodySubscriber<>() {
            private final CompletableFuture<String> bodyFuture = new CompletableFuture<>();
            private final ByteArrayOutputStream out = new ByteArrayOutputStream();
            private final AtomicBoolean done = new AtomicBoolean(false);
            private Flow.Subscription subscription;

            @Override
            public void onSubscribe(Flow.Subscription s) {
                this.subscription = s;
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(List<ByteBuffer> items) {
                if (done.get()) {
                    return;
                }
                for (ByteBuffer buf : items) {
                    int len = buf.remaining();
                    if (out.size() + len > MAX_RESPONSE_BYTES) {
                        done.set(true);
                        subscription.cancel();
                        bodyFuture.completeExceptionally(new IOException("ClickHouse response exceeded limit"));
                        return;
                    }
                    byte[] arr = new byte[len];
                    buf.get(arr);
                    out.write(arr, 0, arr.length);
                }
            }

            @Override
            public void onError(Throwable throwable) {
                if (done.compareAndSet(false, true)) {
                    bodyFuture.completeExceptionally(throwable);
                }
            }

            @Override
            public void onComplete() {
                if (done.compareAndSet(false, true)) {
                    bodyFuture.complete(out.toString(StandardCharsets.UTF_8));
                }
            }

            @Override
            public java.util.concurrent.CompletionStage<String> getBody() {
                return bodyFuture;
            }
        };
    }

    private static final class Accumulator {
        int sampleCount;
        Instant latestTimestamp;
        int worstQuality = -1;
        String latestSensorId;
        String sourceProtocol;
        final Map<String, Double> metrics = new HashMap<>();
        final Map<String, Integer> qualities = new HashMap<>();
        final Map<String, String> counters = new HashMap<>();
        final Map<String, Instant> metricTimestamps = new HashMap<>();
        final Map<String, String> metricSensors = new HashMap<>();

        Accumulator(UUID ignored) {
        }
    }
}
