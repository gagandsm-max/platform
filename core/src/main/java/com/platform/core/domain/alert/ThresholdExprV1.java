package com.platform.core.domain.alert;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.UUID;

/**
 * Discriminated union for {@code ThresholdExprV1} across STATIC, DURATION, CONSECUTIVE,
 * RATE, BASELINE, MISSING, COMPOSITE, GROUP, DEPENDENCY, and BUSINESS_TIME.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ThresholdExprV1(
        @JsonProperty("expr_id") String exprId,
        String kind,
        @JsonProperty("input_ref") String inputRef,
        ComparisonV1 fire,
        ComparisonV1 clear,
        ComparisonV1 comparison,
        ThresholdExprV1 child,
        List<ThresholdExprV1> children,
        String operator,
        @JsonProperty("duration_seconds") Integer durationSeconds,
        @JsonProperty("unknown_behavior") String unknownBehavior,
        @JsonProperty("unknown_grace_seconds") Integer unknownGraceSeconds,
        @JsonProperty("required_true_count") Integer requiredTrueCount,
        @JsonProperty("minimum_interval_seconds") Integer minimumIntervalSeconds,
        @JsonProperty("expected_cadence_seconds") Integer expectedCadenceSeconds,
        @JsonProperty("freshness_deadline_seconds") Integer freshnessDeadlineSeconds,
        @JsonProperty("member_selector") SubjectSelectorV1 memberSelector,
        String aggregation,
        @JsonProperty("min_qualified_members") Integer minQualifiedMembers,
        @JsonProperty("count_threshold") Integer countThreshold,
        @JsonProperty("percent_threshold") Double percentThreshold,
        @JsonProperty("evaluation_window_seconds") Integer evaluationWindowSeconds,
        @JsonProperty("alignment_tolerance_seconds") Integer alignmentToleranceSeconds,
        @JsonProperty("baseline_id") String baselineId,
        @JsonProperty("baseline_version_no") Integer baselineVersionNo,
        @JsonProperty("reference_window_seconds") Integer referenceWindowSeconds,
        @JsonProperty("minimum_qualified_samples") Integer minimumQualifiedSamples,
        @JsonProperty("deviation_mode") String deviationMode,
        @JsonProperty("deviation_comparison") String deviationComparison,
        @JsonProperty("deviation_threshold") Double deviationThreshold,
        @JsonProperty("deviation_threshold_high") Double deviationThresholdHigh,
        @JsonProperty("deviation_unit") String deviationUnit,
        @JsonProperty("max_baseline_age_seconds") Integer maxBaselineAgeSeconds,
        @JsonProperty("stale_behavior") String staleBehavior,
        @JsonProperty("fallback_policy_id") UUID fallbackPolicyId,
        @JsonProperty("fallback_policy_version_no") Integer fallbackPolicyVersionNo,
        @JsonProperty("dependency_relationship_id") UUID dependencyRelationshipId,
        @JsonProperty("dependency_min_confidence") String dependencyMinConfidence,
        @JsonProperty("dependency_max_age_seconds") Integer dependencyMaxAgeSeconds,
        @JsonProperty("dependency_semantic_states") List<String> dependencySemanticStates,
        @JsonProperty("dependency_maintenance_active") Boolean dependencyMaintenanceActive,
        @JsonProperty("dependency_combine") String dependencyCombine,
        @JsonProperty("dependency_action") String dependencyAction,
        @JsonProperty("calendar_id") UUID calendarId,
        @JsonProperty("calendar_version_no") Integer calendarVersionNo,
        @JsonProperty("blackout_calendar_id") UUID blackoutCalendarId,
        @JsonProperty("blackout_calendar_version_no") Integer blackoutCalendarVersionNo,
        String applicability,
        @JsonProperty("gap_behavior") String gapBehavior,
        @JsonProperty("fold_behavior") String foldBehavior,
        @JsonProperty("timezone") String timezone
) {
    public static ThresholdExprV1 staticExpr(String exprId, String inputRef, ComparisonV1 fire, ComparisonV1 clear) {
        return new ThresholdExprV1(
                exprId, "STATIC", inputRef, fire, clear, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null
        );
    }

    public static ThresholdExprV1 duration(
            String exprId,
            ThresholdExprV1 child,
            int durationSeconds,
            String unknownBehavior,
            int unknownGraceSeconds
    ) {
        return new ThresholdExprV1(
                exprId, "DURATION", null, null, null, null, child, null, null,
                durationSeconds, unknownBehavior, unknownGraceSeconds, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null
        );
    }

    public static ThresholdExprV1 consecutive(
            String exprId,
            ThresholdExprV1 child,
            int requiredTrueCount,
            String unknownBehavior
    ) {
        return new ThresholdExprV1(
                exprId, "CONSECUTIVE", null, null, null, null, child, null, null,
                null, unknownBehavior, null, requiredTrueCount, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null
        );
    }

    public static ThresholdExprV1 rate(
            String exprId,
            String inputRef,
            ComparisonV1 comparison,
            int minimumIntervalSeconds
    ) {
        return new ThresholdExprV1(
                exprId, "RATE", inputRef, null, null, comparison, null, null, null,
                null, null, null, null, minimumIntervalSeconds, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null
        );
    }

    public static ThresholdExprV1 missing(
            String exprId,
            String inputRef,
            int expectedCadenceSeconds,
            int freshnessDeadlineSeconds
    ) {
        return new ThresholdExprV1(
                exprId, "MISSING", inputRef, null, null, null, null, null, null,
                null, null, null, null, null, expectedCadenceSeconds, freshnessDeadlineSeconds,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null
        );
    }

    public static ThresholdExprV1 composite(String exprId, String operator, List<ThresholdExprV1> children) {
        return new ThresholdExprV1(
                exprId, "COMPOSITE", null, null, null, null, null, children, operator,
                null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null
        );
    }

    public static ThresholdExprV1 group(
            String exprId,
            SubjectSelectorV1 memberSelector,
            ThresholdExprV1 child,
            String aggregation,
            int minQualifiedMembers,
            Integer countThreshold,
            Double percentThreshold,
            int evaluationWindowSeconds,
            int alignmentToleranceSeconds
    ) {
        return new ThresholdExprV1(
                exprId, "GROUP", null, null, null, null, child, null, null,
                null, null, null, null, null, null, null, memberSelector, aggregation,
                minQualifiedMembers, countThreshold, percentThreshold, evaluationWindowSeconds,
                alignmentToleranceSeconds, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null
        );
    }
}
