package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.platform.core.domain.health.CollectorHealthAssessment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Deterministic offline policy replay runner for Stage A / POC setup.
 *
 * <p>Executes candidate Core's real {@link AlertPolicyValidator} and {@link ThresholdEvaluator}
 * over synthetic/recorded replay sequences (no DB, network, or live SHADOW claim) to produce
 * independent SHA-256-digestible offline receipts for governed {@code BACKTEST} and
 * {@code SHADOW} lifecycle transitions. Limitation L-SHADOW: C385 {@code SHADOW} has no live
 * evaluator against streaming telemetry.
 */
public final class PocOfflinePolicyReplayCli {

    private static final UUID REPLAY_TENANT = UUID.fromString("01940000-0000-7000-8000-0000000000a1");
    private static final UUID REPLAY_ENTITY = UUID.fromString("01940000-0000-7000-8000-0000000000d4");
    private static final java.util.regex.Pattern HEX40 = java.util.regex.Pattern.compile("[0-9a-f]{40}");
    private static final Instant T0 = Instant.parse("2026-12-14T12:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper()
            .findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    public record ReplayBundleResult(
            Path backtestReceiptPath,
            String backtestSha256,
            Path shadowReceiptPath,
            String shadowSha256,
            Path definitionPath,
            String definitionSha256
    ) {
    }

    private PocOfflinePolicyReplayCli() {
    }

    public static void main(String[] args) throws Exception {
        Path outDir = null;
        Path policyFile = null;
        String candidateCommit = null;
        String candidateTree = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--out-dir" -> outDir = Path.of(requireArg(args, ++i, "--out-dir"));
                case "--policy-file" -> policyFile = Path.of(requireArg(args, ++i, "--policy-file"));
                case "--candidate-commit" -> candidateCommit = requireArg(args, ++i, "--candidate-commit");
                case "--candidate-tree" -> candidateTree = requireArg(args, ++i, "--candidate-tree");
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        if (outDir == null) {
            throw new IllegalArgumentException("--out-dir is required");
        }
        requireHex40(candidateCommit, "--candidate-commit");
        requireHex40(candidateTree, "--candidate-tree");
        ReplayBundleResult res = policyFile != null
                ? generateReplaysFromPolicyFile(policyFile, outDir, candidateCommit, candidateTree)
                : generateDefaultPolicyReplays(outDir, candidateCommit, candidateTree);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("mode", "OFFLINE_REPLAY");
        summary.put("backtest_receipt_path", res.backtestReceiptPath().toString());
        summary.put("backtest_sha256", res.backtestSha256());
        summary.put("shadow_receipt_path", res.shadowReceiptPath().toString());
        summary.put("shadow_sha256", res.shadowSha256());
        summary.put("definition_path", res.definitionPath().toString());
        summary.put("definition_sha256", res.definitionSha256());
        summary.put("limitation_id", "L-SHADOW");
        System.out.println(JSON.writeValueAsString(summary));
    }

    public static ReplayBundleResult generateDefaultPolicyReplays(
            Path outDir,
            String candidateCommit,
            String candidateTree
    ) throws Exception {
        return generateReplays(DefaultAvailabilityPolicyService.defaultDefinition(), outDir, candidateCommit, candidateTree);
    }

    public static ReplayBundleResult generateReplaysFromPolicyFile(
            Path policyFile,
            Path outDir,
            String candidateCommit,
            String candidateTree
    ) throws Exception {
        byte[] raw = Files.readAllBytes(policyFile);
        AlertPolicyDefinitionV1 def = JSON.readValue(raw, AlertPolicyDefinitionV1.class);
        return generateReplays(def, outDir, candidateCommit, candidateTree);
    }

    static ReplayBundleResult generateReplays(
            AlertPolicyDefinitionV1 def,
            Path outDir,
            String candidateCommit,
            String candidateTree
    ) throws Exception {
        requireHex40(candidateCommit, "candidateCommit");
        requireHex40(candidateTree, "candidateTree");
        AlertPolicyValidator.validateOrThrow(REPLAY_TENANT, def);
        Files.createDirectories(outDir);

        byte[] defBytes = (JSON.writeValueAsString(def) + "\n").getBytes(StandardCharsets.UTF_8);
        String defSha = sha256Hex(defBytes);
        Path defPath = outDir.resolve("default-policy-definition.json");
        Files.write(defPath, defBytes);

        Map<String, Object> backtestReceipt = runFailureAndRecoveryReplay(def, defSha, candidateCommit, candidateTree);
        Map<String, Object> shadowReceipt = runHealthyOnlyReplay(def, defSha, candidateCommit, candidateTree);

        byte[] btBytes = (JSON.writeValueAsString(backtestReceipt) + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] shBytes = (JSON.writeValueAsString(shadowReceipt) + "\n").getBytes(StandardCharsets.UTF_8);
        String btSha = sha256Hex(btBytes);
        String shSha = sha256Hex(shBytes);
        if (btSha.equals(shSha)) {
            throw new IllegalStateException("BACKTEST and SHADOW offline replay receipts must remain distinct");
        }

        Path btPath = outDir.resolve("backtest-replay-receipt.json");
        Path shPath = outDir.resolve("shadow-replay-receipt.json");
        Files.write(btPath, btBytes);
        Files.write(shPath, shBytes);

        return new ReplayBundleResult(btPath, btSha, shPath, shSha, defPath, defSha);
    }

    private static Map<String, Object> runFailureAndRecoveryReplay(
            AlertPolicyDefinitionV1 def,
            String defSha,
            String candidateCommit,
            String candidateTree
    ) {
        UUID policyId = UUID.randomUUID();
        EvalStateSnapshot state = EvalStateSnapshot.initial();
        AlertCurrent openAlert = null;
        List<Map<String, Object>> ticks = new ArrayList<>();

        // Ticks 1..3: D04 corroborated SNMP+ICMP failure across P-04 (3) cycles -> fires DOWN on tick 3
        for (int i = 0; i < 3; i++) {
            Instant ts = T0.plusSeconds(30L * i);
            EvaluationDecision dec = evaluateTick(def, ts, 0.0, 1, 0.0, 1, openAlert, state);
            ticks.add(recordTick(i + 1, ts, ts, 0.0, 0.0, 1, 1, dec));
            state = dec.nextState();
            if (i < 2) {
                if (dec.outcome() != TriState.FALSE) {
                    throw new IllegalStateException("Tick " + (i + 1) + " must accumulate P-04 before firing");
                }
            } else {
                if (dec.outcome() != TriState.TRUE
                        || (!"DOWN".equals(dec.semanticState()) && !"DEGRADED".equals(dec.semanticState()))) {
                    throw new IllegalStateException("Tick 3 must fire failure state (DOWN or DEGRADED pre-#453), got " + dec.semanticState());
                }
                openAlert = new AlertCurrent(
                        UUID.randomUUID(), REPLAY_TENANT, "policy:" + policyId + "|entity:" + REPLAY_ENTITY,
                        REPLAY_ENTITY, policyId, 1, dec.semanticState(), dec.severity(), dec.confidence(),
                        "ACKNOWLEDGED", null, "offline-replay", ts, dec.overlayFlags(),
                        3, T0, ts, "offline:ev:3", null, 1L, T0, ts);
            }
        }

        // Tick 4 (+90s): Healthy cycle #1 -> clearCount=1, stays open
        Instant good1Ts = T0.plusSeconds(90);
        EvaluationDecision g1 = evaluateTick(def, good1Ts, 1.0, 1, 1.0, 1, openAlert, state);
        ticks.add(recordTick(4, good1Ts, good1Ts, 1.0, 1.0, 1, 1, g1));
        if (g1.nextState().consecutiveClearCount() != 1 || g1.recoveryQualified()) {
            throw new IllegalStateException("Healthy cycle 1 must hold clearCount=1 and stay open");
        }
        state = g1.nextState();

        // Tick 5 (+120s): Replay of exact Tick 4 observations -> must NOT advance clearCount or resolve
        Instant replayEvalTs = T0.plusSeconds(120);
        EvaluationDecision replay = evaluateSampledTick(def, replayEvalTs, good1Ts, 1.0, 1, good1Ts, 1.0, 1, openAlert, state);
        ticks.add(recordTick(5, replayEvalTs, good1Ts, 1.0, 1.0, 1, 1, replay));
        if (replay.nextState().consecutiveClearCount() != 1 || replay.recoveryQualified()) {
            throw new IllegalStateException("Replay of tick 4 observations must not advance recovery");
        }
        state = replay.nextState();

        // Tick 6 (+150s): Genuine fresh healthy cycle #2 -> clearCount=2, recoveryQualified=true, UP
        Instant good2Ts = T0.plusSeconds(150);
        EvaluationDecision g2 = evaluateTick(def, good2Ts, 1.0, 1, 1.0, 1, openAlert, state);
        ticks.add(recordTick(6, good2Ts, good2Ts, 1.0, 1.0, 1, 1, g2));
        if (g2.nextState().consecutiveClearCount() != 2 || !g2.recoveryQualified() || !"UP".equals(g2.semanticState())) {
            throw new IllegalStateException("Healthy cycle 2 must satisfy P-05 recovery");
        }

        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schema_version", "1.0");
        receipt.put("label", "POC / NOT_CERTIFIED");
        receipt.put("mode", "OFFLINE_REPLAY");
        receipt.put("receipt_kind", "OFFLINE_REPLAY_BACKTEST");
        receipt.put("replay_scenario", "D04_FAILURE_AND_RECOVERY");
        receipt.put("execution_engine", ThresholdEvaluator.class.getName());
        receipt.put("live_shadow_validation", false);
        receipt.put("limitation_id", "L-SHADOW");
        receipt.put("limitation_note", "Generated from deterministic offline evaluator replay prior to BACKTEST transition.");
        receipt.put("generated_utc", Instant.now().toString());
        receipt.put("candidate_commit", candidateCommit);
        receipt.put("candidate_tree", candidateTree);
        receipt.put("policy_definition_sha256", defSha);
        receipt.put("replay_passed", true);
        receipt.put("alerts_fired", 1);
        receipt.put("alerts_recovered", 1);
        receipt.put("tick_count", ticks.size());
        receipt.put("ticks", ticks);
        return receipt;
    }

    private static Map<String, Object> runHealthyOnlyReplay(
            AlertPolicyDefinitionV1 def,
            String defSha,
            String candidateCommit,
            String candidateTree
    ) {
        EvalStateSnapshot state = EvalStateSnapshot.initial();
        List<Map<String, Object>> ticks = new ArrayList<>();

        // Ticks 1..3: healthy corroboration -> UP, zero fires
        for (int i = 0; i < 3; i++) {
            Instant ts = T0.plusSeconds(30L * i);
            EvaluationDecision dec = evaluateTick(def, ts, 1.0, 1, 1.0, 1, null, state);
            ticks.add(recordTick(i + 1, ts, ts, 1.0, 1.0, 1, 1, dec));
            if (dec.outcome() == TriState.TRUE || "DOWN".equals(dec.semanticState())) {
                throw new IllegalStateException("Healthy baseline must never fire or report DOWN");
            }
            state = dec.nextState();
        }

        // Ticks 4..7: SNMP failure ONLY across 4 consecutive cycles (>= P-04 3-cycle debounce)
        // while ICMP corroborates UP -> must NEVER falsely fire or report DOWN
        for (int i = 0; i < 4; i++) {
            Instant ts = T0.plusSeconds(90L + 30L * i);
            EvaluationDecision snmpOnly = evaluateTick(def, ts, 0.0, 1, 1.0, 1, null, state);
            ticks.add(recordTick(4 + i, ts, ts, 0.0, 1.0, 1, 1, snmpOnly));
            if (snmpOnly.outcome() == TriState.TRUE || "DOWN".equals(snmpOnly.semanticState())) {
                throw new IllegalStateException("SNMP-only failure across debounce must never report DOWN");
            }
            state = snmpOnly.nextState();
        }

        // Tick 8: healthy restored -> UP
        Instant t8 = T0.plusSeconds(210);
        EvaluationDecision backUp = evaluateTick(def, t8, 1.0, 1, 1.0, 1, null, state);
        ticks.add(recordTick(8, t8, t8, 1.0, 1.0, 1, 1, backUp));
        if (backUp.outcome() == TriState.TRUE || "DOWN".equals(backUp.semanticState())) {
            throw new IllegalStateException("Restored healthy tick must stay non-firing");
        }
        state = backUp.nextState();

        // Ticks 9..11: degraded telemetry quality (2) across P-04 debounce -> must NEVER assert DOWN
        for (int i = 0; i < 3; i++) {
            Instant ts = T0.plusSeconds(240L + 30L * i);
            EvaluationDecision degraded = evaluateTick(def, ts, 1.0, 2, 1.0, 1, null, state);
            ticks.add(recordTick(9 + i, ts, ts, 1.0, 1.0, 2, 1, degraded));
            if (degraded.outcome() == TriState.TRUE || "DOWN".equals(degraded.semanticState())) {
                throw new IllegalStateException("Degraded sample across debounce must never assert DOWN");
            }
            state = degraded.nextState();
        }

        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schema_version", "1.0");
        receipt.put("label", "POC / NOT_CERTIFIED");
        receipt.put("mode", "OFFLINE_REPLAY");
        receipt.put("receipt_kind", "OFFLINE_REPLAY_SHADOW_EVIDENCE");
        receipt.put("replay_scenario", "HEALTHY_ONLY_BASELINE");
        receipt.put("execution_engine", ThresholdEvaluator.class.getName());
        receipt.put("live_shadow_validation", false);
        receipt.put("limitation_id", "L-SHADOW");
        receipt.put("limitation_note",
                "In C385, SHADOW is a lifecycle label without live telemetry evaluation (Platform_22 PRD-MIA-004 gap); "
                        + "this receipt records real offline evaluator healthy-only replay evidence prior to SHADOW transition "
                        + "and does NOT claim live SHADOW validation.");
        receipt.put("generated_utc", Instant.now().toString());
        receipt.put("candidate_commit", candidateCommit);
        receipt.put("candidate_tree", candidateTree);
        receipt.put("policy_definition_sha256", defSha);
        receipt.put("replay_passed", true);
        receipt.put("alerts_fired", 0);
        receipt.put("tick_count", ticks.size());
        receipt.put("ticks", ticks);
        return receipt;
    }

    private static EvaluationDecision evaluateTick(
            AlertPolicyDefinitionV1 def,
            Instant evalTs,
            double snmpVal,
            int snmpQual,
            double icmpVal,
            int icmpQual,
            AlertCurrent openAlert,
            EvalStateSnapshot state
    ) {
        return evaluateSampledTick(def, evalTs, evalTs, snmpVal, snmpQual, evalTs, icmpVal, icmpQual, openAlert, state);
    }

    private static EvaluationDecision evaluateSampledTick(
            AlertPolicyDefinitionV1 def,
            Instant evalTs,
            Instant snmpObsTs,
            double snmpVal,
            int snmpQual,
            Instant icmpObsTs,
            double icmpVal,
            int icmpQual,
            AlertCurrent openAlert,
            EvalStateSnapshot state
    ) {
        Map<String, MetricSample> samples = Map.of(
                "snmp.reachability", new MetricSample("snmp.reachability", snmpVal, null, snmpQual, snmpObsTs, "state"),
                "icmp.reachability", new MetricSample("icmp.reachability", icmpVal, null, icmpQual, icmpObsTs, "state")
        );
        EvaluationContext ctx = new EvaluationContext(
                REPLAY_TENANT,
                REPLAY_ENTITY,
                evalTs,
                samples,
                new CollectorHealthAssessment("HEALTHY", "SENSOR_ACTIVE", "sensor-net-01", evalTs),
                openAlert,
                state
        );
        return ThresholdEvaluator.evaluatePolicy(
                def.rootCondition(), def.recoveryCondition(), def.severityMapping(), def.evidenceClass(), ctx);
    }

    private static Map<String, Object> recordTick(
            int step,
            Instant evalTs,
            Instant obsTs,
            double snmp,
            double icmp,
            int snmpQ,
            int icmpQ,
            EvaluationDecision dec
    ) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("tick", step);
        row.put("evaluated_at", evalTs.toString());
        row.put("observed_at", obsTs.toString());
        row.put("snmp_reachability", snmp);
        row.put("snmp_quality", snmpQ);
        row.put("icmp_reachability", icmp);
        row.put("icmp_quality", icmpQ);
        row.put("outcome", dec.outcome().name());
        row.put("semantic_state", dec.semanticState());
        row.put("consecutive_true_count", dec.nextState().consecutiveTrueCount());
        row.put("consecutive_clear_count", dec.nextState().consecutiveClearCount());
        row.put("recovery_qualified", dec.recoveryQualified());
        return row;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String requireHex40(String value, String label) {
        if (value == null || !HEX40.matcher(value).matches()) {
            throw new IllegalArgumentException(label + " must be a 40-character lowercase hex SHA");
        }
        return value;
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }
}
