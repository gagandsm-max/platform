package com.platform.core.domain.alert;

import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.persistence.ThresholdAlertRepository;
import com.platform.core.persistence.ThresholdAlertRepository.EvalState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Evaluates accepted numeric measurements against the stored threshold rules.
 * A missing, unqualified, or old sample neither raises nor clears an alert.
 * Unknown samples use the rule's SKIP behavior: they do not advance the consecutive count.
 */
@Service
public class ThresholdAlertService {

    private static final Logger LOG = LoggerFactory.getLogger(ThresholdAlertService.class);

    static final Duration MAX_SAMPLE_AGE = Duration.ofSeconds(300);
    static final int QUALITY_UNKNOWN = 0;
    private static final List<String> INSTANCE_LABELS = List.of("mount", "service", "zone", "instance");

    private final ThresholdAlertRepository store;
    private final Clock clock;
    private AlertNotificationService notifications;

    @Autowired
    public ThresholdAlertService(ThresholdAlertRepository store) {
        this(store, Clock.systemUTC());
    }

    @Autowired(required = false)
    void setNotifications(AlertNotificationService notifications) {
        this.notifications = notifications;
    }

    ThresholdAlertService(ThresholdAlertRepository store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @Transactional("transactionManager")
    public void evaluate(List<CanonicalObservation> observations) {
        if (observations == null || observations.isEmpty()) {
            return;
        }
        Instant evaluatedAt = clock.instant();
        List<CanonicalObservation> ordered = new ArrayList<>(observations);
        ordered.sort(Comparator
                .comparing(CanonicalObservation::timestamp, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(CanonicalObservation::sequenceId, Comparator.nullsLast(Comparator.naturalOrder())));
        Map<String, Boolean> entitySeen = new HashMap<>();
        Map<String, List<ThresholdRule>> rulesByMetric = new HashMap<>();
        for (CanonicalObservation observation : ordered) {
            evaluateOne(observation, evaluatedAt, entitySeen, rulesByMetric);
        }
    }

    /** Closes, and reports as cleared, the alerts of instances that are no longer watched. */
    @Transactional("transactionManager")
    public void retire(UUID tenantId, UUID entityId, String metricId, Collection<String> kept) {
        Instant now = clock.instant();
        for (UUID alertId : store.dropState(tenantId, entityId, metricId, kept)) {
            store.closeAlert(tenantId, alertId, now);
            notify(tenantId, alertId, "CLEAR");
        }
    }

    private void evaluateOne(
            CanonicalObservation observation,
            Instant evaluatedAt,
            Map<String, Boolean> entitySeen,
            Map<String, List<ThresholdRule>> rulesByMetric
    ) {
        if (observation == null || observation.metricId() == null || observation.timestamp() == null) {
            return;
        }
        if (!qualified(observation, evaluatedAt)) {
            return;
        }
        UUID tenantId;
        UUID entityId;
        try {
            tenantId = UUID.fromString(observation.tenantId());
            entityId = UUID.fromString(observation.entityId());
        } catch (RuntimeException ex) {
            return;
        }
        String entityKey = tenantId + ":" + entityId;
        Boolean exists = entitySeen.get(entityKey);
        if (exists == null) {
            exists = store.entityExists(tenantId, entityId);
            entitySeen.put(entityKey, exists);
        }
        if (!exists) {
            return;
        }
        String ruleKey = tenantId + ":" + observation.metricId();
        List<ThresholdRule> rules = rulesByMetric.get(ruleKey);
        if (rules == null) {
            // FOR SHARE is taken once per tenant and metric and held for this transaction,
            // before any evaluation-state row lock. Disable and metric edits update the
            // rule row first, so they wait until this batch commits and then close alerts
            // the batch opened.
            rules = boundRules(tenantId, store.rulesForTenantMetric(tenantId, observation.metricId()));
            rulesByMetric.put(ruleKey, rules);
        }
        for (ThresholdRule rule : rules) {
            apply(tenantId, entityId, rule, observation);
        }
    }

    private static List<ThresholdRule> boundRules(UUID tenantId, List<ThresholdRule> loaded) {
        List<ThresholdRule> shared = new ArrayList<>();
        List<ThresholdRule> tenantRules = new ArrayList<>();
        for (ThresholdRule rule : loaded) {
            if (!rule.enabled()) {
                continue;
            }
            if (rule.tenantId() != null && !rule.tenantId().equals(tenantId)) {
                continue;
            }
            if (rule.tenantId() == null) {
                shared.add(rule);
            } else {
                tenantRules.add(rule);
            }
        }
        if (tenantRules.size() > ThresholdRuleService.MAX_ENABLED_RULES_PER_METRIC) {
            tenantRules.sort(Comparator.comparing(ThresholdRule::ruleId));
            LOG.warn(
                    "Threshold evaluation limited enabled rules for one metric kept={}",
                    ThresholdRuleService.MAX_ENABLED_RULES_PER_METRIC
            );
            tenantRules = new ArrayList<>(tenantRules.subList(0, ThresholdRuleService.MAX_ENABLED_RULES_PER_METRIC));
        }
        List<ThresholdRule> bounded = new ArrayList<>(shared.size() + tenantRules.size());
        bounded.addAll(shared);
        bounded.addAll(tenantRules);
        return bounded;
    }

    static boolean qualified(CanonicalObservation observation, Instant evaluatedAt) {
        if (observation.quality() == QUALITY_UNKNOWN) {
            return false;
        }
        if (!Double.isFinite(observation.value())) {
            return false;
        }
        Duration age = Duration.between(observation.timestamp(), evaluatedAt);
        return !age.isNegative() && age.compareTo(MAX_SAMPLE_AGE) <= 0;
    }

    private void apply(UUID tenantId, UUID entityId, ThresholdRule rule, CanonicalObservation observation) {
        String instance = instanceOf(observation);
        EvalState previous = store.lockState(tenantId, entityId, rule.ruleId(), instance);
        try {
            applyLocked(tenantId, entityId, rule, observation, instance, previous);
        } finally {
            store.unlockState(tenantId, entityId, rule.ruleId(), instance);
        }
    }

    private void applyLocked(
            UUID tenantId,
            UUID entityId,
            ThresholdRule rule,
            CanonicalObservation observation,
            String instance,
            EvalState previous
    ) {
        if (alreadyApplied(previous, observation)) {
            return;
        }
        boolean breach = rule.breaches(observation.value());
        int nextCount = breach ? previous.consecutiveCount() + 1 : 0;
        UUID openAlertId = previous.openAlertId();
        String alertKey = alertKey(rule.ruleId(), entityId, instance);
        if (openAlertId == null) {
            openAlertId = store.findOpenAlert(tenantId, alertKey).orElse(null);
        }
        if (breach && nextCount >= rule.consecutiveSamples()) {
            if (openAlertId == null) {
                openAlertId = UUID.randomUUID();
                store.insertAlert(
                        openAlertId,
                        tenantId,
                        alertKey,
                        entityId,
                        rule.ruleId(),
                        rule.severity(),
                        observation.timestamp(),
                        instance.isEmpty() ? rule.title() : bounded(rule.title() + " (" + instance + ")", 256)
                );
                notify(tenantId, openAlertId, "OPEN");
            } else {
                store.touchAlert(tenantId, openAlertId, observation.timestamp());
            }
        } else if (!breach && openAlertId != null) {
            store.closeAlert(tenantId, openAlertId, observation.timestamp());
            notify(tenantId, openAlertId, "CLEAR");
            openAlertId = null;
        }
        store.saveState(
                tenantId,
                entityId,
                rule.ruleId(),
                instance,
                new EvalState(nextCount, observation.timestamp(), observation.sequenceId(), openAlertId)
        );
    }

    private static boolean alreadyApplied(EvalState previous, CanonicalObservation observation) {
        if (previous.lastSequenceId() != null && previous.lastSequenceId().equals(observation.sequenceId())) {
            return true;
        }
        return previous.lastSampleAt() != null && !observation.timestamp().isAfter(previous.lastSampleAt());
    }

    /** Which disk, service, sensor or platform object a reading is about; empty for a whole device. */
    static String instanceOf(CanonicalObservation observation) {
        Map<String, String> labels = observation.labels();
        if (labels != null) {
            for (String key : INSTANCE_LABELS) {
                String value = labels.get(key);
                if (value != null && !value.isBlank()) {
                    return bounded(value, 200);
                }
            }
        }
        return "";
    }

    static String alertKey(UUID ruleId, UUID entityId, String instance) {
        String key = "threshold:" + ruleId + ":" + entityId;
        // The instance may be a long path, so its digest is used.
        return instance.isEmpty() ? key
                : key + ":" + UUID.nameUUIDFromBytes(instance.getBytes(StandardCharsets.UTF_8));
    }

    private static String bounded(String text, int length) {
        return text.length() <= length ? text : text.substring(0, length);
    }

    private void notify(UUID tenantId, UUID alertId, String eventKind) {
        if (notifications == null) {
            return;
        }
        notifications.enqueue(tenantId, alertId, eventKind);
    }
}
