package com.platform.core.ingestion.dto;

import java.util.List;
import java.util.Objects;

/**
 * Mixed Sensor upload batch: numeric gauges, exact Counter64 and source-faithful typed evidence.
 * All families publish inside one Kafka transaction; existing replay and ACK custody remains unchanged.
 */
public record TelemetryObservationBatch(
        List<CanonicalObservation> numericObservations,
        List<CanonicalCounterObservation> counterObservations,
        List<com.platform.core.ingestion.typed.CanonicalTypedObservation> typedObservations
) {
    public TelemetryObservationBatch {
        numericObservations = List.copyOf(Objects.requireNonNullElse(numericObservations, List.of()));
        counterObservations = List.copyOf(Objects.requireNonNullElse(counterObservations, List.of()));
        typedObservations = List.copyOf(Objects.requireNonNullElse(typedObservations, List.of()));
    }

    public TelemetryObservationBatch(List<CanonicalObservation> numeric, List<CanonicalCounterObservation> counters) {
        this(numeric,counters,List.of());
    }

    public static TelemetryObservationBatch ofNumeric(List<CanonicalObservation> numeric) {
        return new TelemetryObservationBatch(numeric, List.of());
    }

    public boolean isEmpty() {
        return numericObservations.isEmpty() && counterObservations.isEmpty() && typedObservations.isEmpty();
    }

    public int size() {
        return numericObservations.size() + counterObservations.size() + typedObservations.size();
    }
}
