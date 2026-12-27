package com.platform.core.telemetry.read;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AUD-CUR-019 / DEF-016-001 — reader/SQL unit projection contracts (same package as reader).
 */
class MetricUnitReaderContractTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void readerParsesPresentAbsentAndBlankUnits() {
        ClickHouseMetricObservationReader reader = new ClickHouseMetricObservationReader(
                "http://127.0.0.1:1", "Basic dGVzdA==", HttpClient.newHttpClient(), mapper, Duration.ofSeconds(1));

        MetricObservationPage withUnit = reader.parseLatestPage("""
                {"ts":"2026-12-04 10:00:00.000","value":42.5,"quality":1,"flags":0,\
                "sensor_id":"s1","sequence_id":"a","source_protocol":"agent","unit":"%"}
                """, MetricValueKind.NUMERIC, 10);
        assertEquals(1, withUnit.observations().size());
        assertEquals("%", withUnit.observations().get(0).unit());
        assertEquals(42.5, withUnit.observations().get(0).numericValue());

        MetricObservationPage historical = reader.parseLatestPage("""
                {"ts":"2026-12-04 10:00:00.000","value":1.0,"quality":1,"flags":0,\
                "sensor_id":"s1","sequence_id":"b","source_protocol":"agent"}
                """, MetricValueKind.NUMERIC, 10);
        assertNull(historical.observations().get(0).unit());

        MetricObservationPage blank = reader.parseLatestPage("""
                {"ts":"2026-12-04 10:00:00.000","value":0.0,"quality":1,"flags":0,\
                "sensor_id":"s1","sequence_id":"c","source_protocol":"agent","unit":"  "}
                """, MetricValueKind.NUMERIC, 10);
        MetricObservationRow blankRow = blank.observations().get(0);
        assertNull(blankRow.unit());
        assertEquals(0.0, blankRow.numericValue());
    }

    @Test
    void numericSqlProjectsUnitCounterSqlProjectsNullUnit() {
        String numeric = ClickHouseMetricObservationReader.buildStaticSql(MetricValueKind.NUMERIC);
        assertTrue(numeric.contains("source_protocol, labels, unit"));
        assertTrue(numeric.contains("FROM platform.metric_numeric"));

        String counter = ClickHouseMetricObservationReader.buildStaticSql(MetricValueKind.COUNTER64);
        assertTrue(counter.contains("labels, CAST(NULL AS Nullable(String)) AS unit"));
        assertTrue(counter.contains("FROM platform.metric_counter"));
    }
}
