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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "system.os.id,id,alpine", "system.os.version,version,3.24.1",
            "system.os.pretty_name,name,Alpine Linux v3.24",
            "system.kernel.release,release,7.0.0-44-generic",
            "system.kernel.sysname,sysname,Linux", "system.kernel.machine,machine,x86_64"
    })
    void existingHostIdentityDimensionPreserved(String metric, String key, String value) {
        ObjectNode obs = mapper.createObjectNode().put("metricKey", metric);
        obs.putObject("labels").put(key, value);
        assertEquals(Map.of(key, value), AgentIngestionValidator.extractApprovedLabels(obs, 0));
    }

    @Test
    void hostIdentityLabelsDoNotAuthorizeOtherMetricCombinations() {
        String[] metrics = {"system.os.id", "system.os.version", "system.os.pretty_name",
                "system.kernel.release", "system.kernel.sysname", "system.kernel.machine", "cpu.util", ""};
        String[] keys = {"id", "version", "name", "release", "sysname", "machine"};
        for (int m = 0; m < metrics.length; m++) {
            for (int k = 0; k < keys.length; k++) {
                if (m == k) continue;
                ObjectNode obs = mapper.createObjectNode().put("metricKey", metrics[m]);
                obs.putObject("labels").put(keys[k], "unchanged");
                IngestionException ex = assertThrows(IngestionException.class,
                        () -> AgentIngestionValidator.extractApprovedLabels(obs, 0), metrics[m] + ":" + keys[k]);
                assertEquals("ERR_AGENT_LABEL_KEY_REJECTED", ex.getCode());
            }
        }
    }

    @Test
    void hostIdentityLabelsRetainAllValueAndNormalizationBounds() {
        for (String invalid : new String[]{"", "x".repeat(129), "a\nb"}) {
            ObjectNode obs = mapper.createObjectNode().put("metricKey", "system.os.id");
            obs.putObject("labels").put("id", invalid);
            assertEquals("ERR_AGENT_LABELS_INVALID", assertThrows(IngestionException.class,
                    () -> AgentIngestionValidator.extractApprovedLabels(obs, 0)).getCode());
        }
        ObjectNode obs = mapper.createObjectNode().put("metricKey", "system.os.id");
        obs.putObject("labels").put("id", 1);
        assertEquals("ERR_AGENT_LABELS_INVALID", assertThrows(IngestionException.class,
                () -> AgentIngestionValidator.extractApprovedLabels(obs, 0)).getCode());
        obs.putObject("labels").put("id", "alpine").put(" id ", "alpine");
        assertEquals("ERR_AGENT_LABELS_INVALID", assertThrows(IngestionException.class,
                () -> AgentIngestionValidator.extractApprovedLabels(obs, 0)).getCode());
        ObjectNode labels = obs.putObject("labels");
        for (int i=0; i<17; i++) labels.put("os." + i, "bounded");
        assertEquals("ERR_AGENT_LABELS_CARDINALITY", assertThrows(IngestionException.class,
                () -> AgentIngestionValidator.extractApprovedLabels(obs, 0)).getCode());
    }

    @Test
    void partialCollectionQualityIsMetricSpecificAndFinite() {
        assertFalse(ApprovedAgentDimensionKeys.isApproved("quality"));
        for (String metric : new String[]{"system.disk.collection.invalid_rows", "system.network.collection.invalid_rows",
                "system.disk.collection.truncated_devices", "system.network.collection.truncated_interfaces"}) {
            ObjectNode obs = mapper.createObjectNode().put("metricKey", metric);
            obs.putObject("labels").put("quality", "PARTIAL");
            assertEquals(Map.of("quality", "PARTIAL"), AgentIngestionValidator.extractApprovedLabels(obs, 0));
            for (String invalid : new String[]{"COMPLETE", "GOOD", "partial", "", "x".repeat(129), "PAR\nTIAL"}) {
                obs.putObject("labels").put("quality", invalid);
                assertEquals("ERR_AGENT_LABELS_INVALID", assertThrows(IngestionException.class,
                        () -> AgentIngestionValidator.extractApprovedLabels(obs, 0)).getCode());
            }
            obs.putObject("labels").put("quality", 1);
            assertEquals("ERR_AGENT_LABELS_INVALID", assertThrows(IngestionException.class,
                    () -> AgentIngestionValidator.extractApprovedLabels(obs, 0)).getCode());
        }
        for (String metric : new String[]{"system.cpu.utilization", "system.disk.io.read_bytes", "system.network.rx.bytes", ""}) {
            ObjectNode obs = mapper.createObjectNode().put("metricKey", metric);
            obs.putObject("labels").put("quality", "PARTIAL");
            assertEquals("ERR_AGENT_LABEL_KEY_REJECTED", assertThrows(IngestionException.class,
                    () -> AgentIngestionValidator.extractApprovedLabels(obs, 0)).getCode());
        }
    }
}
