package com.platform.core.ingestion.agentingress;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.platform.core.ingestion.dto.CanonicalCounterObservation;
import com.platform.core.ingestion.dto.CanonicalObservation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-JVM adversarial proof for canonicalBatchDigest determinism (DEF-LNX-016).
 * A single-JVM unit test is insufficient: Map.copyOf salt varies per JVM restart.
 */
class DefLnx016AdversarialDigestTest {

    private static final Instant TS = Instant.parse("2026-11-30T00:00:00Z");
    private static final int CHILD_JVMS = 8;

    @Test
    void labelInsertionOrderDoesNotChangeCanonicalIdentity() {
        ObjectMapper mapper = springLikeMapper();
        AgentIngestionValidator validator = new AgentIngestionValidator(
                mapper, null, null, null, null);

        Map<String, String> a = new LinkedHashMap<>();
        a.put("zone", "x86_pkg_temp");
        a.put("interface", "eth0");
        a.put("mount", "/");
        a.put("device", "sda");

        Map<String, String> b = new LinkedHashMap<>();
        b.put("device", "sda");
        b.put("mount", "/");
        b.put("interface", "eth0");
        b.put("zone", "x86_pkg_temp");

        String d1 = validator.canonicalBatchDigest(List.of(gauge("seq-1", a)));
        String d2 = validator.canonicalBatchDigest(List.of(gauge("seq-1", b)));
        assertEquals(d1, d2);
    }

    @Test
    void meaningfulPayloadChangeProducesDifferentDigest() {
        ObjectMapper mapper = springLikeMapper();
        AgentIngestionValidator validator = new AgentIngestionValidator(
                mapper, null, null, null, null);

        String base = validator.canonicalBatchDigest(List.of(
                gauge("seq-1", Map.of("interface", "eth0", "device", "sda"))));
        String changedLabel = validator.canonicalBatchDigest(List.of(
                gauge("seq-1", Map.of("interface", "eth1", "device", "sda"))));
        String changedValue = validator.canonicalBatchDigest(List.of(
                new CanonicalObservation(
                        "t1", "e1", "system.filesystem.utilization", "s1",
                        TS, 41.0, 1, 0, "seq-1", "AGENT_HOST",
                        Map.of("interface", "eth0", "device", "sda"))));
        assertNotEquals(base, changedLabel);
        assertNotEquals(base, changedValue);
    }

    @Test
    void instantAndTimestampSerializationIsDeterministic() {
        ObjectMapper mapper = springLikeMapper();
        AgentIngestionValidator validator = new AgentIngestionValidator(
                mapper, null, null, null, null);
        CanonicalObservation o = gauge("seq-ts", Map.of("interface", "lo"));
        String d1 = validator.canonicalBatchDigest(List.of(o));
        String d2 = validator.canonicalBatchDigest(List.of(o));
        assertEquals(d1, d2);
        assertTrue(d1.matches("[0-9a-f]{64}"));
    }

    @Test
    void defaultNullObjectMapperMustAlsoComputeDigestSafely() {
        AgentIngestionValidator validator = new AgentIngestionValidator(
                null, null, null, null, null);
        String digest = validator.canonicalBatchDigest(List.of(
                gauge("seq-null-om", Map.of("interface", "eth0", "device", "sda"))),
                List.of(counter("seq-c", Map.of("interface", "eth0"))));
        assertTrue(digest.matches("[0-9a-f]{64}"));
    }

