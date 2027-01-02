package com.platform.core.telemetry.read;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClickHouseFlowReaderTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final Instant FROM = Instant.parse("2026-12-28T09:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-28T10:00:00Z");

    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (HttpServer server : servers) {
            server.stop(0);
        }
    }

    @Test
    void sqlUsesFinalViewTenantPredicateAndAllowlistedOrder() {
        for (FlowQuery.Dimension dimension : FlowQuery.Dimension.values()) {
            for (FlowQuery.RankMetric metric : FlowQuery.RankMetric.values()) {
                FlowQuery query = new FlowQuery(TENANT, FROM, TO, dimension, metric, 10);
                String sql = ClickHouseFlowReader.buildSql(query);
                assertTrue(sql.contains("FROM platform.flow_record"));
                assertFalse(sql.contains("flow_record_raw"));
                assertTrue(sql.contains("tenant_id = {tenant_id:String}"));
                assertTrue(sql.contains("LIMIT {row_limit:UInt32}"));
                assertFalse(sql.contains(TENANT.toString()));
                if (metric == FlowQuery.RankMetric.PACKETS) {
                    assertTrue(sql.contains("ORDER BY sum(f.observed_packets) DESC"));
                } else {
                    assertTrue(sql.contains("ORDER BY sum(f.observed_bytes) DESC"));
                }
            }
        }
        String conversation = ClickHouseFlowReader.buildSql(
                new FlowQuery(TENANT, FROM, TO, FlowQuery.Dimension.CONVERSATION, FlowQuery.RankMetric.BYTES, 5));
        assertTrue(conversation.contains("GROUP BY src_ip, dst_ip, src_port, dst_port, proto"));
        String ports = ClickHouseFlowReader.buildSql(
                new FlowQuery(TENANT, FROM, TO, FlowQuery.Dimension.PORT_PROTOCOL, FlowQuery.RankMetric.PACKETS, 5));
        assertTrue(ports.contains("GROUP BY proto, src_port, dst_port"));
    }

    @Test
    void readBindsAuthorizedTenantAndPreservesUint64Totals() throws Exception {
        AtomicReference<String> capturedQuery = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        String json = """
                {"src_ip":"198.51.100.10","observed_bytes":"18446744073709551615","observed_packets":"10","flow_count":"1"}
                {"src_ip":"203.0.113.20","observed_bytes":"900","observed_packets":"3","flow_count":"1"}
                """;
        ClickHouseFlowReader reader = startServer(json, capturedQuery, capturedBody);
        FlowQuery query = new FlowQuery(TENANT, FROM, TO, FlowQuery.Dimension.SOURCE, FlowQuery.RankMetric.BYTES, 1);

        ClickHouseFlowReader.FlowPage page = reader.readTopTalkers(query);

        assertTrue(page.truncated());
        assertEquals(1, page.items().size());
        assertEquals("18446744073709551615", page.items().get(0).observedBytes());
        String decoded = URLDecoder.decode(capturedQuery.get(), StandardCharsets.UTF_8);
        assertTrue(decoded.contains("param_tenant_id=" + TENANT));
        assertTrue(decoded.contains("param_row_limit=2"));
        assertTrue(decoded.contains("max_execution_time=4"));
        assertTrue(capturedBody.get().contains("tenant_id = {tenant_id:String}"));
        assertFalse(capturedBody.get().contains("flow_record_raw"));
    }

    @Test
    void malformedStoreRowFailsClosed() throws Exception {
        ClickHouseFlowReader reader = startServer(
                "{\"src_ip\":\"198.51.100.10\",\"observed_bytes\":\"-1\",\"observed_packets\":\"1\",\"flow_count\":\"1\"}\n",
                new AtomicReference<>(),
                new AtomicReference<>()
        );
        FlowQuery query = new FlowQuery(TENANT, FROM, TO, FlowQuery.Dimension.SOURCE, FlowQuery.RankMetric.BYTES, 5);
        DomainException ex = assertThrows(DomainException.class, () -> reader.readTopTalkers(query));
        assertEquals("DATA_INTEGRITY_ERROR", ex.getCode());
    }

    private ClickHouseFlowReader startServer(
            String responseBody,
            AtomicReference<String> capturedQuery,
            AtomicReference<String> capturedBody
    ) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            capturedQuery.set(exchange.getRequestURI().getRawQuery());
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        servers.add(server);
        return new ClickHouseFlowReader(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "Basic dGVzdA==",
                HttpClient.newHttpClient(),
                new ObjectMapper(),
                Duration.ofSeconds(5)
        );
    }
}
