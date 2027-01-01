package com.platform.core.sensorcontrol.pollgrant;

import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Fences telemetry from a Sensor after its lab polling assignment ended and the
 * drain window elapsed. Derived from the grant ledger, so the deadline survives
 * restarts and repeated revocation cannot extend it.
 */
@Component
public class LabPollDrainFence {
    public static final String ERROR_CODE = "ERR_SENSOR_POLL_DRAIN_EXPIRED";

    private final ObjectProvider<NamedParameterJdbcTemplate> jdbcProvider;
    private final NamedParameterJdbcTemplate directJdbc;
    private final Duration window;
    private final Clock clock;
    private final boolean labEnabled;

    @Autowired
    public LabPollDrainFence(ObjectProvider<NamedParameterJdbcTemplate> jdbcProvider, Environment environment) {
        this.jdbcProvider = jdbcProvider;
        this.directJdbc = null;
        this.window = parseWindow(environment.getProperty("platform.lab-polling.drain-minutes", "15"));
        this.clock = Clock.systemUTC();
        this.labEnabled = environment.getProperty("platform.lab-polling.enabled", Boolean.class, false);
    }

    LabPollDrainFence(NamedParameterJdbcTemplate jdbc, String minutes, Clock clock) {
        this.jdbcProvider = null;
        this.directJdbc = jdbc;
        this.window = parseWindow(minutes);
        this.clock = clock;
        this.labEnabled = true;
    }

    static Duration parseWindow(String value) {
        try {
            if (value == null || !value.trim().matches("[0-9]{1,2}")) {
                throw new NumberFormatException();
            }
            int minutes = Integer.parseInt(value.trim());
            if (minutes < 1 || minutes > 60) {
                throw new NumberFormatException();
            }
            return Duration.ofMinutes(minutes);
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "platform.lab-polling.drain-minutes must be an integer from 1 to 60");
        }
    }

    public void check(SensorScope scope, TelemetryObservationBatch batch) {
        Set<UUID> entities = new HashSet<>();
        // Flow uploads carry no poll-grant metric entities. An empty metric set,
        // including a flow-only batch, is outside this fence and passes cleanly.
        if (batch != null) {
            batch.numericObservations().forEach(o -> addEntity(entities, o.entityId()));
            batch.counterObservations().forEach(o -> addEntity(entities, o.entityId()));
        }
        if (entities.isEmpty()) {
            return;
        }
        NamedParameterJdbcTemplate jdbc = directJdbc != null ? directJdbc
                : jdbcProvider == null ? null : jdbcProvider.getIfAvailable();
        if (jdbc == null) {
            if (labEnabled) {
                throw unavailable(null);
            }
            return;
        }
        try {
            Instant now = clock.instant();
            var params = new MapSqlParameterSource()
                    .addValue("tenant", scope.tenantId())
                    .addValue("sensor", scope.sensorId())
                    .addValue("entities", entities);
            jdbc.query("""
                    SELECT DISTINCT ON (g.entity_id)
                           g.entity_id, g.status, g.window_end, g.revoked_at
                      FROM platform.sensor_poll_grant g
                     WHERE g.tenant_id = :tenant
                       AND g.sensor_id = :sensor
                       AND g.entity_id IN (:entities)
                       AND g.profile_plan_version = 'stage1-lab-v1'
                     ORDER BY g.entity_id, g.assignment_generation DESC, g.grant_generation DESC
                    """, params, rs -> {
                Instant ended = rs.getObject("window_end", OffsetDateTime.class).toInstant();
                OffsetDateTime revoked = rs.getObject("revoked_at", OffsetDateTime.class);
                if (revoked != null && revoked.toInstant().isBefore(ended)) {
                    ended = revoked.toInstant();
                }
                if (!now.isBefore(ended.plus(window))) {
                    throw new IngestionException(
                            HttpStatus.FORBIDDEN,
                            ERROR_CODE,
                            "Sensor polling assignment ended and its telemetry drain window expired");
                }
            });
        } catch (DataAccessException e) {
            throw unavailable(e);
        }
    }

    private static void addEntity(Set<UUID> entities, String value) {
        if (value == null) {
            return;
        }
        try {
            entities.add(UUID.fromString(value.trim()));
        } catch (IllegalArgumentException ignored) {
            // Lab assignments always use UUIDs; the existing validator handles other identifiers.
        }
    }

    private static IngestionException unavailable(Exception cause) {
        return new IngestionException(
                HttpStatus.FORBIDDEN,
                "ERR_SENSOR_AUTHORITY_UNAVAILABLE",
                "Authoritative Sensor Scope is unavailable; telemetry ingestion is fail-closed",
                cause);
    }
}
