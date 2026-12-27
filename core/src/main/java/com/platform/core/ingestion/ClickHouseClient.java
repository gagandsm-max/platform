package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.dto.CanonicalCounterObservation;
import com.platform.core.ingestion.dto.CanonicalObservation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
public class ClickHouseClient {
    private static final Logger log = LoggerFactory.getLogger(ClickHouseClient.class);
    private static final DateTimeFormatter CH_TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
            .withZone(java.time.ZoneOffset.UTC);

    private final String baseUrl;
    private final String authHeader;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final IngestionMetrics metrics;

    public ClickHouseClient(
            @Value("${platform.clickhouse.host:clickhouse}") String host,
            @Value("${platform.clickhouse.port:8123}") int port,
            @Value("${platform.clickhouse.user:platform_app}") String user,
            @Value("${platform.clickhouse.password:platform_dev_ch_password_change_in_prod}") String password,
            ObjectMapper objectMapper,
            IngestionMetrics metrics
    ) {
        this.baseUrl = "http://" + host + ":" + port;
        String creds = user + ":" + password;
        this.authHeader = "Basic " + Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        this.objectMapper = objectMapper;
        this.metrics = metrics;
    }

    public void insertNumericBatch(List<CanonicalObservation> observations) throws Exception {
        if (observations == null || observations.isEmpty()) {
            return;
        }

        long startTime = System.currentTimeMillis();
        StringBuilder body = new StringBuilder();
        for (CanonicalObservation obs : observations) {
            Objects.requireNonNull(obs.tenantId(), "Canonical observation tenantId must not be null");
            Objects.requireNonNull(obs.entityId(), "Canonical observation entityId must not be null");
            Objects.requireNonNull(obs.metricId(), "Canonical observation metricId must not be null");
            Objects.requireNonNull(obs.sensorId(), "Canonical observation sensorId must not be null");
            Objects.requireNonNull(obs.timestamp(), "Canonical observation timestamp must not be null");
            Objects.requireNonNull(obs.sequenceId(), "Canonical observation sequenceId must not be null");
            Objects.requireNonNull(obs.sourceProtocol(), "Canonical observation sourceProtocol must not be null");

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tenant_id", obs.tenantId());
            row.put("entity_id", obs.entityId());
            row.put("metric_id", obs.metricId());
            row.put("sensor_id", obs.sensorId());
            row.put("ts", CH_TIMESTAMP_FORMAT.format(obs.timestamp()));
            row.put("value", obs.value());
            row.put("quality", obs.quality());
            row.put("flags", obs.flags());
            row.put("sequence_id", obs.sequenceId());
            row.put("source_protocol", obs.sourceProtocol());
            row.put("labels", obs.labels() == null ? Map.of() : obs.labels());
            row.put("unit", obs.unit());

            body.append(objectMapper.writeValueAsString(row)).append("\n");
        }

        postInsert("platform.metric_numeric_raw", body.toString(), observations.size(), startTime);
    }

    /**
     * Inserts exact Counter64 rows. The UInt64 value is sent as a decimal string so
     * HTTP JSON cannot lose precision above 2^53.
     */
    public void insertCounterBatch(List<CanonicalCounterObservation> observations) throws Exception {
        if (observations == null || observations.isEmpty()) {
            return;
        }

        long startTime = System.currentTimeMillis();
        StringBuilder body = new StringBuilder();
        for (CanonicalCounterObservation obs : observations) {
            Objects.requireNonNull(obs.tenantId(), "Counter observation tenantId must not be null");
            Objects.requireNonNull(obs.entityId(), "Counter observation entityId must not be null");
            Objects.requireNonNull(obs.metricId(), "Counter observation metricId must not be null");
            Objects.requireNonNull(obs.sensorId(), "Counter observation sensorId must not be null");
            Objects.requireNonNull(obs.timestamp(), "Counter observation timestamp must not be null");
            Objects.requireNonNull(obs.sequenceId(), "Counter observation sequenceId must not be null");
            Objects.requireNonNull(obs.sourceProtocol(), "Counter observation sourceProtocol must not be null");
            Objects.requireNonNull(obs.counterValue(), "Counter observation counterValue must not be null");

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tenant_id", obs.tenantId());
            row.put("entity_id", obs.entityId());
            row.put("metric_id", obs.metricId());
            row.put("sensor_id", obs.sensorId());
            row.put("ts", CH_TIMESTAMP_FORMAT.format(obs.timestamp()));
            row.put("value", obs.counterValue());
            row.put("quality", obs.quality());
            row.put("flags", obs.flags());
            row.put("sequence_id", obs.sequenceId());
            row.put("source_protocol", obs.sourceProtocol());
            row.put("labels", obs.labels() == null ? Map.of() : obs.labels());

            body.append(objectMapper.writeValueAsString(row)).append("\n");
        }

        postInsert("platform.metric_counter_raw", body.toString(), observations.size(), startTime);
    }

