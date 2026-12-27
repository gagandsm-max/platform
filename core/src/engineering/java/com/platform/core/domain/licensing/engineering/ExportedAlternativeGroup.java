package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import java.util.List;

/** Immutable alternative group membership exported inside {@link ApprovedPlanSetExport}. */
public record ExportedAlternativeGroup(
        String groupId,
        List<String> bindingIds
) {
    public ExportedAlternativeGroup {
        if (groupId == null || groupId.isBlank() || "NONE".equals(groupId)) {
            throw new DomainException("ENG_EXPORT_INVALID", "groupId invalid");
        }
        if (bindingIds == null || bindingIds.isEmpty()) {
            throw new DomainException("ENG_EXPORT_INVALID", "bindingIds must be non-empty");
        }
        String prev = null;
        for (String id : bindingIds) {
            if (id == null || id.isBlank()) {
                throw new DomainException("ENG_EXPORT_INVALID", "bindingId cannot be blank");
            }
            if (prev != null && id.compareTo(prev) <= 0) {
                throw new DomainException("ENG_EXPORT_INVALID", "bindingIds must be sorted unique");
            }
            prev = id;
        }
        bindingIds = List.copyOf(bindingIds);
    }
}
