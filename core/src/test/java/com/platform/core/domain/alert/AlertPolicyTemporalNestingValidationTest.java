package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * POC WP-A2S (LEAD-AUTHORED by Claude, NOT_CERTIFIED; needs independent review by ChatGPT or Codex).
 * Evaluation state is stored once per policy and entity, so CONSECUTIVE/DURATION nodes nested inside a
 * composite or inside each other must be rejected rather than silently never firing.
 */
class AlertPolicyTemporalNestingValidationTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");

    private static ThresholdExprV1 cpu(String id) {
        return ThresholdExprV1.staticExpr(id, "cpu.utilization",
                ComparisonV1.simple("GT", 80.0, "%"), ComparisonV1.simple("LE", 70.0, "%"));
    }

    private static AlertPolicyDefinitionV1 def(ThresholdExprV1 root) {
        return new AlertPolicyDefinitionV1("1.0",
                new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "CPU", root, null, new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300), "contract-cpu-v1", Map.of());
    }

    private static void assertRejected(ThresholdExprV1 root) {
        DomainException ex = assertThrows(DomainException.class,
                () -> AlertPolicyValidator.validateOrThrow(TENANT, def(root)));
        assertTrue(ex.getFieldErrors().values().stream().anyMatch(v -> v.contains("WP-A2S")),
                "expected the WP-A2S limitation in " + ex.getFieldErrors());
    }

    @Test
    void consecutiveAloneIsAccepted() {
        assertDoesNotThrow(() -> AlertPolicyValidator.validateOrThrow(TENANT,
                def(ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"))));
    }

    @Test
    void durationAloneIsAccepted() {
        assertDoesNotThrow(() -> AlertPolicyValidator.validateOrThrow(TENANT,
                def(ThresholdExprV1.duration("d", cpu("a"), 120, "RESET", 0))));
    }

    @Test
    void temporalOverCompositeOfStaticLeavesIsAccepted() {
        ThresholdExprV1 and = ThresholdExprV1.composite("and", "AND", List.of(cpu("a"), cpu("b")));
        assertDoesNotThrow(() -> AlertPolicyValidator.validateOrThrow(TENANT,
                def(ThresholdExprV1.consecutive("c", and, 3, "RESET"))));
    }

    @Test
    void compositeOfStaticLeavesIsAccepted() {
        assertDoesNotThrow(() -> AlertPolicyValidator.validateOrThrow(TENANT,
                def(ThresholdExprV1.composite("and", "AND", List.of(cpu("a"), cpu("b"))))));
    }

    @Test
    void consecutiveInsideAndIsRejectedWhateverTheOrder() {
        assertRejected(ThresholdExprV1.composite("and", "AND",
                List.of(ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"), cpu("b"))));
        assertRejected(ThresholdExprV1.composite("and", "AND",
                List.of(cpu("b"), ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"))));
    }

    @Test
    void durationInsideOrIsRejected() {
        assertRejected(ThresholdExprV1.composite("or", "OR",
                List.of(ThresholdExprV1.duration("d", cpu("a"), 120, "RESET", 0), cpu("b"))));
    }

    @Test
    void temporalInsideNotIsRejected() {
        assertRejected(ThresholdExprV1.composite("not", "NOT",
                List.of(ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"))));
    }

    @Test
    void temporalDeepInsideCompositeIsRejected() {
        ThresholdExprV1 inner = ThresholdExprV1.composite("or", "OR",
                List.of(ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"), cpu("m")));
        assertRejected(ThresholdExprV1.composite("and", "AND", List.of(inner, cpu("b"))));
    }

    @Test
    void temporalInsideTemporalIsRejected() {
        assertRejected(ThresholdExprV1.duration("d",
                ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"), 120, "RESET", 0));
        assertRejected(ThresholdExprV1.consecutive("c",
                ThresholdExprV1.duration("d", cpu("a"), 120, "RESET", 0), 3, "RESET"));
    }

    @Test
    void temporalUnderGroupInsideCompositeIsRejected() {
        ThresholdExprV1 group = ThresholdExprV1.group("g",
                new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"), "ANY", 1, null, null, 60, 10);
        assertRejected(ThresholdExprV1.composite("and", "AND", List.of(group, cpu("b"))));
    }

    @Test
    void recoveryConditionWithNestedTemporalIsRejected() {
        ThresholdExprV1 bad = ThresholdExprV1.composite("and", "AND",
                List.of(ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"), cpu("b")));
        AlertPolicyDefinitionV1 d = new AlertPolicyDefinitionV1("1.0",
                new SubjectSelectorV1("TENANT", null, "cpu.utilization", null, false),
                "CPU", cpu("root"), bad, new SeverityMappingV1("CRITICAL", "CLEAR", "PRESERVE_ACTIVE"),
                new EvaluationCadenceV1("FIXED_INTERVAL", 60, 300), "contract-cpu-v1", Map.of());
        DomainException ex = assertThrows(DomainException.class, () -> AlertPolicyValidator.validateOrThrow(TENANT, d));
        assertTrue(ex.getFieldErrors().keySet().stream().anyMatch(k -> k.startsWith("recovery_condition")),
                "expected a recovery_condition path in " + ex.getFieldErrors());
    }

    @Test
    void operationalBoundaryHelperFlagsPersistedUnsupportedTrees() {
        ThresholdExprV1 bad = ThresholdExprV1.composite("and", "AND",
                List.of(ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"), cpu("b")));
        org.junit.jupiter.api.Assertions.assertEquals("root.children[0]",
                AlertPolicyValidator.unsupportedTemporalNestingPath(bad, "root"));
        org.junit.jupiter.api.Assertions.assertNull(AlertPolicyValidator.unsupportedTemporalNestingPath(
                ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"), "root"));
        org.junit.jupiter.api.Assertions.assertNull(AlertPolicyValidator.unsupportedTemporalNestingPath(
                ThresholdExprV1.composite("and", "AND", List.of(cpu("a"), cpu("b"))), "root"));
        org.junit.jupiter.api.Assertions.assertEquals("root.child",
                AlertPolicyValidator.unsupportedTemporalNestingPath(ThresholdExprV1.duration("d",
                        ThresholdExprV1.consecutive("c", cpu("a"), 3, "RESET"), 120, "RESET", 0), "root"));
    }
}
