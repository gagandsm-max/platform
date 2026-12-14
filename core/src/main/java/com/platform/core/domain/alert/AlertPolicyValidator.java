package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Recursive server-side validator for {@link AlertPolicyDefinitionV1} (Platform_17 §15.2).
 * Rejects invalid or nested-GROUP expressions with typed field/path errors and never silently mutates input.
 */
public final class AlertPolicyValidator {

    private static final int MAX_DEPTH = 16;
    private static final int MAX_NODES = 128;

    private static final Set<String> VALID_SCOPE_KINDS = Set.of(
            "TENANT", "REGION", "SITE", "GROUP", "SERVICE", "ENTITY");
    private static final Set<String> VALID_SEVERITIES = Set.of(
            "INFO", "WARNING", "MINOR", "MAJOR", "CRITICAL");
    private static final Set<String> VALID_ON_FALSE = Set.of("NO_FIRE", "CLEAR");
    private static final Set<String> VALID_ON_UNKNOWN = Set.of("NO_FIRE", "PRESERVE_ACTIVE");
    private static final Set<String> VALID_OPERATORS = Set.of(
            "GT", "GE", "LT", "LE", "EQ", "NE", "INSIDE", "OUTSIDE");

    private AlertPolicyValidator() {
    }

    public static void validateOrThrow(UUID tenantId, AlertPolicyDefinitionV1 def) {
        Map<String, String> errors = new LinkedHashMap<>();
        String nestedGroupPath = findNestedGroupPath(def == null ? null : def.rootCondition(), "root_condition", false);
        if (nestedGroupPath == null && def != null && def.recoveryCondition() != null) {
            nestedGroupPath = findNestedGroupPath(def.recoveryCondition(), "recovery_condition", false);
        }
        if (nestedGroupPath != null) {
            throw new DomainException(
                    "NESTED_GROUP_NOT_SUPPORTED_V1",
                    "Nested GROUP expressions are not permitted in AlertPolicyDefinitionV1",
                    Map.of(nestedGroupPath, "NESTED_GROUP_NOT_SUPPORTED_V1")
            );
        }

        if (def == null) {
            throw new DomainException("VALIDATION_FAILED", "Policy definition is required", Map.of("definition", "REQUIRED"));
        }
        if (!"1.0".equals(def.schemaVersion())) {
            errors.put("schema_version", "schema_version must be '1.0'");
        }
        if (def.evidenceClass() == null || def.evidenceClass().isBlank()) {
            errors.put("evidence_class", "evidence_class is required");
        }
        if (def.evidenceContractRef() == null || def.evidenceContractRef().isBlank()) {
            errors.put("evidence_contract_ref", "evidence_contract_ref is required");
        }

        validateSubjectSelector(def.subjectSelector(), "subject_selector", errors);
        validateSeverityMapping(def.severityMapping(), "severity_mapping", errors);
        validateCadence(def.evaluationCadence(), "evaluation_cadence", errors);

        Set<String> exprIds = new HashSet<>();
        int[] nodeCount = new int[]{0};
        if (def.rootCondition() == null) {
            errors.put("root_condition", "root_condition is required");
        } else {
            validateExpr(def.rootCondition(), "root_condition", 0, nodeCount, exprIds, errors);
        }
        if (def.recoveryCondition() != null) {
            validateExpr(def.recoveryCondition(), "recovery_condition", 0, nodeCount, exprIds, errors);
        }

        if (!errors.isEmpty()) {
            throw new DomainException("VALIDATION_FAILED", "Alert policy definition is invalid", errors);
        }
    }