    /** Source-faithful evidence rows; replay collapse is scoped to immutable sequence identity. */
    public void insertTypedBatch(List<com.platform.core.ingestion.typed.CanonicalTypedObservation> observations) throws Exception {
        if (observations == null || observations.isEmpty()) return;
        var decoder = new com.platform.core.ingestion.typed.TypedEvidenceDecoder(objectMapper);
        Map<String,StringBuilder> rows = new LinkedHashMap<>();
        Map<String,Integer> counts = new LinkedHashMap<>();
        for (var obs : observations) {
            decoder.validateStored(obs);
            String table = switch(obs.topic()) {
                case "telemetry.event.v1" -> "platform.icmp_observation_raw";
                case "telemetry.flow.v1" -> "platform.flow_evidence_raw";
                case "telemetry.log.v1" -> "platform.syslog_event_raw";
                default -> throw new IllegalArgumentException("Unsupported typed evidence destination");
            };
            Map<String,Object> row = new LinkedHashMap<>();
            row.put("tenant_id",obs.tenantId());row.put("entity_id",obs.entityId());row.put("sensor_id",obs.sensorId());
            row.put("sequence_id",obs.sequenceId());row.put("ts",DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSSSS").withZone(java.time.ZoneOffset.UTC).format(obs.timestamp()));
            row.put("record_type",obs.recordType());row.put("source_protocol",obs.sourceProtocol());
            row.put("quality",obs.quality());row.put("status",obs.status());row.put("payload_json",obs.payloadJson());
            rows.computeIfAbsent(table,key -> new StringBuilder()).append(objectMapper.writeValueAsString(row)).append("\n");
            counts.merge(table,1,Integer::sum);
        }
        for (var entry : rows.entrySet()) postInsert(entry.getKey(),entry.getValue().toString(),counts.get(entry.getKey()),System.currentTimeMillis());
    }

    private void postInsert(String table, String jsonEachRowBody, int count, long startTime) throws Exception {
        URI uri = URI.create(baseUrl + "/?query=INSERT+INTO+" + table + "+FORMAT+JSONEachRow");
        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", authHeader)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonEachRowBody, StandardCharsets.UTF_8))
                .build();

        var exchange = httpClient.sendAsync(request,
                com.platform.core.telemetry.read.ClickHouseMetricObservationReader.boundedStringHandler(64 * 1024));
        final HttpResponse<String> response;
        try {
            response = exchange.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            exchange.cancel(true);Thread.currentThread().interrupt();throw e;
        } catch (Exception e) {exchange.cancel(true);throw e;}
        if (response.headers().firstValue("X-ClickHouse-Exception-Code").filter(code -> !"0".equals(code)).isPresent())
            throw new RuntimeException("ClickHouse insert reported an exception");
        if (response.statusCode() != 200) {
            metrics.recordClickHouseFailure(com.platform.core.logging.CoreSupportabilityEventCodes.CLICKHOUSE_INSERT_FAILED);
            throw new RuntimeException("ClickHouse insert failed with status " + response.statusCode());
        }

        // A 200 response is insufficient if the server streams a trailing exception.
        // Inserts have no result set; consume the complete body and accept only an empty response.
        if (response.body() != null && !response.body().isBlank()) {
            metrics.recordClickHouseFailure(com.platform.core.logging.CoreSupportabilityEventCodes.CLICKHOUSE_INSERT_FAILED);
            throw new RuntimeException("ClickHouse insert returned an unexpected response body");
        }
        long durationMs = System.currentTimeMillis() - startTime;
        metrics.recordClickHouseInsert(count, durationMs);
        log.debug("Successfully inserted {} observations into ClickHouse {} ({}ms)",
                count, table, durationMs);
    }
}
