package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;

/** Immutable SNMP request/walk/byte limits inside {@link SnmpParamsExport}. */
public record SnmpLimitsExport(
        int maxOids,
        int maxWalkEntries,
        long maxBulkRepetitions,
        int maxResults,
        int maxResultBytes
) {
    public SnmpLimitsExport {
        if (maxOids <= 0 || maxWalkEntries <= 0 || maxBulkRepetitions <= 0 || maxResults <= 0 || maxResultBytes <= 0) {
            throw new DomainException("ENG_EXPORT_INVALID", "SNMP limits must all be positive");
        }
        if (maxBulkRepetitions > maxResults) {
            throw new DomainException("ENG_EXPORT_INVALID", "maxBulkRepetitions must be <= maxResults");
        }
    }
}
