package com.platform.core.telemetry.read;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigInteger;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Parameterized ClickHouse reader querying the canonical {@code platform.flow_record}
 * FINAL view for bounded top-talker and conversation rollups.
 */
@Component
public class ClickHouseFlowReader {
    private static final Logger log = LoggerFactory.getLogger(ClickHouseFlowReader.class);
    static final String SOURCE_VIEW = "platform.flow_record";
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);
    static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final String CH_EXCEPTION_CODE_HEADER = "X-ClickHouse-Exception-Code";

    private final String baseUrl;
    private final String authHeader;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Duration requestTimeout;

    @Autowired
    public ClickHouseFlowReader(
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
                DEFAULT_TIMEOUT
        );
    }

    ClickHouseFlowReader(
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

    public record FlowPage<T>(List<T> items, boolean truncated) {
    }

    public FlowPage<FlowTopTalkerRow> readTopTalkers(FlowQuery query) {
        boolean filterExporter = query.exporterId() != null;
        String sql = buildTopTalkersSql(filterExporter);
        String body = executeQuery(query, sql);
        List<FlowTopTalkerRow> rows = parseRows(body, query.limit() + 1, this::parseTopTalkerRow);
        boolean truncated = rows.size() > query.limit();
        List<FlowTopTalkerRow> selected = truncated ? List.copyOf(rows.subList(0, query.limit())) : List.copyOf(rows);
        return new FlowPage<>(selected, truncated);
    }

    public FlowPage<FlowConversationRow> readConversations(FlowQuery query) {
        boolean filterExporter = query.exporterId() != null;
        String sql = buildConversationsSql(filterExporter);
        String body = executeQuery(query, sql);
        List<FlowConversationRow> rows = parseRows(body, query.limit() + 1, this::parseConversationRow);
        boolean truncated = rows.size() > query.limit();
        List<FlowConversationRow> selected = truncated ? List.copyOf(rows.subList(0, query.limit())) : List.copyOf(rows);
        return new FlowPage<>(selected, truncated);
    }

    static String buildTopTalkersSql(boolean filterExporter) {
        String exporterClause = filterExporter ? "\n          AND exporter_id = {exporter_id:String}" : "";
        return """
                SELECT
                  ip,
                  toUInt64(sum(tx_bytes)) AS tx_bytes,
                  toUInt64(sum(rx_bytes)) AS rx_bytes,
                  toUInt64(sum(tx_bytes) + sum(rx_bytes)) AS observed_bytes,
                  toUInt64(sum(observed_packets)) AS observed_packets,
                  toUInt64(sum(flow_count)) AS flow_count,
                  countIf(sampling_state = 'SAMPLED_KNOWN') AS sampled_known_rows,
                  countIf(sampling_state = 'SAMPLED_UNKNOWN') AS sampled_unknown_rows,
                  toUInt64(sum(if(sampling_state = 'SAMPLED_KNOWN', coalesce(estimated_bytes, toUInt64(0)), observed_bytes))) AS estimated_bytes_total,
                  toUInt64(sum(if(sampling_state = 'SAMPLED_KNOWN', coalesce(estimated_packets, toUInt64(0)), observed_packets))) AS estimated_packets_total
                FROM (
                  SELECT src_ip AS ip, observed_bytes AS tx_bytes, toUInt64(0) AS rx_bytes, observed_packets, flow_count, sampling_state, estimated_bytes, estimated_packets
                  FROM platform.flow_record
                  WHERE tenant_id = {tenant_id:String}
                    AND event_time >= toDateTime64({from_ts:String}, 3, 'UTC')
                    AND event_time < toDateTime64({to_ts:String}, 3, 'UTC')%s
                  UNION ALL
                  SELECT dst_ip AS ip, toUInt64(0) AS tx_bytes, observed_bytes AS rx_bytes, observed_packets, flow_count, sampling_state, estimated_bytes, estimated_packets
                  FROM platform.flow_record
                  WHERE tenant_id = {tenant_id:String}
                    AND event_time >= toDateTime64({from_ts:String}, 3, 'UTC')
                    AND event_time < toDateTime64({to_ts:String}, 3, 'UTC')%s
                )
                GROUP BY ip
                ORDER BY observed_bytes DESC, ip ASC
                LIMIT {row_limit:UInt32}
                FORMAT JSONEachRow
                """.formatted(exporterClause, exporterClause).trim();
    }

    static String buildConversationsSql(boolean filterExporter) {
        String exporterClause = filterExporter ? "\n  AND exporter_id = {exporter_id:String}" : "";
        return """
                SELECT
                  src_ip,
                  dst_ip,
                  src_port,
                  dst_port,
                  proto,
                  any(protocol) AS protocol,
                  toUInt64(sum(observed_bytes)) AS observed_bytes,
                  toUInt64(sum(observed_packets)) AS observed_packets,
                  toUInt64(sum(flow_count)) AS flow_count,
                  countIf(sampling_state = 'SAMPLED_KNOWN') AS sampled_known_rows,
                  countIf(sampling_state = 'SAMPLED_UNKNOWN') AS sampled_unknown_rows,
                  toUInt64(sum(if(sampling_state = 'SAMPLED_KNOWN', coalesce(estimated_bytes, toUInt64(0)), observed_bytes))) AS estimated_bytes_total,
                  toUInt64(sum(if(sampling_state = 'SAMPLED_KNOWN', coalesce(estimated_packets, toUInt64(0)), observed_packets))) AS estimated_packets_total
                FROM platform.flow_record
                WHERE tenant_id = {tenant_id:String}
                  AND event_time >= toDateTime64({from_ts:String}, 3, 'UTC')
                  AND event_time < toDateTime64({to_ts:String}, 3, 'UTC')%s
                GROUP BY src_ip, dst_ip, src_port, dst_port, proto
                ORDER BY observed_bytes DESC, src_ip ASC, dst_ip ASC, src_port ASC, dst_port ASC, proto ASC
                LIMIT {row_limit:UInt32}
                FORMAT JSONEachRow
                """.formatted(exporterClause).trim();
    }

    private String executeQuery(FlowQuery query, String sql) {
        int fetchLimit = query.limit() + 1;
        StringBuilder uri = new StringBuilder(baseUrl)
                .append("/?param_tenant_id=").append(enc(query.tenantId().toString()))
                .append("&param_from_ts=").append(enc(ClickHouseMetricObservationReader.formatClickHouseBound(query.fromInclusive())))
                .append("&param_to_ts=").append(enc(ClickHouseMetricObservationReader.formatClickHouseBound(query.toExclusive())))
                .append("&param_row_limit=").append(fetchLimit)
                .append("&output_format_json_quote_64bit_integers=1")
                .append("&max_execution_time=4");
        if (query.exporterId() != null) {
            uri.append("&param_exporter_id=").append(enc(query.exporterId().toString()));
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(uri.toString()))
                .header("Authorization", authHeader)
                .header("Content-Type", "text/plain; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8))
                .build();

        long deadlineNanos = System.nanoTime() + requestTimeout.toNanos();
        CompletableFuture<HttpResponse<String>> future = httpClient.sendAsync(
                request, ClickHouseMetricObservationReader.boundedStringHandler(MAX_RESPONSE_BYTES));
        try {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0L) {
                future.cancel(true);
                throw unavailable();
            }
            HttpResponse<String> response = future.get(remaining, TimeUnit.NANOSECONDS);
            if (response.statusCode() != 200) {
                log.warn("ClickHouse flow read failed status={}", response.statusCode());
                throw unavailable();
            }
            assertNoClickHouseExceptionMetadata(response);
            return response.body();
        } catch (DomainException ex) {
            throw ex;
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw unavailable();
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof DomainException domain) {
                throw domain;
            }
            if (cause instanceof ClickHouseMetricObservationReader.ResponseBoundExceededException) {
                throw malformed();
            }
            if (cause instanceof HttpTimeoutException || cause instanceof ConnectException || cause instanceof TimeoutException) {
                log.warn("ClickHouse flow read unavailable failureClass={}", cause.getClass().getSimpleName());
                throw unavailable();
            }
            log.warn("ClickHouse flow read unavailable failureClass={}", cause.getClass().getSimpleName());
            throw unavailable();
        } catch (Exception ex) {
            future.cancel(true);
            log.warn("ClickHouse flow read unavailable failureClass={}", ex.getClass().getSimpleName());
            throw unavailable();
        }
    }

    @FunctionalInterface
    private interface RowParser<T> {
        T parse(JsonNode node);
    }

    private <T> List<T> parseRows(String body, int maxRows, RowParser<T> parser) {
        List<T> rows = new ArrayList<>();
        if (body == null || body.isBlank()) {
            return rows;
        }
        try (BufferedReader reader = new BufferedReader(new StringReader(body))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                if (rows.size() >= maxRows) {
                    throw malformed();
                }
                rows.add(parseLine(line, parser));
            }
            return rows;
        } catch (DomainException ex) {
            throw ex;
        } catch (IOException ex) {
            throw malformed();
        }
    }

    private <T> T parseLine(String line, RowParser<T> rowParser) {
        try (JsonParser parser = objectMapper.getFactory().createParser(line)) {
            JsonNode node = objectMapper.readTree(parser);
            if (node == null || !node.isObject() || parser.nextToken() != null) {
                throw malformed();
            }
            return rowParser.parse(node);
        } catch (DomainException ex) {
            throw ex;
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            throw malformed();
        } catch (IOException ex) {
            throw malformed();
        }
    }

    private FlowTopTalkerRow parseTopTalkerRow(JsonNode node) {
        String ip = requireText(node, "ip");
        long txBytes = parseNonNegativeLong(node, "tx_bytes");
        long rxBytes = parseNonNegativeLong(node, "rx_bytes");
        long observedBytes = parseNonNegativeLong(node, "observed_bytes");
        long observedPackets = parseNonNegativeLong(node, "observed_packets");
        long flowCount = parseNonNegativeLong(node, "flow_count");
        long sampledKnown = parseNonNegativeLong(node, "sampled_known_rows");
        long sampledUnknown = parseNonNegativeLong(node, "sampled_unknown_rows");
        boolean hasKnown = sampledKnown > 0;
        boolean hasUnknown = sampledUnknown > 0;
        Long estBytes = (hasKnown && !hasUnknown) ? parseNonNegativeLong(node, "estimated_bytes_total") : null;
        Long estPackets = (hasKnown && !hasUnknown) ? parseNonNegativeLong(node, "estimated_packets_total") : null;
        return new FlowTopTalkerRow(
                ip, observedBytes, txBytes, rxBytes, observedPackets, flowCount,
                estBytes, estPackets, hasKnown, hasUnknown
        );
    }

    private FlowConversationRow parseConversationRow(JsonNode node) {
        String srcIp = requireText(node, "src_ip");
        String dstIp = requireText(node, "dst_ip");
        int srcPort = node.path("src_port").asInt(-1);
        int dstPort = node.path("dst_port").asInt(-1);
        int proto = node.path("proto").asInt(-1);
        if (srcPort < 0 || dstPort < 0 || proto < 0) {
            throw malformed();
        }
        String protocol = requireText(node, "protocol");
        long observedBytes = parseNonNegativeLong(node, "observed_bytes");
        long observedPackets = parseNonNegativeLong(node, "observed_packets");
        long flowCount = parseNonNegativeLong(node, "flow_count");
        long sampledKnown = parseNonNegativeLong(node, "sampled_known_rows");
        long sampledUnknown = parseNonNegativeLong(node, "sampled_unknown_rows");
        boolean hasKnown = sampledKnown > 0;
        boolean hasUnknown = sampledUnknown > 0;
        Long estBytes = (hasKnown && !hasUnknown) ? parseNonNegativeLong(node, "estimated_bytes_total") : null;
        Long estPackets = (hasKnown && !hasUnknown) ? parseNonNegativeLong(node, "estimated_packets_total") : null;
        return new FlowConversationRow(
                srcIp, dstIp, srcPort, dstPort, proto, protocol,
                observedBytes, observedPackets, flowCount,
                estBytes, estPackets, hasKnown, hasUnknown
        );
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull() || child.asText("").isBlank()) {
            throw malformed();
        }
        return child.asText();
    }

    private static long parseNonNegativeLong(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            throw malformed();
        }
        try {
            long val = child.isNumber() ? child.asLong() : Long.parseLong(child.asText().trim());
            if (val < 0L) {
                throw malformed();
            }
            return val;
        } catch (NumberFormatException ex) {
            throw malformed();
        }
    }

    private static void assertNoClickHouseExceptionMetadata(HttpResponse<?> response) {
        List<String> codeHeaders = response.headers().allValues(CH_EXCEPTION_CODE_HEADER);
        if (codeHeaders.isEmpty()) {
            return;
        }
        if (codeHeaders.size() != 1) {
            throw malformed();
        }
        String raw = codeHeaders.get(0).trim();
        if (raw.isEmpty() || !raw.matches("^[0-9]+$") || !BigInteger.ZERO.equals(new BigInteger(raw))) {
            throw malformed();
        }
    }

    private static DomainException malformed() {
        return new DomainException("DATA_INTEGRITY_ERROR", "Flow store returned malformed observation data");
    }

    private static DomainException unavailable() {
        return new DomainException("DATABASE_UNAVAILABLE", "Flow store temporarily unavailable");
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String basicAuth(String user, String password) {
        String creds = user + ":" + password;
        return "Basic " + Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));
    }
}
