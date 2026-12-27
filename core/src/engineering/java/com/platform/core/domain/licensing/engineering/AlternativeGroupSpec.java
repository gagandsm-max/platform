package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import java.util.List;
import java.util.Set;

/** Immutable persisted alternative group specification inside an engineering context revision. */
public record AlternativeGroupSpec(
        String groupKind,
        String groupId,
        List<String> bindingIds
) {
    private static final Set<String> KINDS = Set.of("EXCLUSIVE", "COEXISTING");

    public AlternativeGroupSpec {
        if (groupKind == null || !KINDS.contains(groupKind)) {
            throw new DomainException("ENG_CONTEXT_INVALID", "groupKind must be EXCLUSIVE or COEXISTING");
        }
        if (groupId == null || groupId.isBlank() || "NONE".equals(groupId) || groupId.length() > 128) {
            throw new DomainException("ENG_CONTEXT_INVALID", "groupId invalid");
        }
        if (bindingIds == null || bindingIds.isEmpty()) {
            throw new DomainException("ENG_CONTEXT_INVALID", "bindingIds must be non-empty");
        }
        bindingIds = List.copyOf(bindingIds);
    }
}
