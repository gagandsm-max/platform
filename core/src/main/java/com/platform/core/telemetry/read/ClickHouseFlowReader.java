package com.platform.core.telemetry.read;

import com.fasterxml.jackson.core.JsonProcessingException;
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
 * Parameterized ClickHouse reader for tenant Top Talkers.
 * Queries the canonical {@code platform.flow_record} FINAL view only.
 * SQL text is selected from allowlisted dimension and rank enums; caller text is never concatenated.
 */
@Component
public class ClickHouseFlowReader {
    private static final Logger log = LoggerFactory.getLogger(ClickHouseFlowReader.class);
    static final String SOURCE_VIEW = "platform.flow_record";
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);
    static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final String CH_EXCEPTION_CODE_HEADER = "X-ClickHouse-Exception-Code";
    private static final BigInteger MAX_UINT64 = new BigInteger("18446744073709551615");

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

    public record FlowPage(List<FlowTalkerRow> items, boolean truncated) {
    }

    public FlowPage readTopTalkers(FlowQuery query) {
        String sql = buildSql(query);
        String body = executeQuery(query, sql);
        List<FlowTalkerRow> rows = parseRows(body, query);
        boolean truncated = rows.size() > query.limit();
        List<FlowTalkerRow> selected = truncated ? List.copyOf(rows.subList(0, query.limit())) : List.copyOf(rows);
        return new FlowPage(selected, truncated);
    }

    static String buildSql(FlowQuery query) {
        String group = switch (query.dimension()) {
            case SOURCE -> "src_ip";
            case DESTINATION -> "dst_ip";
            case CONVERSATION -> "src_ip, dst_ip, src_port, dst_port, proto";
            case PORT_PROTOCOL -> "proto, src_port, dst_port";
        };
        String projection = switch (query.dimension()) {
            case SOURCE -> "src_ip";
            case DESTINATION -> "dst_ip";
            case CONVERSATION -> "src_ip, dst_ip, src_port, dst_port, proto";
            case PORT_PROTOCOL -> "proto, src_port, dst_port";
        };
        // Qualified so the numeric column is used, not the same-named String alias in the projection.
        String order = query.metric() == FlowQuery.RankMetric.PACKETS
                ? "sum(f.observed_packets) DESC"
                : "sum(f.observed_bytes) DESC";
        String ties = switch (query.dimension()) {
            case SOURCE -> "src_ip ASC";
            case DESTINATION -> "dst_ip ASC";
            case CONVERSATION -> "src_ip ASC, dst_ip ASC, src_port ASC, dst_port ASC, proto ASC";
            case PORT_PROTOCOL -> "proto ASC, src_port ASC, dst_port ASC";
        };
        return """
                SELECT
                  %s,
                  toString(sum(f.observed_bytes)) AS observed_bytes,
                  toString(sum(f.observed_packets)) AS observed_packets,
                  toString(sum(f.flow_count)) AS flow_count
                FROM platform.flow_record AS f
                WHERE tenant_id = {tenant_id:String}
                  AND event_time >= toDateTime64({from_ts:String}, 3, 'UTC')
                  AND event_time < toDateTime64({to_ts:String}, 3, 'UTC')
                GROUP BY %s
                ORDER BY %s, %s
                LIMIT {row_limit:UInt32}
                FORMAT JSONEachRow
                """.formatted(projection, group, order, ties).trim();
    }

    private String executeQuery(FlowQuery query, String sql) {
        int fetchLimit = query.limit() + 1;
        String uri = baseUrl
                + "/?param_tenant_id=" + enc(query.tenantId().toString())
                + "&param_from_ts=" + enc(ClickHouseMetricObservationReader.formatClickHouseBound(query.fromInclusive()))
                + "&param_to_ts=" + enc(ClickHouseMetricObservationReader.formatClickHouseBound(query.toExclusive()))
                + "&param_row_limit=" + fetchLimit
                + "&output_format_json_quote_64bit_integers=1"
                + "&max_execution_time=4";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(uri))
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
            log.warn("ClickHouse flow read unavailable failureClass={}", cause.getClass().getSimpleName());
            throw unavailable();
        } catch (Exception ex) {
            future.cancel(true);
            log.warn("ClickHouse flow read unavailable failureClass={}", ex.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private List<FlowTalkerRow> parseRows(String body, FlowQuery query) {
        List<FlowTalkerRow> rows = new ArrayList<>();
        if (body == null || body.isBlank()) {
            return rows;
        }
        int maxRows = query.limit() + 1;
        try (BufferedReader reader = new BufferedReader(new StringReader(body))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                if (rows.size() >= maxRows) {
                    throw malformed();
                }
                rows.add(parseLine(line, query.dimension()));
            }
            return rows;
        } catch (DomainException ex) {
            throw ex;
        } catch (IOException ex) {
            throw malformed();
        }
    }

    private FlowTalkerRow parseLine(String line, FlowQuery.Dimension dimension) {
        try {
            JsonNode node = objectMapper.readTree(line);
            if (node == null || !node.isObject()) {
                throw malformed();
            }
            String observedBytes = requireUint64(node, "observed_bytes");
            String observedPackets = requireUint64(node, "observed_packets");
            String flowCount = requireUint64(node, "flow_count");
            return switch (dimension) {
                case SOURCE -> {
                    String src = requireText(node, "src_ip");
                    yield new FlowTalkerRow(src, src, null, null, null, null, observedBytes, observedPackets, flowCount);
                }
                case DESTINATION -> {
                    String dst = requireText(node, "dst_ip");
                    yield new FlowTalkerRow(dst, null, dst, null, null, null, observedBytes, observedPackets, flowCount);
                }
                case CONVERSATION -> {
                    String src = requireText(node, "src_ip");
                    String dst = requireText(node, "dst_ip");
                    int srcPort = requirePort(node, "src_port");
                    int dstPort = requirePort(node, "dst_port");
                    int proto = requireProto(node);
                    String key = src + ":" + srcPort + " -> " + dst + ":" + dstPort + "/" + proto;
                    yield new FlowTalkerRow(key, src, dst, srcPort, dstPort, proto, observedBytes, observedPackets, flowCount);
                }
                case PORT_PROTOCOL -> {
                    int srcPort = requirePort(node, "src_port");
                    int dstPort = requirePort(node, "dst_port");
                    int proto = requireProto(node);
                    String key = proto + "/" + srcPort + "/" + dstPort;
                    yield new FlowTalkerRow(key, null, null, srcPort, dstPort, proto, observedBytes, observedPackets, flowCount);
                }
            };
        } catch (DomainException ex) {
            throw ex;
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            throw malformed();
        }
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull() || !child.isTextual() || child.asText().isBlank()) {
            throw malformed();
        }
        return child.asText();
    }

    private static int requirePort(JsonNode node, String field) {
        int value = requireBoundedInt(node, field, 65535);
        return value;
    }

    private static int requireProto(JsonNode node) {
        return requireBoundedInt(node, "proto", 255);
    }

    private static int requireBoundedInt(JsonNode node, String field, int max) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            throw malformed();
        }
        try {
            int value = child.isNumber() ? child.intValue() : Integer.parseInt(child.asText().trim());
            if (value < 0 || value > max) {
                throw malformed();
            }
            if (child.isNumber() && child.decimalValue().compareTo(java.math.BigDecimal.valueOf(value)) != 0) {
                throw malformed();
            }
            return value;
        } catch (NumberFormatException | ArithmeticException ex) {
            throw malformed();
        }
    }

    private static String requireUint64(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            throw malformed();
        }
        String raw = child.isNumber() ? child.asText() : child.asText().trim();
        if (!raw.matches("^[0-9]+$")) {
            throw malformed();
        }
        BigInteger value = new BigInteger(raw);
        if (value.signum() < 0 || value.compareTo(MAX_UINT64) > 0) {
            throw malformed();
        }
        return value.toString();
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