    private static String findNestedGroupPath(ThresholdExprV1 expr, String path, boolean insideGroup) {
        if (expr == null) {
            return null;
        }
        boolean isGroup = "GROUP".equals(expr.kind());
        if (isGroup && insideGroup) {
            return path;
        }
        boolean nextInside = insideGroup || isGroup;
        if (expr.child() != null) {
            String nested = findNestedGroupPath(expr.child(), path + ".child", nextInside);
            if (nested != null) {
                return nested;
            }
        }
        if (expr.children() != null) {
            for (int i = 0; i < expr.children().size(); i++) {
                String nested = findNestedGroupPath(expr.children().get(i), path + ".children[" + i + "]", nextInside);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static void validateSubjectSelector(SubjectSelectorV1 selector, String path, Map<String, String> errors) {
        if (selector == null) {
            errors.put(path, "subject_selector is required");
            return;
        }
        if (selector.scopeKind() == null || !VALID_SCOPE_KINDS.contains(selector.scopeKind())) {
            errors.put(path + ".scope_kind", "unsupported scope_kind");
        } else if ("TENANT".equals(selector.scopeKind())) {
            if (selector.scopeId() != null) {
                errors.put(path + ".scope_id", "scope_id must be null for TENANT scope");
            }
        } else if (selector.scopeId() == null) {
            errors.put(path + ".scope_id", "scope_id is required for non-TENANT scope");
        }
    }

    private static void validateSeverityMapping(SeverityMappingV1 map, String path, Map<String, String> errors) {
        if (map == null) {
            errors.put(path, "severity_mapping is required");
            return;
        }
        if (map.onTrue() == null || !VALID_SEVERITIES.contains(map.onTrue())) {
            errors.put(path + ".on_true", "unsupported severity");
        }
        if (map.onFalse() == null || !VALID_ON_FALSE.contains(map.onFalse())) {
            errors.put(path + ".on_false", "on_false must be NO_FIRE or CLEAR");
        }
        if (map.onUnknown() == null || !VALID_ON_UNKNOWN.contains(map.onUnknown())) {
            errors.put(path + ".on_unknown", "on_unknown must be NO_FIRE or PRESERVE_ACTIVE");
        }
    }

    private static void validateCadence(EvaluationCadenceV1 cadence, String path, Map<String, String> errors) {
        if (cadence == null) {
            errors.put(path, "evaluation_cadence is required");
            return;
        }
        if ("FIXED_INTERVAL".equals(cadence.mode())) {
            if (cadence.intervalSeconds() == null || cadence.intervalSeconds() <= 0) {
                errors.put(path + ".interval_seconds", "FIXED_INTERVAL requires interval_seconds > 0");
            }
        } else if ("ON_EVIDENCE".equals(cadence.mode())) {
            if (cadence.intervalSeconds() != null) {
                errors.put(path + ".interval_seconds", "ON_EVIDENCE requires interval_seconds = null");
            }
        } else {
            errors.put(path + ".mode", "mode must be FIXED_INTERVAL or ON_EVIDENCE");
        }
        if (cadence.maxStalenessSeconds() == null || cadence.maxStalenessSeconds() <= 0) {
            errors.put(path + ".max_staleness_seconds", "max_staleness_seconds must be > 0");
        }
        if (cadence.recoveryStabilityCount() != null
                && (cadence.recoveryStabilityCount() < 1
                    || cadence.recoveryStabilityCount() > EvaluationCadenceV1.MAX_RECOVERY_STABILITY_COUNT)) {
            errors.put(path + ".recovery_stability_count",
                    "recovery_stability_count must be between 1 and " + EvaluationCadenceV1.MAX_RECOVERY_STABILITY_COUNT);
        }
    }

    private static void validateExpr(
            ThresholdExprV1 expr,
            String path,
            int depth,
            int[] nodeCount,
            Set<String> exprIds,
            Map<String, String> errors
    ) {
        if (depth > MAX_DEPTH) {
            errors.put(path, "expression depth exceeds BUILD-130 maximum " + MAX_DEPTH);
            return;
        }
        nodeCount[0]++;
        if (nodeCount[0] > MAX_NODES) {
            errors.put(path, "expression node count exceeds BUILD-130 maximum " + MAX_NODES);
            return;
        }
        if (expr.exprId() == null || expr.exprId().isBlank()) {
            errors.put(path + ".expr_id", "expr_id is required");
        } else if (!exprIds.add(expr.exprId())) {
            errors.put(path + ".expr_id", "duplicate expr_id: " + expr.exprId());
        }
        if (expr.kind() == null) {
            errors.put(path + ".kind", "kind is required");
            return;
        }
        switch (expr.kind()) {
            case "STATIC" -> {
                if (expr.inputRef() == null || expr.inputRef().isBlank()) {
                    errors.put(path + ".input_ref", "input_ref is required");
                }
                validateComparison(expr.fire(), path + ".fire", true, errors);
                if (expr.clear() != null) {
                    validateComparison(expr.clear(), path + ".clear", true, errors);
                }
            }
            case "DURATION" -> {
                if (expr.durationSeconds() == null || expr.durationSeconds() <= 0) {
                    errors.put(path + ".duration_seconds", "duration_seconds must be > 0");
                }
                if ("RESET".equals(expr.unknownBehavior())) {
                    if (expr.unknownGraceSeconds() == null || expr.unknownGraceSeconds() != 0) {
                        errors.put(path + ".unknown_grace_seconds", "RESET requires unknown_grace_seconds = 0");
                    }
                } else if ("PAUSE".equals(expr.unknownBehavior())) {
                    if (expr.unknownGraceSeconds() == null || expr.unknownGraceSeconds() < 0) {
                        errors.put(path + ".unknown_grace_seconds", "PAUSE requires unknown_grace_seconds >= 0");
                    }
                } else {
                    errors.put(path + ".unknown_behavior", "unknown_behavior must be PAUSE or RESET");
                }
                requireChild(expr, path, depth, nodeCount, exprIds, errors);
            }
            case "CONSECUTIVE" -> {
                if (expr.requiredTrueCount() == null || expr.requiredTrueCount() < 1) {
                    errors.put(path + ".required_true_count", "required_true_count must be >= 1");
                }
                if (!"RESET".equals(expr.unknownBehavior()) && !"SKIP".equals(expr.unknownBehavior())) {
                    errors.put(path + ".unknown_behavior", "unknown_behavior must be RESET or SKIP");
                }
                requireChild(expr, path, depth, nodeCount, exprIds, errors);
            }
            case "RATE" -> {
                if (expr.inputRef() == null || expr.inputRef().isBlank()) {
                    errors.put(path + ".input_ref", "input_ref is required");
                }
                if (expr.minimumIntervalSeconds() == null || expr.minimumIntervalSeconds() <= 0) {
                    errors.put(path + ".minimum_interval_seconds", "minimum_interval_seconds must be > 0");
                }
                validateComparison(expr.comparison(), path + ".comparison", false, errors);
            }
            case "MISSING" -> {
                if (expr.inputRef() == null || expr.inputRef().isBlank()) {
                    errors.put(path + ".input_ref", "input_ref is required");
                }
                if (expr.expectedCadenceSeconds() == null || expr.expectedCadenceSeconds() <= 0) {
                    errors.put(path + ".expected_cadence_seconds", "expected_cadence_seconds must be > 0");
                }
                if (expr.freshnessDeadlineSeconds() == null || expr.freshnessDeadlineSeconds() <= 0) {
                    errors.put(path + ".freshness_deadline_seconds", "freshness_deadline_seconds must be > 0");
                }
            }
            case "COMPOSITE" -> {
                if (!"AND".equals(expr.operator()) && !"OR".equals(expr.operator()) && !"NOT".equals(expr.operator())) {
                    errors.put(path + ".operator", "operator must be AND, OR, or NOT");
                } else if ("NOT".equals(expr.operator())) {
                    if (expr.children() == null || expr.children().size() != 1) {
                        errors.put(path + ".children", "NOT requires exactly 1 child");
                    }
                } else if (expr.children() == null || expr.children().size() < 2) {
                    errors.put(path + ".children", expr.operator() + " requires at least 2 children");
                }
                if (expr.children() != null) {
                    for (int i = 0; i < expr.children().size(); i++) {
                        rejectSharedTemporalState(expr.children().get(i), path + ".children[" + i + "]", "COMPOSITE", errors);
                        validateExpr(expr.children().get(i), path + ".children[" + i + "]",
                                depth + 1, nodeCount, exprIds, errors);
                    }
                }
            }
            case "GROUP" -> {
                validateSubjectSelector(expr.memberSelector(), path + ".member_selector", errors);
                if (expr.minQualifiedMembers() == null || expr.minQualifiedMembers() < 1) {
                    errors.put(path + ".min_qualified_members", "min_qualified_members must be >= 1");
                }
                if (expr.evaluationWindowSeconds() == null || expr.evaluationWindowSeconds() <= 0) {
                    errors.put(path + ".evaluation_window_seconds", "evaluation_window_seconds must be > 0");
                }
                if (expr.alignmentToleranceSeconds() == null || expr.alignmentToleranceSeconds() < 0) {
                    errors.put(path + ".alignment_tolerance_seconds", "alignment_tolerance_seconds must be >= 0");
                }
                if ("COUNT".equals(expr.aggregation())) {
                    if (expr.countThreshold() == null || expr.countThreshold() < 1) {
                        errors.put(path + ".count_threshold", "COUNT requires count_threshold >= 1");
                    }
                    if (expr.percentThreshold() != null) {
                        errors.put(path + ".percent_threshold", "percent_threshold must be null for COUNT");
                    }
                } else if ("PERCENT".equals(expr.aggregation())) {
                    if (expr.percentThreshold() == null || expr.percentThreshold() <= 0 || expr.percentThreshold() > 100) {
                        errors.put(path + ".percent_threshold", "PERCENT requires percent_threshold in (0, 100]");
                    }
                    if (expr.countThreshold() != null) {
                        errors.put(path + ".count_threshold", "count_threshold must be null for PERCENT");
                    }
                } else if ("ANY".equals(expr.aggregation()) || "ALL".equals(expr.aggregation())) {
                    if (expr.countThreshold() != null || expr.percentThreshold() != null) {
                        errors.put(path + ".aggregation", "ANY/ALL require null count/percent thresholds");
                    }
                } else {
                    errors.put(path + ".aggregation", "aggregation must be ANY, ALL, COUNT, or PERCENT");
                }
                requireChild(expr, path, depth, nodeCount, exprIds, errors);
            }
            case "DEPENDENCY" -> {
                if (expr.dependencyRelationshipId() == null) {
                    errors.put(path + ".dependency_relationship_id", "dependency_relationship_id is required");
                }
                if (expr.dependencyMaxAgeSeconds() == null || expr.dependencyMaxAgeSeconds() <= 0) {
                    errors.put(path + ".dependency_max_age_seconds", "dependency_max_age_seconds must be > 0");
                }
                boolean semEnabled = expr.dependencySemanticStates() != null && !expr.dependencySemanticStates().isEmpty();
                boolean maintEnabled = Boolean.TRUE.equals(expr.dependencyMaintenanceActive());
                if (!semEnabled && !maintEnabled) {
                    errors.put(path + ".dependency_semantic_states", "at least one dependency criterion must be enabled");
                }
                if ((semEnabled ^ maintEnabled) && "ALL".equals(expr.dependencyCombine())) {
                    errors.put(path + ".dependency_combine", "combine must be ANY when only one criterion is enabled");
                }
                requireChild(expr, path, depth, nodeCount, exprIds, errors);
            }
            case "BUSINESS_TIME" -> {
                if (expr.calendarId() == null || expr.calendarVersionNo() == null || expr.calendarVersionNo() < 1) {
                    errors.put(path + ".calendar_id", "calendar_id and calendar_version_no >= 1 are required");
                }
                if (!"OUTSIDE_WINDOW".equals(expr.gapBehavior())) {
                    errors.put(path + ".gap_behavior", "gap_behavior must be OUTSIDE_WINDOW");
                }
                if (!"EARLIER_OFFSET".equals(expr.foldBehavior()) && !"LATER_OFFSET".equals(expr.foldBehavior())) {
                    errors.put(path + ".fold_behavior", "fold_behavior must be EARLIER_OFFSET or LATER_OFFSET");
                }
                requireChild(expr, path, depth, nodeCount, exprIds, errors);
            }
            case "BASELINE" -> {
                if (expr.inputRef() == null || expr.inputRef().isBlank()) {
                    errors.put(path + ".input_ref", "input_ref is required");
                }
                if (expr.minimumQualifiedSamples() == null || expr.minimumQualifiedSamples() < 1) {
                    errors.put(path + ".minimum_qualified_samples", "minimum_qualified_samples must be >= 1");
                }
                if ("USE_FALLBACK_POLICY".equals(expr.staleBehavior()) && expr.fallbackPolicyId() == null) {
                    errors.put(path + ".fallback_policy_id", "fallback_policy_id required when USE_FALLBACK_POLICY");
                }
            }
            default -> errors.put(path + ".kind", "unsupported threshold kind: " + expr.kind());
        }
    }

    /**
     * POC WP-A2S (LEAD-AUTHORED, NOT_CERTIFIED), fail closed. Evaluation state is persisted as ONE snapshot
     * per (tenant, policy, entity), so a CONSECUTIVE or DURATION node inside a composite or inside another
     * temporal node cannot keep its own counter: it would silently never fire or borrow a sibling's history
     * (observed by ChatGPT tests in PR #405 and by Duet loop E). Until per-node state exists (design item,
     * needs a schema decision), such policies are rejected instead of silently misbehaving.
     */
    private static void rejectSharedTemporalState(
            ThresholdExprV1 node, String path, String parentKind, Map<String, String> errors) {
        String offender = firstTemporalPath(node, path);
        if (offender != null) {
            errors.put(offender, "CONSECUTIVE/DURATION cannot be nested inside " + parentKind
                    + " in this release: evaluation state is kept once per policy and entity (WP-A2S limitation)");
        }
    }

    private static String firstTemporalPath(ThresholdExprV1 node, String path) {
        if (node == null || node.kind() == null) {
            return null;
        }
        if ("CONSECUTIVE".equals(node.kind()) || "DURATION".equals(node.kind())) {
            return path;
        }
        if (node.children() != null) {
            for (int i = 0; i < node.children().size(); i++) {
                String hit = firstTemporalPath(node.children().get(i), path + ".children[" + i + "]");
                if (hit != null) {
                    return hit;
                }
            }
        }
        if (node.child() != null) {
            return firstTemporalPath(node.child(), path + ".child");
        }
        return null;
    }

    /**
     * POC WP-A2S: path of the first CONSECUTIVE/DURATION node nested inside a COMPOSITE or inside another
     * CONSECUTIVE/DURATION node anywhere in the tree, or null when the tree is supported. Used at the
     * operational evaluation boundary so a policy persisted before the admission guard cannot run.
     */
    public static String unsupportedTemporalNestingPath(ThresholdExprV1 root, String rootPath) {
        if (root == null || root.kind() == null) {
            return null;
        }
        if ("COMPOSITE".equals(root.kind()) && root.children() != null) {
            for (int i = 0; i < root.children().size(); i++) {
                String hit = firstTemporalPath(root.children().get(i), rootPath + ".children[" + i + "]");
                if (hit != null) {
                    return hit;
                }
            }
        }
        if (("CONSECUTIVE".equals(root.kind()) || "DURATION".equals(root.kind())) && root.child() != null) {
            String hit = firstTemporalPath(root.child(), rootPath + ".child");
            if (hit != null) {
                return hit;
            }
        }
        if (root.children() != null) {
            for (int i = 0; i < root.children().size(); i++) {
                String hit = unsupportedTemporalNestingPath(root.children().get(i), rootPath + ".children[" + i + "]");
                if (hit != null) {
                    return hit;
                }
            }
        }
        return root.child() == null ? null : unsupportedTemporalNestingPath(root.child(), rootPath + ".child");
    }

    private static void requireChild(
            ThresholdExprV1 expr,
            String path,
            int depth,
            int[] nodeCount,
            Set<String> exprIds,
            Map<String, String> errors
    ) {
        if (expr.child() == null) {
            errors.put(path + ".child", "child expression is required");
        } else {
            if ("DURATION".equals(expr.kind()) || "CONSECUTIVE".equals(expr.kind())) {
                rejectSharedTemporalState(expr.child(), path + ".child", expr.kind(), errors);
            }
            validateExpr(expr.child(), path + ".child", depth + 1, nodeCount, exprIds, errors);
        }
    }

    private static void validateComparison(
            ComparisonV1 cmp,
            String path,
            boolean allowRange,
            Map<String, String> errors
    ) {
        if (cmp == null) {
            errors.put(path, "comparison is required");
            return;
        }
        if (cmp.operator() == null || !VALID_OPERATORS.contains(cmp.operator())) {
            errors.put(path + ".operator", "unsupported comparison operator");
            return;
        }
        boolean isRange = "INSIDE".equals(cmp.operator()) || "OUTSIDE".equals(cmp.operator());
        if (isRange && !allowRange) {
            errors.put(path + ".operator", "range operators are not supported for RATE");
            return;
        }
        if (cmp.threshold() == null || cmp.threshold().isNaN() || cmp.threshold().isInfinite()) {
            errors.put(path + ".threshold", "finite threshold is required");
        }
        if (isRange) {
            if (cmp.thresholdHigh() == null || cmp.lowerInclusive() == null || cmp.upperInclusive() == null) {
                errors.put(path + ".threshold_high", "range operators require threshold_high and inclusive bounds");
            } else if (cmp.threshold() != null && cmp.threshold() >= cmp.thresholdHigh()) {
                errors.put(path + ".threshold_high", "threshold_high must be greater than threshold");
            }
        } else if (cmp.thresholdHigh() != null || cmp.lowerInclusive() != null || cmp.upperInclusive() != null) {
            errors.put(path + ".threshold_high", "non-range operators forbid range bounds");
        }
    }
}
