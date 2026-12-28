package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.dto.CanonicalFlowRecord;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.Acknowledgment;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class ClickHouseFlowConsumerTest {

    private ClickHouseClient clickHouseClient;
    private ObjectMapper objectMapper;
    private IngestionMetrics metrics;
    private ClickHouseFlowConsumer consumer;

    @BeforeEach
    void setUp() {
        clickHouseClient = mock(ClickHouseClient.class);
        objectMapper = new ObjectMapper().findAndRegisterModules();
        metrics = new IngestionMetrics();
        consumer = new ClickHouseFlowConsumer(clickHouseClient, objectMapper, metrics, 2, 5);
    }

    @Test
    void testConsumeFlowSuccessInsertsAndAcknowledges() throws Exception {
        CanonicalFlowRecord flow = new CanonicalFlowRecord(
                "018f0e0a-0000-7000-8000-000000000001",
                "018f0e0a-0000-7000-8000-000000000011",
                1L,
                "default",
                "sensor-net-01",
                "seq-1",
                "NETFLOW_V5",
                Instant.parse("2026-12-28T10:00:00Z"),
                Instant.parse("2026-12-28T10:00:01Z"),
                "198.51.100.10",
                "203.0.113.20",
                50000,
                443,
                6,
                1L,
                2L,
                1500L,
                10L,
                1L,
                24,
                CanonicalFlowRecord.SAMPLING_UNSAMPLED,
                1L,
                "",
                CanonicalFlowRecord.DIRECTION_UNKNOWN,
                null,
                null,
                0,
                1
        );
        String json = objectMapper.writeValueAsString(flow);
        ConsumerRecord<String, String> record = new ConsumerRecord<>("telemetry.flow.v1", 0, 5L, "seq-1", json);
        Acknowledgment ack = mock(Acknowledgment.class);

        consumer.consume(record, ack);

        verify(clickHouseClient, times(1)).insertFlowBatch(List.of(flow));
        verify(ack, times(1)).acknowledge();
        assertFalse(metrics.isConsumerDegraded());
    }

    @Test
    void testMalformedPoisonFlowDoesNotAcknowledge() throws Exception {
        ConsumerRecord<String, String> record = new ConsumerRecord<>("telemetry.flow.v1", 0, 6L, "bad", "{not-json");
        Acknowledgment ack = mock(Acknowledgment.class);

        IngestionException ex = assertThrows(IngestionException.class, () -> consumer.consume(record, ack));
        assertEquals("ERR_KAFKA_POISON_EVENT", ex.getCode());
        verify(ack, never()).acknowledge();
        verify(clickHouseClient, never()).insertFlowBatch(anyList());
        assertEquals(1L, metrics.getConsumerPoisonEvents());
    }

    @Test
    void testClickHouseFailureRetriesAndDegradesWithoutAck() throws Exception {
        CanonicalFlowRecord flow = new CanonicalFlowRecord(
                "018f0e0a-0000-7000-8000-000000000001",
                "018f0e0a-0000-7000-8000-000000000011",
                1L,
                "default",
                "sensor-net-01",
                "seq-2",
                "IPFIX",
                Instant.parse("2026-12-28T10:00:00Z"),
                Instant.parse("2026-12-28T10:00:01Z"),
                "198.51.100.10",
                "203.0.113.20",
                12345,
                80,
                17,
                1L,
                2L,
                2400L,
                4L,
                1L,
                0,
                CanonicalFlowRecord.SAMPLING_UNSAMPLED,
                1L,
                "",
                CanonicalFlowRecord.DIRECTION_INGRESS,
                null,
                null,
                256,
                1
        );
        doThrow(new IllegalStateException("CH down")).when(clickHouseClient).insertFlowBatch(anyList());
        ConsumerRecord<String, String> record = new ConsumerRecord<>(
                "telemetry.flow.v1", 0, 7L, "seq-2", objectMapper.writeValueAsString(flow)
        );
        Acknowledgment ack = mock(Acknowledgment.class);

        assertThrows(RuntimeException.class, () -> consumer.consume(record, ack));
        verify(clickHouseClient, times(2)).insertFlowBatch(anyList());
        verify(ack, never()).acknowledge();
        assertTrue(metrics.isConsumerDegraded());
    }
}
