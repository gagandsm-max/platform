package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PocOfflinePolicyReplayCliTest {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final String VALID_COMMIT = "a".repeat(40);
    private static final String VALID_TREE = "b".repeat(40);

    @Test
    void generatesTwoDistinctRealEvaluatorReplayReceiptsWithDebounceNegativeAndShadowLimitation(@TempDir Path tmp) throws Exception {
        var result = PocOfflinePolicyReplayCli.generateDefaultPolicyReplays(tmp, VALID_COMMIT, VALID_TREE);

        assertTrue(Files.isRegularFile(result.backtestReceiptPath()));
        assertTrue(Files.isRegularFile(result.shadowReceiptPath()));
        assertTrue(Files.isRegularFile(result.definitionPath()));
        assertTrue(result.backtestSha256().matches("[0-9a-f]{64}"));
        assertTrue(result.shadowSha256().matches("[0-9a-f]{64}"));
        assertNotEquals(result.backtestSha256(), result.shadowSha256(),
                "BACKTEST and SHADOW must reference distinct offline replay receipts");

        byte[] btBytes = Files.readAllBytes(result.backtestReceiptPath());
        byte[] shBytes = Files.readAllBytes(result.shadowReceiptPath());
        byte[] defBytes = Files.readAllBytes(result.definitionPath());
        assertEquals(sha256(btBytes), result.backtestSha256());
        assertEquals(sha256(shBytes), result.shadowSha256());
        assertEquals(sha256(defBytes), result.definitionSha256());

        JsonNode bt = JSON.readTree(btBytes);
        JsonNode sh = JSON.readTree(shBytes);

        assertEquals("OFFLINE_REPLAY", bt.get("mode").asText());
        assertEquals("D04_FAILURE_AND_RECOVERY", bt.get("replay_scenario").asText());
        assertEquals(ThresholdEvaluator.class.getName(), bt.get("execution_engine").asText());
        assertEquals(VALID_COMMIT, bt.get("candidate_commit").asText());
        assertEquals(VALID_TREE, bt.get("candidate_tree").asText());
        assertEquals(result.definitionSha256(), bt.get("policy_definition_sha256").asText());
        assertTrue(bt.get("replay_passed").asBoolean());
        assertFalse(bt.get("live_shadow_validation").asBoolean());
        assertEquals(bt.get("ticks").size(), bt.get("tick_count").asInt());
        assertTrue(bt.get("tick_count").asInt() >= 6);
        assertEquals("TRUE", bt.get("ticks").get(2).get("outcome").asText());
        assertTrue(java.util.Set.of("DOWN", "DEGRADED").contains(bt.get("ticks").get(2).get("semantic_state").asText()));
        assertEquals(1, bt.get("ticks").get(4).get("consecutive_clear_count").asInt(),
                "Replayed tick must preserve P-05 clearCount=1");
        assertTrue(bt.get("ticks").get(5).get("recovery_qualified").asBoolean());

        assertEquals("OFFLINE_REPLAY", sh.get("mode").asText());
        assertEquals("HEALTHY_ONLY_BASELINE", sh.get("replay_scenario").asText());
        assertEquals(ThresholdEvaluator.class.getName(), sh.get("execution_engine").asText());
        assertEquals(VALID_COMMIT, sh.get("candidate_commit").asText());
        assertEquals(VALID_TREE, sh.get("candidate_tree").asText());
        assertEquals(result.definitionSha256(), sh.get("policy_definition_sha256").asText());
        assertTrue(sh.get("replay_passed").asBoolean());
        assertFalse(sh.get("live_shadow_validation").asBoolean());
        assertEquals("L-SHADOW", sh.get("limitation_id").asText());
        assertEquals(0, sh.get("alerts_fired").asInt());
        assertEquals(sh.get("ticks").size(), sh.get("tick_count").asInt());
        assertTrue(sh.get("tick_count").asInt() >= 11);

        int consecutiveSnmpOnly = 0;
        int maxSnmpOnlyStreak = 0;
        for (JsonNode tick : sh.get("ticks")) {
            assertNotEquals("DOWN", tick.get("semantic_state").asText());
            assertNotEquals("TRUE", tick.get("outcome").asText());
            if (tick.get("snmp_reachability").asDouble() == 0.0 && tick.get("icmp_reachability").asDouble() == 1.0) {
                consecutiveSnmpOnly++;
                maxSnmpOnlyStreak = Math.max(maxSnmpOnlyStreak, consecutiveSnmpOnly);
            } else {
                consecutiveSnmpOnly = 0;
            }
        }
        assertTrue(maxSnmpOnlyStreak >= 4, "Healthy-negative replay must hold SNMP-only across >= 3-cycle P-04 debounce");

        AlertPolicyDefinitionV1 def = JSON.readValue(defBytes, AlertPolicyDefinitionV1.class);
        AlertPolicyValidator.validateOrThrow(java.util.UUID.randomUUID(), def);
    }

    @Test
    void rejectsInvalidIdentityStringsFailClosed(@TempDir Path tmp) {
        for (String bad : new String[]{"", "unknown", "head123", "A".repeat(40), "g".repeat(40), "a".repeat(39), "a".repeat(41)}) {
            assertThrows(IllegalArgumentException.class, () ->
                    PocOfflinePolicyReplayCli.generateDefaultPolicyReplays(tmp.resolve("o1"), bad, VALID_TREE));
            assertThrows(IllegalArgumentException.class, () ->
                    PocOfflinePolicyReplayCli.generateDefaultPolicyReplays(tmp.resolve("o2"), VALID_COMMIT, bad));
        }
        assertThrows(IllegalArgumentException.class, () ->
                PocOfflinePolicyReplayCli.main(new String[]{"--out-dir", tmp.resolve("cli").toString(), "--candidate-commit", "head123", "--candidate-tree", VALID_TREE}));
        assertThrows(IllegalArgumentException.class, () ->
                PocOfflinePolicyReplayCli.main(new String[]{"--out-dir", tmp.resolve("cli2").toString(), "--candidate-commit", VALID_COMMIT}));
    }

    @Test
    void rejectsInvalidPolicyDefinitionFailClosed(@TempDir Path tmp) throws Exception {
        Path badPolicy = tmp.resolve("bad-policy.json");
        Files.writeString(badPolicy, "{\"schema_version\":\"1.0\"}", StandardCharsets.UTF_8);
        assertThrows(Exception.class, () ->
                PocOfflinePolicyReplayCli.generateReplaysFromPolicyFile(badPolicy, tmp.resolve("out"), VALID_COMMIT, VALID_TREE));
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
