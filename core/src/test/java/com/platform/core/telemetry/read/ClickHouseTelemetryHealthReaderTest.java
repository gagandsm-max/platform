package com.platform.core.telemetry.read;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import com.platform.core.domain.health.TelemetryEvidenceBatch;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClickHouseTelemetryHealthReaderTest {

    @Test
    void staticSqlReadsCanonicalFinalViewsOnlyAndNeverRawTables() {
        String sql = ClickHouseTelemetryHealthReader.buildStaticLatestSql();
        assertTrue(sql.contains("FROM platform.metric_numeric"));
        assertTrue(sql.contains("FROM platform.metric_counter"));
        assertFalse(sql.contains("metric_numeric_raw"));
        assertFalse(sql.contains("metric_counter_raw"));
        assertTrue(sql.contains("tenant_id = {tenant_id:String}"));
    }

    @Test
    void parsesNumericAndCounterSnapshotsWithDegradedQualityPrecedence() throws IOException {
        ClickHouseTelemetryHealthReader reader = new ClickHouseTelemetryHealthReader(
                "http://127.0.0.1:9",
                "Basic dGVzdDp0ZXN0",
                HttpClient.newHttpClient(),
                new ObjectMapper(),
                Duration.ofMillis(200)
        );
        UUID e1 = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
        String jsonEachRow = """
                {"entity_id":"018f0e0a-0000-7000-8000-0000000000e1","metric_id":"cpu.utilization","latest_ts":"2026-12-07 11:59:30.000","latest_value":68.5,"latest_counter_value":"","latest_quality":1,"latest_sensor_id":"sensor-1","latest_protocol":"SNMP","sample_count":"4"}
                {"entity_id":"018f0e0a-0000-7000-8000-0000000000e1","metric_id":"if.in_octets","latest_ts":"2026-12-07 11:59:45.000","latest_value":18446744073709551605,"latest_counter_value":"18446744073709551605","latest_quality":2,"latest_sensor_id":"sensor-1","latest_protocol":"SNMP","sample_count":"2"}
                """;
        var parsed = reader.parseSnapshots(jsonEachRow);
        assertEquals(1, parsed.size());
        EntityTelemetrySnapshot snap = parsed.get(e1);
        assertEquals(6, snap.sampleCount());
        assertEquals(2, snap.worstQuality());
        assertEquals(Instant.parse("2026-12-07T11:59:45Z"), snap.latestTimestamp());
        assertEquals(68.5, snap.numericMetrics().get("cpu.utilization"));
        assertEquals("18446744073709551605", snap.counterMetrics().get("if.in_octets"));
        assertEquals(Instant.parse("2026-12-07T11:59:30Z"), snap.metricTimestamps().get("cpu.utilization"));
        assertEquals(Instant.parse("2026-12-07T11:59:45Z"), snap.metricTimestamps().get("if.in_octets"));
        assertEquals("sensor-1", snap.metricSensors().get("cpu.utilization"));
        assertEquals("sensor-1", snap.metricSensors().get("if.in_octets"));
    }

    @Test
    void unreachableClickHouseReturnsStoreUnavailableInsteadOfFakingEmpty() {
        ClickHouseTelemetryHealthReader reader = new ClickHouseTelemetryHealthReader(
                "http://127.0.0.1:9",
                "Basic dGVzdDp0ZXN0",
                HttpClient.newBuilder().connectTimeout(Duration.ofMillis(100)).build(),
                new ObjectMapper(),
                Duration.ofMillis(200)
        );
        UUID tenant = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
        UUID e1 = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");
        TelemetryEvidenceBatch batch = reader.readLatestForEntities(
                tenant, List.of(e1), Instant.parse("2026-12-07T11:00:00Z"), Instant.parse("2026-12-07T12:00:00Z"));
        assertFalse(batch.storeAvailable());
        assertTrue(batch.snapshotsByEntity().isEmpty());
    }
    @Test
    @SuppressWarnings("unchecked")
    void laterChunkFailureDiscardsEarlierSnapshotsInsteadOfReportingPartialHealth() {
        HttpClient client = org.mockito.Mockito.mock(HttpClient.class);
        java.net.http.HttpResponse<String> first = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
        java.net.http.HttpResponse<String> second = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
        var headers = java.net.http.HttpHeaders.of(java.util.Map.of(), (name, value) -> true);
        org.mockito.Mockito.when(first.statusCode()).thenReturn(200);
        org.mockito.Mockito.when(first.headers()).thenReturn(headers);
        org.mockito.Mockito.when(first.body()).thenReturn("""
                {"entity_id":"00000000-0000-0000-0000-000000000001","metric_id":"cpu.utilization","latest_ts":"2026-12-07 11:59:30.000","latest_value":68.5,"latest_counter_value":"","latest_quality":1,"latest_sensor_id":"sensor-1","latest_protocol":"SNMP","sample_count":"1"}
                """);
        org.mockito.Mockito.when(second.statusCode()).thenReturn(503);
        org.mockito.Mockito.when(client.sendAsync(
                org.mockito.ArgumentMatchers.any(java.net.http.HttpRequest.class),
                org.mockito.ArgumentMatchers.<java.net.http.HttpResponse.BodyHandler<String>>any()))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(first),
                        java.util.concurrent.CompletableFuture.completedFuture(second));
        var reader = new ClickHouseTelemetryHealthReader("http://fixture.invalid", "Basic dGVzdDp0ZXN0",
                client, new ObjectMapper(), Duration.ofSeconds(1));
        var entities = java.util.stream.IntStream.rangeClosed(1, 201)
                .mapToObj(value -> new UUID(0L, value)).toList();
        var batch = reader.readLatestForEntities(UUID.randomUUID(), entities,
                Instant.parse("2026-12-07T11:00:00Z"), Instant.parse("2026-12-07T12:00:00Z"));
        assertFalse(batch.storeAvailable());
        assertTrue(batch.snapshotsByEntity().isEmpty());
        org.mockito.Mockito.verify(client, org.mockito.Mockito.times(2)).sendAsync(
                org.mockito.ArgumentMatchers.any(java.net.http.HttpRequest.class),
                org.mockito.ArgumentMatchers.<java.net.http.HttpResponse.BodyHandler<String>>any());
    }

}
