package com.platform.core.ingestion;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IngestionKafkaConfigurationTest {

    @Test
    void pinsIdempotenceAcksAndTransactionTimeoutAgainstHostileOverrides() {
        KafkaProperties properties = new KafkaProperties();
        properties.getProducer().getProperties().put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "false");
        properties.getProducer().getProperties().put(ProducerConfig.ACKS_CONFIG, "1");
        properties.getProducer().getProperties().put(ProducerConfig.TRANSACTION_TIMEOUT_CONFIG, "120000");
        properties.getProducer().getProperties().put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "120000");

        IngestionKafkaConfiguration configuration = new IngestionKafkaConfiguration();
        ProducerFactory<String, String> factory = configuration.kafkaProducerFactory(properties);
        assertInstanceOf(DefaultKafkaProducerFactory.class, factory);

        Map<String, Object> effective = ((DefaultKafkaProducerFactory<String, String>) factory)
                .getConfigurationProperties();
        assertEquals(true, effective.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG));
        assertEquals("all", effective.get(ProducerConfig.ACKS_CONFIG));
        assertEquals(30_000, effective.get(ProducerConfig.TRANSACTION_TIMEOUT_CONFIG));
        assertEquals(20_000, effective.get(ProducerConfig.MAX_BLOCK_MS_CONFIG));
    }

    @Test
    void flowListenerFactoryUsesManualImmediateAckAndRetriesOutagesWithoutDroppingRecords() {
        IngestionKafkaConfiguration configuration = new IngestionKafkaConfiguration();
        @SuppressWarnings("unchecked")
        ConsumerFactory<String, String> consumerFactory = mock(ConsumerFactory.class);
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                configuration.flowKafkaListenerContainerFactory(consumerFactory, 10L);

        assertEquals(ContainerProperties.AckMode.MANUAL_IMMEDIATE,
                factory.getContainerProperties().getAckMode());
        assertEquals(Boolean.TRUE, factory.isBatchListener());

        Object errorHandlerObj = org.springframework.test.util.ReflectionTestUtils.getField(factory, "commonErrorHandler");
        assertInstanceOf(DefaultErrorHandler.class, errorHandlerObj);
        DefaultErrorHandler errorHandler = (DefaultErrorHandler) errorHandlerObj;

        ConsumerRecord<String, String> record = new ConsumerRecord<>("telemetry.flow.v1", 0, 5L, "k", "{}");
        @SuppressWarnings("unchecked")
        Consumer<String, String> consumer = mock(Consumer.class);
        MessageListenerContainer container = mock(MessageListenerContainer.class);
        when(container.getListenerId()).thenReturn("flow-test-listener");

        // Must keep seeking/retrying beyond 3 attempts during a sustained ClickHouse outage rather than recovering/skipping.
        for (int attempt = 0; attempt < 5; attempt++) {
            assertThrows(RuntimeException.class, () -> errorHandler.handleRemaining(
                    new ListenerExecutionFailedException("ClickHouse down", new RuntimeException("503")),
                    java.util.List.of(record),
                    consumer,
                    container
            ));
        }
        assertTrue(true);
    }
}
