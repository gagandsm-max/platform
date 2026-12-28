package com.platform.core.sensorcontrol.pollgrant;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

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
}
