package com.platform.core.ingestion.agentingress;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.platform.core.ingestion.dto.CanonicalObservation;
import com.platform.core.telemetry.read.MetricObservationRow;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AUD-CUR-019 / DEF-016-001 A1 — authoritative producer unit preservation.
 * Source-level contracts only; no ClickHouse/Kafka runtime.
 */
class AgentMetricUnitPreservationTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void normalizeOptionalUnitPreservesValidAndUnknownSemantics() {
        assertEquals("%", AgentIngestionValidator.normalizeOptionalUnit(unitObs("%")));
        assertEquals("bytes", AgentIngestionValidator.normalizeOptionalUnit(unitObs(" bytes ")));
        assertEquals("count", AgentIngestionValidator.normalizeOptionalUnit(unitObs("count")));
        assertNull(AgentIngestionValidator.normalizeOptionalUnit(null));
        assertNull(AgentIngestionValidator.normalizeOptionalUnit(mapper.createObjectNode()));
        boolean blankRejected = false;
        try { AgentIngestionValidator.normalizeOptionalUnit(unitObs("")); } catch (RuntimeException ex) { blankRejected = true; }
        assertTrue(blankRejected, "blank unit must be rejected");
        boolean wsRejected = false;
        try { AgentIngestionValidator.normalizeOptionalUnit(unitObs("   ")); } catch (RuntimeException ex) { wsRejected = true; }
        assertTrue(wsRejected, "whitespace unit must be rejected");
        boolean overlongRejected = false;
        try {
            AgentIngestionValidator.normalizeOptionalUnit(unitObs("x".repeat(33)));
        } catch (RuntimeException ex) {
            overlongRejected = true;
        }
        assertTrue(overlongRejected, "overlong unit must be rejected");
        boolean nonTextRejected = false;
        try {
            var n = mapper.createObjectNode();
            n.put("unit", 12);
            AgentIngestionValidator.normalizeOptionalUnit(n);
        } catch (RuntimeException ex) {
            nonTextRejected = true;
        }
        assertTrue(nonTextRejected, "non-text unit must be rejected");
    }

    private JsonNode unitObs(String unit) {
        var n = mapper.createObjectNode();
        n.put("unit", unit);
        return n;
    }

    @Test
    void canonicalObservationJacksonRoundTripPreservesUnitAndMeasuredZero() throws Exception {
        CanonicalObservation withUnit = observation("system.cpu.utilization", 0.0, "%");
        String json = mapper.writeValueAsString(withUnit);
        assertTrue(json.contains("\"unit\":\"%\""));
        assertTrue(json.contains("\"value\":0.0") || json.contains("\"value\":0"));
        CanonicalObservation back = mapper.readValue(json, CanonicalObservation.class);
        assertEquals("%", back.unit());
        assertEquals(0.0, back.value());

        CanonicalObservation historical = new CanonicalObservation(
                withUnit.tenantId(), withUnit.entityId(), "system.memory.total", withUnit.sensorId(),
                withUnit.timestamp(), 1024.0, 1, 0, "seq-hist", "snmp"
        );
        assertNull(historical.unit());
        String histJson = mapper.writeValueAsString(historical);
        assertFalse(histJson.contains("\"unit\":\"%\""));
        CanonicalObservation histBack = mapper.readValue(histJson, CanonicalObservation.class);
        assertNull(histBack.unit());
    }

    @Test
    void percentVersusBytesRemainDistinctWithoutScaleConversion() {
        CanonicalObservation cpu = observation("system.cpu.utilization", 42.5, "%");
        CanonicalObservation mem = observation("system.memory.total", 8589934592.0, "bytes");
        assertEquals("%", cpu.unit());
        assertEquals("bytes", mem.unit());
        assertTrue(cpu.value() <= 100.0);
        assertTrue(mem.value() > 100.0);
        assertFalse(cpu.unit().equals(mem.unit()));
    }

    @Test
    void canonicalBatchDigestIncludesUnitIdentity() {
        AgentIngestionValidator validator = new AgentIngestionValidator(
                mapper, null, null, null, null);
        String digestPct = validator.canonicalBatchDigest(List.of(observation("system.cpu.utilization", 1.0, "%")));
        String digestBytes = validator.canonicalBatchDigest(List.of(observation("system.cpu.utilization", 1.0, "bytes")));
        String digestNull = validator.canonicalBatchDigest(List.of(observation("system.cpu.utilization", 1.0, null)));
        assertFalse(digestPct.equals(digestBytes), "unit must participate in canonical digest identity");
        assertFalse(digestPct.equals(digestNull));
    }

    @Test
    void apiObservationItemExposesNullableUnit() {
        MetricObservationRow with = new MetricObservationRow(
                Instant.parse("2026-12-04T10:00:00Z"), 12.5, null, 1, 0, "a1", "s1", "agent", Map.of(), "%");
        MetricObservationRow hist = new MetricObservationRow(
                Instant.parse("2026-12-04T10:00:00Z"), 12.5, null, 1, 0, "a1", "s1", "agent", Map.of(), null);
        assertEquals("%", with.unit());
        assertNull(hist.unit());
    }

    @Test void windowsCanonicalFilesystemAndNicDimensionsSurviveIngress() {
        for (String suffix : List.of("total","available","used","utilization")) {
            var obs=mapper.createObjectNode().put("metricKey","system.filesystem."+suffix);
            obs.putObject("labels").put("mount","C:/").put("device","Volume{synthetic-guid}");
            assertEquals(Map.of("mount","C:/", "device","Volume{synthetic-guid}"),AgentIngestionValidator.extractApprovedLabels(obs,0));
        }
        for(String suffix:List.of("rx.bytes","tx.bytes","rx.errors","tx.errors","rx.dropped","tx.dropped")) {
            var obs=mapper.createObjectNode().put("metricKey","system.network."+suffix);
            obs.putObject("labels").put("interface","Ethernet").put("device","{synthetic-interface-guid}");
            assertEquals(Map.of("interface","Ethernet","device","{synthetic-interface-guid}"),AgentIngestionValidator.extractApprovedLabels(obs,0));
        }
        for(String historical:List.of("volume_id","interface_id")) {
            var obs=mapper.createObjectNode().put("metricKey","system.network.rx.bytes");obs.putObject("labels").put(historical,"synthetic");
            org.junit.jupiter.api.Assertions.assertThrows(com.platform.core.ingestion.IngestionException.class,()->AgentIngestionValidator.extractApprovedLabels(obs,0));
        }
    }

    private static CanonicalObservation observation(String metricId, double value, String unit) {
        return new CanonicalObservation(
                "018f0e0a-0000-7000-8000-0000000000a1",
                "018f0e0a-0000-7000-8000-0000000000e1",
                metricId,
                "sensor-1",
                Instant.parse("2026-12-04T10:00:00Z"),
                value,
                1,
                0,
                "seq-1",
                "AGENT_HOST",
                Map.of(),
                unit
        );
    }
}
