package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;

/** Immutable ICMP execution parameters exported from verified profile + C4 + primary endpoint. */
public record IcmpParamsExport(
        String target,
        int ipVersion,
        int samples,
        long timeoutMs
) {
    public IcmpParamsExport {
        if (target == null || target.isBlank()) {
            throw new DomainException("ENG_EXPORT_INVALID", "icmp.target required");
        }
        if (ipVersion != 4 && ipVersion != 6) {
            throw new DomainException("ENG_EXPORT_INVALID", "icmp.ip_version must be 4 or 6");
        }
        if (samples < 1 || samples > 20) {
            throw new DomainException("ENG_EXPORT_INVALID", "icmp.samples must be 1..20");
        }
        if (timeoutMs <= 0 || timeoutMs > 60_000L) {
            throw new DomainException("ENG_EXPORT_INVALID", "icmp.timeout_ms must be 1..60000");
        }
    }
}
