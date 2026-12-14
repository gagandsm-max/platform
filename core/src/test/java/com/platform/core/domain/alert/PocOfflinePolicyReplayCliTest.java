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

    @Test
    void generatesTwoDistinctRealEvaluatorReplayReceiptsWithShadowLimitation(@TempDir Path tmp) throws Exception {
        var result = PocOfflinePolicyReplayCli.generateDefaultPolicyReplays(tmp, "head123", "tree456");

        assertTrue(Files.isRegularFile(result.backtestReceiptPath()));
        assertTrue(Files.isRegularFile(result.shadowReceiptPath()));
        assertTrue(Files.isRegularFile(result.definitionPath()));
        assertTrue(result.backtestSha256().matches("[0-9a-f]{64}"));
        assertTrue(result.shadowSha256().matches("[0-9a-f]{64}"));
        assertNotEquals(result.backtestSha256(), result.shadowSha256(),
                "BACKTEST and SHADOW must reference distinct offline replay receipts");

        byte[] btBytes = Files.readAllBytes(result.backtestReceiptPath());
        byte[] shBytes = Files.readAllBytes(result.shadowReceiptPath());
        assertEquals(sha256(btBytes), result.backtestSha256());
        assertEquals(sha256(shBytes), result.shadowSha256());

        JsonNode bt = JSON.readTree(btBytes);
        JsonNode sh = JSON.readTree(shBytes);

        assertEquals("OFFLINE_REPLAY", bt.get("mode").asText());
        assertEquals("D04_FAILURE_AND_RECOVERY", bt.get("replay_scenario").asText());
        assertTrue(bt.get("replay_passed").asBoolean());
        assertFalse(bt.get("live_shadow_validation").asBoolean());
        assertTrue(bt.get("ticks").isArray() && bt.get("ticks").size() >= 6);
        assertEquals("TRUE", bt.get("ticks").get(2).get("outcome").asText());
        assertTrue(java.util.Set.of("DOWN", "DEGRADED").contains(bt.get("ticks").get(2).get("semantic_state").asText()));
        assertEquals(1, bt.get("ticks").get(4).get("consecutive_clear_count").asInt(),
                "Replayed tick must preserve P-05 clearCount=1");
        assertTrue(bt.get("ticks").get(5).get("recovery_qualified").asBoolean());

        assertEquals("OFFLINE_REPLAY", sh.get("mode").asText());
        assertEquals("HEALTHY_ONLY_BASELINE", sh.get("replay_scenario").asText());
        assertTrue(sh.get("replay_passed").asBoolean());
        assertFalse(sh.get("live_shadow_validation").asBoolean());
        assertEquals("L-SHADOW", sh.get("limitation_id").asText());
        assertEquals(0, sh.get("alerts_fired").asInt());

        // Serialized policy definition round-trips and validates cleanly through AlertPolicyValidator.
        AlertPolicyDefinitionV1 def = JSON.readValue(Files.readAllBytes(result.definitionPath()), AlertPolicyDefinitionV1.class);
        AlertPolicyValidator.validateOrThrow(java.util.UUID.randomUUID(), def);
    }

    @Test
    void rejectsInvalidPolicyDefinitionFailClosed(@TempDir Path tmp) throws Exception {
        Path badPolicy = tmp.resolve("bad-policy.json");
        Files.writeString(badPolicy, "{\"schema_version\":\"1.0\"}", StandardCharsets.UTF_8);
        assertThrows(Exception.class, () ->
                PocOfflinePolicyReplayCli.generateReplaysFromPolicyFile(badPolicy, tmp.resolve("out"), "h", "t"));
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