    @Test
    void unlabelledNumericDigestRemainsCompatibleWithEmptyLabels() {
        ObjectMapper mapper = springLikeMapper();
        AgentIngestionValidator validator = new AgentIngestionValidator(
                mapper, null, null, null, null);
        CanonicalObservation bare = new CanonicalObservation(
                "t1", "e1", "system.cpu.utilization", "s1",
                TS, 10.0, 1, 0, "seq-bare", "AGENT_HOST");
        CanonicalObservation emptyLabels = new CanonicalObservation(
                "t1", "e1", "system.cpu.utilization", "s1",
                TS, 10.0, 1, 0, "seq-bare", "AGENT_HOST", Map.of());
        assertEquals(
                validator.canonicalBatchDigest(List.of(bare)),
                validator.canonicalBatchDigest(List.of(emptyLabels)));
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void crossJvmRestartsProduceIdenticalCanonicalBatchDigestForMultiKeyLabels() throws Exception {
        String classpath = System.getProperty("java.class.path");
        Path helperDir = Files.createTempDirectory("def-lnx016-digest-src-");
        String helperSimple = "DigestChild";
        Path helperSrc = helperDir.resolve(helperSimple + ".java");
        Files.writeString(helperSrc, """
                import com.fasterxml.jackson.databind.ObjectMapper;
                import com.fasterxml.jackson.databind.SerializationFeature;
                import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
                import com.platform.core.ingestion.agentingress.AgentIngestionValidator;
                import com.platform.core.ingestion.dto.CanonicalObservation;
                import java.time.Instant;
                import java.util.HashMap;
                import java.util.List;
                import java.util.Map;
                public class DigestChild {
                  public static void main(String[] args) {
                    ObjectMapper mapper = new ObjectMapper();
                    mapper.registerModule(new JavaTimeModule());
                    mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
                    AgentIngestionValidator v = new AgentIngestionValidator(
                        mapper, null, null, null, null);
                    Map<String, String> labels = new HashMap<>();
                    labels.put("interface", "eth0");
                    labels.put("device", "sda");
                    labels.put("mount", "/");
                    labels.put("zone", "x86_pkg_temp");
                    CanonicalObservation o = new CanonicalObservation(
                        "t1", "e1", "system.filesystem.utilization", "s1",
                        Instant.parse("2026-11-30T00:00:00Z"), 40.0, 1, 0,
                        "seq-adv", "AGENT_HOST", labels);
                    System.out.print(v.canonicalBatchDigest(List.of(o)));
                  }
                }
                """, StandardCharsets.UTF_8);

        Path classesDir = Files.createTempDirectory("def-lnx016-digest-classes-");
        Process compile = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "javac").toString(),
                "-cp", classpath,
                "-d", classesDir.toString(),
                helperSrc.toString())
                .redirectErrorStream(true)
                .start();
        String compileOut = new String(compile.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, compile.waitFor(), "child compile failed: " + compileOut);

        String childCp = classesDir + System.getProperty("path.separator") + classpath;
        List<String> digests = new ArrayList<>();
        for (int i = 0; i < CHILD_JVMS; i++) {
            Process child = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", childCp,
                    helperSimple)
                    .redirectErrorStream(true)
                    .start();
            String out;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
                out = reader.lines().collect(Collectors.joining()).trim();
            }
            int code = child.waitFor();
            assertEquals(0, code, "child JVM " + i + " failed: " + out);
            assertTrue(out.matches("[0-9a-f]{64}"), "child JVM " + i + " bad digest: " + out);
            digests.add(out);
        }

        Set<String> unique = new TreeSet<>(digests);
        assertEquals(1, unique.size(),
                "canonicalBatchDigest varied across JVM restarts due to unordered labels: " + unique);
    }

    private static ObjectMapper springLikeMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return mapper;
    }

    private static CanonicalObservation gauge(String seq, Map<String, String> labels) {
        return new CanonicalObservation(
                "t1", "e1", "system.filesystem.utilization", "s1",
                TS, 40.0, 1, 0, seq, "AGENT_HOST", labels);
    }

    private static CanonicalCounterObservation counter(String seq, Map<String, String> labels) {
        return new CanonicalCounterObservation(
                "t1", "e1", "system.network.rx.bytes", "s1",
                TS, new BigInteger("18446744073709551615"), 1, 0, seq, "AGENT_HOST", labels);
    }
}
