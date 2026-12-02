package com.platform.core.ingestion.agentingress;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.dto.CanonicalCounterObservation;
import com.platform.core.ingestion.dto.CanonicalObservation;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DEF-LNX-016 Core-side approved dimension persistence (not CORE-X-024 query).
 */
class DefLnx016LabelPersistenceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void approvedKeysAcceptedUnknownRejected() {
        assertTrue(ApprovedAgentDimensionKeys.isApproved("interface"));
        assertTrue(ApprovedAgentDimensionKeys.isApproved("device"));
        assertTrue(ApprovedAgentDimensionKeys.isApproved("mount"));
        assertTrue(ApprovedAgentDimensionKeys.isApproved("zone"));
        assertTrue(ApprovedAgentDimensionKeys.isApproved("os.name"));
        assertFalse(ApprovedAgentDimensionKeys.isApproved("package"));
        assertFalse(ApprovedAgentDimensionKeys.isApproved("pid"));
        assertFalse(ApprovedAgentDimensionKeys.isApproved(""));
    }

    @Test
    void extractApprovedLabelsPreservesMultiInstanceDimensions() throws Exception {
        ObjectNode obs = mapper.createObjectNode();
        ObjectNode labels = obs.putObject("labels");
        labels.put("interface", "eth0");
        labels.put("device", "sda");
        labels.put("mount", "/");
        labels.put("zone", "x86_pkg_temp");
        labels.put("os.name", "Ubuntu");

        Map<String, String> got = AgentIngestionValidator.extractApprovedLabels(obs, 0);
        assertEquals("eth0", got.get("interface"));
        assertEquals("sda", got.get("device"));
        assertEquals("/", got.get("mount"));
        assertEquals("x86_pkg_temp", got.get("zone"));
        assertEquals("Ubuntu", got.get("os.name"));
    }

    @Test
    void extractApprovedLabelsRejectsUnapprovedKey() {
        ObjectNode obs = mapper.createObjectNode();
        obs.putObject("labels").put("package", "nginx");
        IngestionException ex = assertThrows(IngestionException.class,
                () -> AgentIngestionValidator.extractApprovedLabels(obs, 3));
        assertEquals("ERR_AGENT_LABEL_KEY_REJECTED", ex.getCode());
    }

    @Test
    void canonicalRecordsRetainLabelsForClickHouseRowShape() {
        Map<String, String> labels = Map.of("interface", "ens5");
        CanonicalObservation gauge = new CanonicalObservation(
                "t", "e", "system.filesystem.utilization", "s",
                Instant.parse("2026-11-30T00:00:00Z"), 40.0, 1, 0, "seq-g", "AGENT_HOST", labels);
        assertEquals(Map.of("interface", "ens5"), gauge.labels());

        CanonicalCounterObservation counter = new CanonicalCounterObservation(
                "t", "e", "system.network.rx.bytes", "s",
                Instant.parse("2026-11-30T00:00:00Z"),
                new BigInteger("100"), 1, 0, "seq-c", "AGENT_HOST", labels);
        assertEquals(Map.of("interface", "ens5"), counter.labels());
    }
}
