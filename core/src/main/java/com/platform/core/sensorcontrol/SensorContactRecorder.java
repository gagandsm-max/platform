package com.platform.core.sensorcontrol;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Remembers when each Sensor last called, written at most every 20 seconds per Sensor. */
final class SensorContactRecorder {

    private static final Logger LOG = LoggerFactory.getLogger(SensorContactRecorder.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final Map<String, Instant> written = new ConcurrentHashMap<>();

    SensorContactRecorder(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void record(SensorPrincipal sensor) {
        Instant now = Instant.now();
        Instant last = written.get(sensor.sensorId());
        if (last != null && last.plusSeconds(20).isAfter(now)) {
            return;
        }
        try {
            jdbc.update("INSERT INTO platform.sensor_contact (sensor_id, tenant_id, last_contact_at) "
                            + "VALUES (:sensor, :tenant, :now) ON CONFLICT (sensor_id) "
                            + "DO UPDATE SET last_contact_at = EXCLUDED.last_contact_at",
                    new MapSqlParameterSource("sensor", sensor.sensorId()).addValue("tenant", sensor.tenantId())
                            .addValue("now", Timestamp.from(now)));
            written.put(sensor.sensorId(), now);
        } catch (RuntimeException ex) {
            // The Sensor's request matters more than this record.
            LOG.warn("Sensor contact was not recorded code=SENSOR_CONTACT_FAILED");
        }
    }
}
