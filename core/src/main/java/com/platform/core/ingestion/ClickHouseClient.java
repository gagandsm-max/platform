package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.dto.CanonicalCounterObservation;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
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

    /**
     * Inserts canonical flow tuples into platform.flow_record_raw, preserving exact
     * observed_bytes / observed_packets separate from nullable estimated_* columns.
     */
    public void insertFlowBatch(List<CanonicalFlowRecord> flows) throws Exception {
        if (flows == null || flows.isEmpty()) {
            return;
        }

        long startTime = System.currentTimeMillis();
        StringBuilder body = new StringBuilder();
        for (CanonicalFlowRecord flow : flows) {
            Objects.requireNonNull(flow.tenantId(), "Canonical flow tenantId must not be null");
            Objects.requireNonNull(flow.exporterId(), "Canonical flow exporterId must not be null");
            Objects.requireNonNull(flow.sensorId(), "Canonical flow sensorId must not be null");
            Objects.requireNonNull(flow.sequenceId(), "Canonical flow sequenceId must not be null");
            Objects.requireNonNull(flow.protocol(), "Canonical flow protocol must not be null");
            Objects.requireNonNull(flow.eventTime(), "Canonical flow eventTime must not be null");
            Objects.requireNonNull(flow.ingestTime(), "Canonical flow ingestTime must not be null");

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tenant_id", flow.tenantId());
            row.put("exporter_id", flow.exporterId());
            row.put("observation_domain", flow.observationDomain());
            row.put("ingress_context_id", flow.ingressContextId());
            row.put("sensor_id", flow.sensorId());
            row.put("sequence_id", flow.sequenceId());
            row.put("protocol", flow.protocol());
            row.put("event_time", CH_TIMESTAMP_FORMAT.format(flow.eventTime()));
            row.put("ingest_time", CH_TIMESTAMP_FORMAT.format(flow.ingestTime()));
            row.put("src_ip", flow.srcIp());
            row.put("dst_ip", flow.dstIp());
            row.put("src_port", flow.srcPort());
            row.put("dst_port", flow.dstPort());
            row.put("proto", flow.proto());
            row.put("in_if", flow.inIf());
            row.put("out_if", flow.outIf());
            row.put("observed_bytes", flow.observedBytes());
            row.put("observed_packets", flow.observedPackets());
            row.put("flow_count", flow.flowCount());
            row.put("tcp_flags", flow.tcpFlags());
            row.put("sampling_state", flow.samplingState());
            row.put("sampling_rate", flow.samplingRate());
            row.put("sampling_cohort_id", flow.samplingCohortId());
            row.put("direction", flow.direction());
            row.put("estimated_bytes", flow.estimatedBytes());
            row.put("estimated_packets", flow.estimatedPackets());
            row.put("template_id", flow.templateId());
            row.put("quality", flow.quality());

            body.append(objectMapper.writeValueAsString(row)).append("\n");
        }

        postInsert("platform.flow_record_raw", body.toString(), flows.size(), startTime);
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

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            metrics.recordClickHouseFailure(com.platform.core.logging.CoreSupportabilityEventCodes.CLICKHOUSE_INSERT_FAILED);
            throw new RuntimeException("ClickHouse insert failed with status " + response.statusCode());
        }

        long durationMs = System.currentTimeMillis() - startTime;
        metrics.recordClickHouseInsert(count, durationMs);
        log.debug("Successfully inserted {} observations into ClickHouse {} ({}ms)",
                count, table, durationMs);
    }
}
