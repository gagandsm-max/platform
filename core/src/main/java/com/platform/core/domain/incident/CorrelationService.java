package com.platform.core.domain.incident;

import com.platform.core.domain.alert.AlertNotificationService;
import com.platform.core.id.UuidV7;
import com.platform.core.persistence.AlertNotifyRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;

/** Applies {@link Correlation} to one tenant's alerts. Running it twice changes nothing the second time. */
@Service
public class CorrelationService {

    static final Duration REJOIN_WINDOW = Duration.ofMinutes(10);
    private static final Duration RECOVERY_LOOKBACK = Duration.ofMinutes(15);

    private record Member(UUID memberId, UUID alertId, UUID entityId, String role, boolean suppressed,
                          boolean alertOpen) {
    }

    private record Incident(UUID incidentId, UUID root, String state, List<Member> members) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private final Instant startedAt;
    private Duration sensorSilence = Duration.ofSeconds(120);
    private AlertNotificationService notifications;

    @Autowired
    public CorrelationService(NamedParameterJdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    @Autowired(required = false)
    void setNotifications(AlertNotificationService notifications) {
        this.notifications = notifications;
    }

    CorrelationService(NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    /** For tests: as if Core had been running for long enough to judge silence. */
    CorrelationService(NamedParameterJdbcTemplate jdbc, Clock clock, Duration sensorSilence) {
        this(jdbc, clock);
        this.sensorSilence = sensorSilence;
    }

    /** Tenants with something to group or to finish. */
    public List<UUID> tenantsWithWork() {
        return jdbc.query("SELECT DISTINCT a.tenant_id FROM platform.alert_current a "
                        + "JOIN platform.entity_dependency d ON d.tenant_id = a.tenant_id "
                        + " AND d.entity_id = a.entity_id AND d.valid_to IS NULL "
                        + "WHERE a.lifecycle_state <> 'CLOSED' "
                        + "UNION SELECT tenant_id FROM platform.incident WHERE state <> 'RESOLVED' "
                        + "UNION SELECT tenant_id FROM platform.poll_device_config WHERE enabled",
                (rs, n) -> rs.getObject(1, UUID.class));
    }

    @Transactional("transactionManager")
    public void correlate(UUID tenantId) {
        MapSqlParameterSource tenant = new MapSqlParameterSource("tenant", tenantId);
        Boolean mine = jdbc.queryForObject(
                "SELECT pg_try_advisory_xact_lock(hashtextextended('correlation:' || CAST(:tenant AS text), 0))",
                tenant, Boolean.class);
        if (!Boolean.TRUE.equals(mine)) {
            return;
        }
        Instant now = clock.instant();
        silentSensors(tenantId, now);
        Map<UUID, Set<UUID>> upstreams = new HashMap<>();
        jdbc.query("SELECT entity_id, upstream_entity_id FROM platform.entity_dependency "
                        + "WHERE tenant_id = :tenant AND valid_to IS NULL",
                tenant, rs -> {
                    upstreams.computeIfAbsent(rs.getObject(1, UUID.class), key -> new HashSet<>())
                            .add(rs.getObject(2, UUID.class));
                });
        Map<UUID, Correlation.Down> down = new HashMap<>();
        jdbc.query("SELECT a.entity_id, a.alert_id, a.first_fired_at, a.last_evaluated_at, "
                        + "COALESCE(p.interval_seconds, 30) "
                        + "FROM platform.alert_current a "
                        + "JOIN platform.threshold_rule r ON r.rule_id = a.policy_id AND " + AlertNotifyRepository.NOT_RESPONDING_RULE + " "
                        + "LEFT JOIN platform.poll_device_config p "
                        + "  ON p.tenant_id = a.tenant_id AND p.entity_id = a.entity_id "
                        + "WHERE a.tenant_id = :tenant AND a.lifecycle_state <> 'CLOSED' "
                        + "ORDER BY a.first_fired_at",
                tenant, rs -> {
                    down.putIfAbsent(rs.getObject(1, UUID.class), new Correlation.Down(rs.getObject(2, UUID.class),
                            rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant(),
                            Duration.ofSeconds(rs.getInt(5))));
                });
        Map<UUID, Instant> recovered = new HashMap<>();
        jdbc.query("SELECT a.entity_id, MAX(a.last_evaluated_at) FROM platform.alert_current a "
                        + "JOIN platform.threshold_rule r ON r.rule_id = a.policy_id AND " + AlertNotifyRepository.NOT_RESPONDING_RULE + " "
                        + "WHERE a.tenant_id = :tenant AND a.lifecycle_state = 'CLOSED' "
                        + "AND a.last_evaluated_at > :since GROUP BY a.entity_id",
                tenant.addValue("since", Timestamp.from(now.minus(RECOVERY_LOOKBACK))),
                rs -> {
                    recovered.put(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant());
                });

        Correlation.Result result = Correlation.group(upstreams, down, recovered, now);
        Map<UUID, Map<UUID, Correlation.Symptom>> groups = new HashMap<>();
        result.symptoms().forEach((device, symptom) ->
                groups.computeIfAbsent(symptom.root(), key -> new HashMap<>()).put(device, symptom));

        Map<UUID, Incident> incidents = load(tenantId, now);
        Set<UUID> roots = new LinkedHashSet<>(incidents.keySet());
        roots.addAll(groups.keySet());
        // A root now explained from further up hands its members over; their messages stay held.
        for (UUID root : roots) {
            if (incidents.containsKey(root) && result.symptoms().containsKey(root)) {
                absorb(incidents.get(root), now);
            }
        }
        for (UUID root : roots) {
            if (result.symptoms().containsKey(root)) {
                continue;
            }
            apply(tenantId, root, incidents.get(root), groups.getOrDefault(root, Map.of()), down, result, now);
        }
    }

    /**
     * One incident per Sensor that has devices to poll and has stopped calling. No device is marked down.
     * Nothing is judged until Core has itself been up long enough to have heard from a healthy Sensor.
     */
    private void silentSensors(UUID tenantId, Instant now) {
        if (Duration.between(startedAt, now).compareTo(sensorSilence) < 0) {
            return;
        }
        MapSqlParameterSource params = new MapSqlParameterSource("tenant", tenantId)
                .addValue("cutoff", Timestamp.from(now.minus(sensorSilence)))
                .addValue("now", Timestamp.from(now));
        Map<String, Integer> silent = new HashMap<>();
        jdbc.query("SELECT c.sensor_id, COUNT(*) FROM platform.sensor_contact c "
                        + "JOIN platform.poll_device_config p ON p.tenant_id = c.tenant_id "
                        + " AND p.sensor_id = c.sensor_id AND p.enabled "
                        + "WHERE c.tenant_id = :tenant AND c.last_contact_at < :cutoff GROUP BY c.sensor_id",
                params, rs -> {
                    silent.put(rs.getString(1), rs.getInt(2));
                });
        Map<String, UUID> open = new HashMap<>();
        jdbc.query("SELECT sensor_id, incident_id FROM platform.incident "
                        + "WHERE tenant_id = :tenant AND sensor_id IS NOT NULL AND state <> 'RESOLVED'",
                params, rs -> {
                    open.put(rs.getString(1), rs.getObject(2, UUID.class));
                });
        silent.forEach((sensor, devices) -> {
            if (open.containsKey(sensor)) {
                return;
            }
            UUID incidentId = UuidV7.generate();
            jdbc.update("INSERT INTO platform.incident (incident_id, tenant_id, sensor_id, unmonitored_devices, "
                            + "state, cause, rule_version, opened_at, updated_at) VALUES "
                            + "(:id, :tenant, :sensor, :devices, 'OPEN', 'PROBABLE', :version, :now, :now)",
                    params.addValue("id", incidentId).addValue("sensor", sensor).addValue("devices", devices)
                            .addValue("version", Correlation.RULE_VERSION));
            notify(tenantId, incidentId, "OPEN");
        });
        open.forEach((sensor, incidentId) -> {
            if (!silent.containsKey(sensor)) {
                jdbc.update("UPDATE platform.incident SET state = 'RESOLVED', updated_at = :now, "
                        + "resolved_at = :now WHERE incident_id = :id", params.addValue("id", incidentId));
                notify(tenantId, incidentId, "CLEAR");
            }
        });
    }

    private void notify(UUID tenantId, UUID incidentId, String eventKind) {
        if (notifications != null) {
            notifications.enqueueIncident(tenantId, incidentId, eventKind);
        }
    }

    /** The newest live or just-resolved incident of each root, with its current members. */
    private Map<UUID, Incident> load(UUID tenantId, Instant now) {
        Map<UUID, Incident> byRoot = new HashMap<>();
        Map<UUID, Incident> byId = new HashMap<>();
        MapSqlParameterSource params = new MapSqlParameterSource("tenant", tenantId)
                .addValue("since", Timestamp.from(now.minus(REJOIN_WINDOW)));
        jdbc.query("SELECT incident_id, root_entity_id, state FROM platform.incident WHERE tenant_id = :tenant "
                        + "AND root_entity_id IS NOT NULL AND (state <> 'RESOLVED' OR resolved_at > :since) "
                        + "ORDER BY opened_at",
                params, rs -> {
                    Incident incident = new Incident(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                            rs.getString(3), new ArrayList<>());
                    byRoot.put(incident.root(), incident);
                    byId.put(incident.incidentId(), incident);
                });
        if (byId.isEmpty()) {
            return byRoot;
        }
        jdbc.query("SELECT m.member_id, m.incident_id, m.alert_id, m.entity_id, m.causal_role, m.suppressed, "
                        + "a.lifecycle_state <> 'CLOSED' FROM platform.incident_member m "
                        + "JOIN platform.alert_current a ON a.alert_id = m.alert_id "
                        + "WHERE m.incident_id IN (:ids) AND m.left_at IS NULL",
                new MapSqlParameterSource("ids", byId.keySet()), rs -> {
                    byId.get(rs.getObject(2, UUID.class)).members().add(new Member(rs.getObject(1, UUID.class),
                            rs.getObject(3, UUID.class), rs.getObject(4, UUID.class), rs.getString(5),
                            rs.getBoolean(6), rs.getBoolean(7)));
                });
        return byRoot;
    }

    private void apply(UUID tenantId, UUID root, Incident incident, Map<UUID, Correlation.Symptom> symptoms,
                       Map<UUID, Correlation.Down> down, Correlation.Result result, Instant now) {
        Correlation.Down rootDown = down.get(root);
        if (incident == null && (rootDown == null || symptoms.isEmpty())) {
            return;
        }
        boolean probable = !symptoms.isEmpty() && symptoms.values().stream().allMatch(Correlation.Symptom::suppress);
        UUID incidentId = incident == null ? UuidV7.generate() : incident.incidentId();
        if (incident == null) {
            jdbc.update("INSERT INTO platform.incident (incident_id, tenant_id, root_entity_id, state, cause, "
                            + "rule_version, opened_at, updated_at) "
                            + "VALUES (:id, :tenant, :root, 'OPEN', :cause, :version, :now, :now)",
                    new MapSqlParameterSource("id", incidentId).addValue("tenant", tenantId).addValue("root", root)
                            .addValue("cause", probable ? "PROBABLE" : "INCONCLUSIVE")
                            .addValue("version", Correlation.RULE_VERSION).addValue("now", Timestamp.from(now)));
        }
        List<Member> members = incident == null ? List.of() : incident.members();
        Set<UUID> present = new HashSet<>();
        boolean anyOpen = false;
        for (Member member : members) {
            Correlation.Down current = down.get(member.entityId());
            boolean sameAlert = current != null && current.alertId().equals(member.alertId());
            boolean isRoot = member.entityId().equals(root);
            if (!member.alertOpen()) {
                leave(member, "recovered", now);
            } else if (isRoot) {
                present.add(member.alertId());
                anyOpen = true;
            } else if (sameAlert && symptoms.containsKey(member.entityId())) {
                present.add(member.alertId());
                anyOpen = true;
                Correlation.Symptom symptom = symptoms.get(member.entityId());
                if (symptom.suppress() && !member.suppressed()) {
                    suppress(tenantId, member.memberId(), member.alertId());
                } else if (!symptom.suppress() && member.suppressed()) {
                    // The grouping stays, but it no longer justifies keeping the message back.
                    unsuppress(tenantId, member, symptom.reason(), now);
                }
            } else if (result.awaiting().contains(member.entityId())) {
                // Its upstream has only just returned, whether or not the root has.
                present.add(member.alertId());
                anyOpen = true;
            } else if (rootDown == null || sameAlert) {
                // Measured again and still failing, or no longer explained by this root: it stands alone.
                leave(member, "no longer explained by this cause", now);
                release(tenantId, member.alertId(), now);
            } else {
                present.add(member.alertId());
                anyOpen = true;
            }
        }
        if (rootDown != null) {
            if (!present.contains(rootDown.alertId()) && !symptoms.isEmpty()) {
                join(tenantId, incidentId, rootDown.alertId(), root, "ROOT", "not responding", now);
                anyOpen = true;
            }
            symptoms.forEach((device, symptom) -> {
                UUID alertId = down.get(device).alertId();
                if (!present.contains(alertId)) {
                    UUID member = join(tenantId, incidentId, alertId, device, "SYMPTOM", symptom.reason(), now);
                    if (member != null && symptom.suppress()) {
                        suppress(tenantId, member, alertId);
                    } else if (member != null) {
                        releaseMessages(tenantId, alertId, now);
                    }
                }
            });
            anyOpen = anyOpen || !symptoms.isEmpty();
        }
        String state = !anyOpen ? "RESOLVED" : rootDown != null ? "OPEN" : "RECOVERING";
        if (incident != null && "RESOLVED".equals(incident.state()) && "RESOLVED".equals(state)) {
            return;
        }
        jdbc.update("UPDATE platform.incident SET state = :state, updated_at = :now, resolved_at = :resolved, "
                        + "cause = CASE WHEN :grouped THEN :cause ELSE cause END "
                        + "WHERE incident_id = :id AND (state <> :state OR (:grouped AND cause <> :cause))",
                new MapSqlParameterSource("id", incidentId).addValue("state", state)
                        .addValue("now", Timestamp.from(now))
                        .addValue("resolved", "RESOLVED".equals(state) ? Timestamp.from(now) : null)
                        .addValue("grouped", !symptoms.isEmpty())
                        .addValue("cause", probable ? "PROBABLE" : "INCONCLUSIVE"));
    }

    private void absorb(Incident incident, Instant now) {
        incident.members().forEach(member -> leave(member, "cause found further up", now));
        jdbc.update("UPDATE platform.incident SET state = 'RESOLVED', updated_at = :now, resolved_at = :now "
                        + "WHERE incident_id = :id AND state <> 'RESOLVED'",
                new MapSqlParameterSource("id", incident.incidentId()).addValue("now", Timestamp.from(now)));
    }

    /** Links an alert. Skips it, to be retried, if the evaluator is changing it at this moment. */
    private UUID join(UUID tenantId, UUID incidentId, UUID alertId, UUID entityId, String role, String reason,
                      Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource("tenant", tenantId).addValue("alert", alertId);
        if (jdbc.queryForList("SELECT alert_id FROM platform.alert_current WHERE tenant_id = :tenant "
                + "AND alert_id = :alert AND lifecycle_state <> 'CLOSED' FOR UPDATE SKIP LOCKED", params).isEmpty()) {
            return null;
        }
        UUID memberId = UuidV7.generate();
        jdbc.update("INSERT INTO platform.incident_member (member_id, incident_id, alert_id, entity_id, "
                        + "causal_role, suppressed, reason, joined_at) "
                        + "VALUES (:member, :incident, :alert, :entity, :role, FALSE, :reason, :now)",
                params.addValue("member", memberId).addValue("incident", incidentId).addValue("entity", entityId)
                        .addValue("role", role).addValue("reason", reason).addValue("now", Timestamp.from(now)));
        jdbc.update("UPDATE platform.alert_current SET incident_id = :incident "
                + "WHERE tenant_id = :tenant AND alert_id = :alert", params);
        return memberId;
    }

    private void leave(Member member, String reason, Instant now) {
        jdbc.update("UPDATE platform.incident_member SET left_at = :now, reason = :reason WHERE member_id = :member",
                new MapSqlParameterSource("member", member.memberId()).addValue("reason", reason)
                        .addValue("now", Timestamp.from(now)));
    }

    /** Only a message that is still waiting can be held back; one already sent stays sent. */
    private void suppress(UUID tenantId, UUID memberId, UUID alertId) {
        MapSqlParameterSource params = new MapSqlParameterSource("tenant", tenantId).addValue("alert", alertId)
                .addValue("member", memberId);
        if (jdbc.queryForList("SELECT alert_id FROM platform.alert_current WHERE tenant_id = :tenant "
                + "AND alert_id = :alert AND lifecycle_state <> 'CLOSED' FOR UPDATE SKIP LOCKED", params).isEmpty()) {
            return;
        }
        jdbc.update("UPDATE platform.alert_notify_delivery SET status = 'SUPPRESSED' WHERE tenant_id = :tenant "
                + "AND alert_id = :alert AND event_kind = 'OPEN' AND status = 'PENDING' AND attempts = 0", params);
        jdbc.update("UPDATE platform.incident_member SET suppressed = TRUE WHERE member_id = :member", params);
    }

    private void unsuppress(UUID tenantId, Member member, String reason, Instant now) {
        releaseMessages(tenantId, member.alertId(), now);
        jdbc.update("UPDATE platform.incident_member SET suppressed = FALSE, reason = :reason "
                        + "WHERE member_id = :member",
                new MapSqlParameterSource("member", member.memberId()).addValue("reason", reason));
    }

    private void release(UUID tenantId, UUID alertId, Instant now) {
        releaseMessages(tenantId, alertId, now);
        jdbc.update("UPDATE platform.alert_current SET incident_id = NULL "
                        + "WHERE tenant_id = :tenant AND alert_id = :alert",
                new MapSqlParameterSource("tenant", tenantId).addValue("alert", alertId));
    }

    private void releaseMessages(UUID tenantId, UUID alertId, Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource("tenant", tenantId).addValue("alert", alertId)
                .addValue("now", Timestamp.from(now));
        jdbc.update("UPDATE platform.alert_notify_delivery SET status = 'PENDING', next_attempt_at = :now, "
                + "updated_at = :now WHERE tenant_id = :tenant AND alert_id = :alert AND status = 'SUPPRESSED'",
                params);
    }
}
