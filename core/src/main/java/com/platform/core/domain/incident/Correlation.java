package com.platform.core.domain.incident;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * corr-v1. A device that does not respond is a symptom when every device it depends on does not respond
 * either. The highest such device is the root. Nothing here reads or writes anything.
 */
final class Correlation {

    static final String RULE_VERSION = "corr-v1";

    /** A device's open "not responding" alert. */
    record Down(UUID alertId, Instant firedAt, Instant lastFailedAt, Duration interval) {
    }

    /** Why a device belongs under a root; suppress only when the root's failure is certain and fresh. */
    record Symptom(UUID root, boolean suppress, String reason) {
    }

    /**
     * @param symptoms devices explained by an upstream
     * @param awaiting devices whose upstream has recovered and which have not been measured since
     */
    record Result(Map<UUID, Symptom> symptoms, Set<UUID> awaiting) {
    }

    private Correlation() {
    }

    static Result group(Map<UUID, Set<UUID>> upstreams, Map<UUID, Down> down, Map<UUID, Instant> recoveredAt,
                        Instant now) {
        Map<UUID, Symptom> symptoms = new LinkedHashMap<>();
        Set<UUID> awaiting = new HashSet<>();
        Map<UUID, Set<UUID>> roots = new HashMap<>();
        for (UUID device : new TreeSet<>(down.keySet())) {
            Set<UUID> found = roots(device, upstreams, down, roots, new HashSet<>());
            if (found.equals(Set.of(device))) {
                for (UUID upstream : upstreams.getOrDefault(device, Set.of())) {
                    Instant recovered = recoveredAt.get(upstream);
                    if (!down.containsKey(upstream) && recovered != null
                            && !down.get(device).lastFailedAt().isAfter(recovered)) {
                        awaiting.add(device);
                    }
                }
                continue;
            }
            UUID root = found.stream()
                    .min(Comparator.<UUID, Instant>comparing(id -> down.get(id).firedAt())
                            .thenComparing(Comparator.naturalOrder()))
                    .orElseThrow();
            Down cause = down.get(root);
            if (found.size() > 1) {
                symptoms.put(device, new Symptom(root, false, "more than one upstream cause"));
            } else if (Duration.between(cause.lastFailedAt(), now).compareTo(cause.interval().multipliedBy(3)) > 0) {
                symptoms.put(device, new Symptom(root, false, "upstream reading is old"));
            } else {
                symptoms.put(device, new Symptom(root, true, "upstream is not responding"));
            }
        }
        return new Result(symptoms, awaiting);
    }

    private static Set<UUID> roots(UUID device, Map<UUID, Set<UUID>> upstreams, Map<UUID, Down> down,
                                   Map<UUID, Set<UUID>> known, Set<UUID> path) {
        Set<UUID> cached = known.get(device);
        if (cached != null) {
            return cached;
        }
        Set<UUID> above = upstreams.getOrDefault(device, Set.of());
        Set<UUID> result = new HashSet<>();
        // The API refuses loops; one written straight to the database must not recurse for ever.
        if (above.isEmpty() || !down.keySet().containsAll(above) || !path.add(device)) {
            result.add(device);
        } else {
            above.forEach(upstream -> result.addAll(roots(upstream, upstreams, down, known, path)));
            path.remove(device);
        }
        known.put(device, result);
        return result;
    }
}
