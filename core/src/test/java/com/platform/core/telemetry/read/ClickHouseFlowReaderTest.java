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

import static org.junit.jupiter.api.Assertions.*;

class ClickHouseFlowReaderTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID EXPORTER = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");

    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (HttpServer s : servers) {
            s.stop(0);
        }
    }

    @Test
    void testStaticSqlQueriesCanonicalFinalViewOnlyAndNeverRaw() {
        for (boolean exporterFilter : new boolean[]{false, true}) {
            String topSql = ClickHouseFlowReader.buildTopTalkersSql(exporterFilter);
            assertTrue(topSql.contains("FROM platform.flow_record"));
            assertFalse(topSql.contains("flow_record_raw"));
            assertTrue(topSql.contains("{tenant_id:String}"));

            String convSql = ClickHouseFlowReader.buildConversationsSql(exporterFilter);
            assertTrue(convSql.contains("FROM platform.flow_record"));
            assertFalse(convSql.contains("flow_record_raw"));
            assertTrue(convSql.contains("{tenant_id:String}"));
        }
    }

    @Test
    void testReadTopTalkersParameterizedAndSeparatesObservedFromEstimated() throws Exception {
        AtomicReference<String> capturedQuery = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        String jsonEachRow = """
                {"ip":"198.51.100.10","tx_bytes":"1500","rx_bytes":"0","observed_bytes":"1500","observed_packets":"10","flow_count":"1","sampled_known_rows":"1","sampled_unknown_rows":"0","estimated_bytes_total":"15000","estimated_packets_total":"100"}
                {"ip":"203.0.113.20","tx_bytes":"0","rx_bytes":"900","observed_bytes":"900","observed_packets":"3","flow_count":"1","sampled_known_rows":"0","sampled_unknown_rows":"0","estimated_bytes_total":"900","estimated_packets_total":"3"}
                """;
        ClickHouseFlowReader reader = startServerReader(200, null, jsonEachRow, capturedQuery, capturedBody);

        FlowQuery query = new FlowQuery(
                TENANT,
                Instant.parse("2026-12-28T09:00:00Z"),
                Instant.parse("2026-12-28T10:00:00Z"),
                10,
                EXPORTER
        );
        ClickHouseFlowReader.FlowPage<FlowTopTalkerRow> page = reader.readTopTalkers(query);

        assertFalse(page.truncated());
        assertEquals(2, page.items().size());
        FlowTopTalkerRow sampledRow = page.items().get(0);
        assertEquals("198.51.100.10", sampledRow.ip());
        assertEquals(1500L, sampledRow.observedBytes());
        assertEquals(15000L, sampledRow.estimatedBytes());
        assertTrue(sampledRow.hasSampledKnown());
        assertFalse(sampledRow.hasSampledUnknown());

        FlowTopTalkerRow unsampledRow = page.items().get(1);
        assertEquals("203.0.113.20", unsampledRow.ip());
        assertEquals(900L, unsampledRow.observedBytes());
        assertNull(unsampledRow.estimatedBytes());
        assertNull(unsampledRow.estimatedPackets());

        String urlQuery = URLDecoder.decode(capturedQuery.get(), StandardCharsets.UTF_8);
        assertTrue(urlQuery.contains("param_tenant_id=" + TENANT));
        assertTrue(urlQuery.contains("param_exporter_id=" + EXPORTER));
        assertTrue(urlQuery.contains("param_row_limit=11"));
        assertFalse(capturedBody.get().contains(TENANT.toString()));
    }

    @Test
    void testReadConversationsTruncationAndUnknownSamplingNullsEstimate() throws Exception {
        String jsonEachRow = """
                {"src_ip":"198.51.100.10","dst_ip":"203.0.113.20","src_port":50000,"dst_port":443,"proto":6,"protocol":"NETFLOW_V5","observed_bytes":"2000","observed_packets":"5","flow_count":"1","sampled_known_rows":"1","sampled_unknown_rows":"1","estimated_bytes_total":"20000","estimated_packets_total":"50"}
                {"src_ip":"198.51.100.11","dst_ip":"203.0.113.21","src_port":50001,"dst_port":80,"proto":6,"protocol":"IPFIX","observed_bytes":"100","observed_packets":"1","flow_count":"1","sampled_known_rows":"0","sampled_unknown_rows":"0","estimated_bytes_total":"100","estimated_packets_total":"1"}
                """;
        ClickHouseFlowReader reader = startServerReader(200, null, jsonEachRow, new AtomicReference<>(), new AtomicReference<>());

        FlowQuery query = new FlowQuery(
                TENANT,
                Instant.parse("2026-12-28T09:00:00Z"),
                Instant.parse("2026-12-28T10:00:00Z"),
                1,
                null
        );
        ClickHouseFlowReader.FlowPage<FlowConversationRow> page = reader.readConversations(query);

        assertTrue(page.truncated());
        assertEquals(1, page.items().size());
        FlowConversationRow row = page.items().get(0);
        assertEquals(2000L, row.observedBytes());
        assertNull(row.estimatedBytes());
        assertTrue(row.hasSampledUnknown());
    }

    @Test
    void testExceptionHeaderAndHttp500FailClosed() throws Exception {
        ClickHouseFlowReader chErrReader = startServerReader(200, "62", "", new AtomicReference<>(), new AtomicReference<>());
        FlowQuery query = new FlowQuery(
                TENANT,
                Instant.parse("2026-12-28T09:00:00Z"),
                Instant.parse("2026-12-28T10:00:00Z"),
                10,
                null
        );
        DomainException integrity = assertThrows(DomainException.class, () -> chErrReader.readTopTalkers(query));
        assertEquals("DATA_INTEGRITY_ERROR", integrity.getCode());

        ClickHouseFlowReader unavailableReader = startServerReader(503, null, "down", new AtomicReference<>(), new AtomicReference<>());
        DomainException unavailable = assertThrows(DomainException.class, () -> unavailableReader.readConversations(query));
        assertEquals("DATABASE_UNAVAILABLE", unavailable.getCode());
    }

    private ClickHouseFlowReader startServerReader(
            int status,
            String exceptionCodeHeader,
            String body,
            AtomicReference<String> capturedQuery,
            AtomicReference<String> capturedBody
    ) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        servers.add(server);
        server.createContext("/", exchange -> {
            capturedQuery.set(exchange.getRequestURI().getRawQuery());
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (exceptionCodeHeader != null) {
                exchange.getResponseHeaders().add("X-ClickHouse-Exception-Code", exceptionCodeHeader);
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        return new ClickHouseFlowReader(
                baseUrl,
                "Basic dGVzdDp0ZXN0",
                HttpClient.newHttpClient(),
                new ObjectMapper().findAndRegisterModules(),
                Duration.ofSeconds(3)
        );
    }
}
