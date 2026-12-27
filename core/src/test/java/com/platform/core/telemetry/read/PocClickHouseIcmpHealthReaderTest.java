package com.platform.core.telemetry.read;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.health.EntityTelemetrySnapshot;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PocClickHouseIcmpHealthReaderTest {

    private static final UUID E_ICMP_ONLY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000ea");

    @Test
    void staticSqlQueriesCanonicalIcmpObservationViewAndParsesTypedIcmp() throws Exception {
        String sql = ClickHouseTelemetryHealthReader.buildStaticLatestSql();
        assertTrue(sql.contains("FROM platform.icmp_observation"),
                "Health reader must read canonical platform.icmp_observation view");
        assertFalse(sql.contains("icmp_observation_raw"),
                "Health reader must never read raw ClickHouse tables");

        ClickHouseTelemetryHealthReader reader = new ClickHouseTelemetryHealthReader(
                "http://127.0.0.1:9", "Basic dGVzdDp0ZXN0",
                HttpClient.newHttpClient(), new ObjectMapper(), Duration.ofMillis(200));

        String okPayload = """
                {"schemaVersion":1,"batchId":"b1","recordType":"icmp_observation_v1","collectedAt":"2026-12-14T07:59:50Z","sensorId":"sensor-net","tenantId":"018f0e0a-0000-7000-8000-0000000000a1","entityId":"018f0e0a-0000-7000-8000-0000000000ea","job":{"jobId":"j1","assignmentKey":"a1","assignmentVersion":1,"attempt":1},"protocol":"ICMP","protocolVersion":"4","operation":"ECHO","status":"COLLECTED","quality":"GOOD","protocolSchemaVersion":1,"protocolPayload":{"schemaVersion":1,"target":"192.0.2.10","ipVersion":4,"source":"SENSOR_PING_SOCKET","startedAt":"2026-12-14T07:59:49Z","completedAt":"2026-12-14T07:59:50Z","requestedSamples":2,"received":2,"packetLossPct":0.0,"minRttMicros":1000,"avgRttMicros":1500,"maxRttMicros":2000,"samples":[{"sequence":1,"success":true,"rttMicros":1000},{"sequence":2,"success":true,"rttMicros":2000}]}}""";

        String failPayload = """
                {"schemaVersion":1,"batchId":"b2","recordType":"icmp_observation_v1","collectedAt":"2026-12-14T07:59:55Z","sensorId":"sensor-net-02","tenantId":"018f0e0a-0000-7000-8000-0000000000a1","entityId":"018f0e0a-0000-7000-8000-0000000000ea","job":{"jobId":"j2","assignmentKey":"a2","assignmentVersion":1,"attempt":1},"protocol":"ICMP","protocolVersion":"4","operation":"ECHO","status":"COLLECTION_FAILED","quality":"UNKNOWN","protocolSchemaVersion":1,"protocolPayload":{"schemaVersion":1,"target":"192.0.2.10","ipVersion":4,"source":"SENSOR_PING_SOCKET","startedAt":"2026-12-14T07:59:54Z","completedAt":"2026-12-14T07:59:55Z","received":0,"errorCode":"ICMP_DEADLINE_EXCEEDED"}}""";

        String rows = new ObjectMapper().writeValueAsString(Map.of(
                "entity_id", E_ICMP_ONLY.toString(),
                "metric_id", "icmp.observation@sensor-net",
                "latest_ts", "2026-12-14 07:59:50.000",
                "latest_value", 1.0,
                "latest_counter_value", okPayload,
                "latest_quality", 1,
                "latest_sensor_id", "sensor-net",
                "latest_protocol", "ICMP",
                "sample_count", "1"
        )) + "\n" + new ObjectMapper().writeValueAsString(Map.of(
                "entity_id", E_ICMP_ONLY.toString(),
                "metric_id", "icmp.observation@sensor-net-02",
                "latest_ts", "2026-12-14 07:59:55.000",
                "latest_value", 0.0,
                "latest_counter_value", failPayload,
                "latest_quality", 0,
                "latest_sensor_id", "sensor-net-02",
                "latest_protocol", "ICMP",
                "sample_count", "1"
        ));

        Map<UUID, EntityTelemetrySnapshot> parsed = reader.parseSnapshots(rows);
        EntityTelemetrySnapshot snap = parsed.get(E_ICMP_ONLY);
        assertEquals(1.0, snap.numericMetrics().get("icmp.reachability@sensor-net"));
        assertEquals(0.0, snap.numericMetrics().get("icmp.reachability@sensor-net-02"));
        assertEquals(1.0, snap.numericMetrics().get("icmp.reachability"));
        assertEquals(0.0, snap.numericMetrics().get("icmp.packet_loss_pct"));
        assertEquals(1.5, snap.numericMetrics().get("icmp.avg_rtt_ms"));
        assertFalse(snap.counterMetrics().containsKey("icmp.observation@sensor-net"));
    }
}
