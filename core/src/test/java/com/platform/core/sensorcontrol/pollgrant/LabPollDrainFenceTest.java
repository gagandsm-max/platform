package com.platform.core.sensorcontrol.pollgrant;

import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class LabPollDrainFenceTest {
    @Test
    void defaultsToFifteenMinutesAndRejectsOutOfRangeConfiguration() {
        new ApplicationContextRunner().withUserConfiguration(LabPollDrainFence.class).run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals(1, context.getBeansOfType(LabPollDrainFence.class).size());
        });
        assertEquals(Duration.ofMinutes(1), LabPollDrainFence.parseWindow("1"));
        assertEquals(Duration.ofMinutes(60), LabPollDrainFence.parseWindow("60"));
        for (String invalid : List.of("0", "-1", "61", "100", "", "1.5", "abc")) {
            assertThrows(IllegalStateException.class, () -> LabPollDrainFence.parseWindow(invalid));
        }
        new ApplicationContextRunner()
                .withPropertyValues("platform.lab-polling.drain-minutes=61")
                .withUserConfiguration(LabPollDrainFence.class)
                .run(context -> assertNotNull(context.getStartupFailure()));
    }

    @Test
    void flowOnlyBatchWithNoMetricEntitiesPassesWithoutQueryingGrants() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        LabPollDrainFence fence = new LabPollDrainFence(jdbc, "15", Clock.systemUTC());
        SensorScope scope = new SensorScope(
                "sensor-net-01",
                UUID.fromString("018f0e0a-0000-7000-8000-000000000001"),
                null,
                Set.of(),
                false
        );
        assertDoesNotThrow(() -> fence.check(scope, new TelemetryObservationBatch(List.of(), List.of())));
        verifyNoInteractions(jdbc);
    }
}
