package com.platform.core.api.dto;

import com.platform.core.domain.alert.AlertPolicyDefinitionV1;

import java.util.List;
import java.util.Map;

public final class AlertPolicyDtos {

    private AlertPolicyDtos() {
    }

    public record AlertPolicyCreateRequest(
            String name,
            Map<String, Object> scope,
            AlertPolicyDefinitionV1 definition
    ) {
    }

    public record AlertPolicyVersionCreateRequest(
            long expectedVersion,
            AlertPolicyDefinitionV1 definition
    ) {
    }

    public record AlertPolicyLifecycleRequest(
            int versionNo,
            String toState,
            String evidenceRef,
            long expectedVersion
    ) {
    }

    public record AlertPolicyEvaluationRequest(
            String evaluatedAt
    ) {
    }

    public record AlertPolicySummaryDto(
            String policyId,
            String tenantId,
            String name,
            String evidenceClass,
            Map<String, Object> scope,
            String lifecycleState,
            Integer currentVersionNo,
            long version,
            String createdAt,
            String updatedAt
    ) {
    }

    public record AlertPolicyVersionDto(
            String policyId,
            int versionNo,
            AlertPolicyDefinitionV1 definition,
            String evidenceContractRef,
            String stateAtCreation,
            String backtestRef,
            String shadowRef,
            String activatedAt,
            String activatedBy,
            String createdAt
    ) {
    }

    public record ValidationResultDto(
            boolean ok,
            String policyId,
            int versionNo
    ) {
    }

    public record PolicyEvaluationResponseDto(
            String policyId,
            int versionNo,
            int evaluatedEntities,
            int alertsCreated,
            int alertsUpdated,
            int alertsResolved,
            List<String> alertIds
    ) {
    }

    public record TenantEvaluationResponseDto(
            String tenantId,
            int policiesEvaluated,
            int alertsCreated,
            int alertsUpdated,
            int alertsResolved,
            List<PolicyEvaluationResponseDto> policies
    ) {
    }
}
