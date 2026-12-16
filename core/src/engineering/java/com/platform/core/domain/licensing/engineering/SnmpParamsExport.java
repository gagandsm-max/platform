package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Immutable SNMP execution parameters exported from verified profile + C4 + primary endpoint. */
public record SnmpParamsExport(
        String target,
        int port,
        String version,
        String operation,
        List<String> oids,
        long timeoutMs,
        SnmpLimitsExport limits
) {
    private static final Set<String> VERSIONS = Set.of("1", "2c", "3");
    private static final Set<String> OPERATIONS = Set.of("GET", "GETNEXT", "GETBULK", "WALK", "BULKWALK");

    public SnmpParamsExport {
        if (target == null || target.isBlank()) {
            throw new DomainException("ENG_EXPORT_INVALID", "snmp.target required");
        }
        if (port < 1 || port > 65535) {
            throw new DomainException("ENG_EXPORT_INVALID", "snmp.port must be 1..65535");
        }
        if (version == null || !VERSIONS.contains(version)) {
            throw new DomainException("ENG_EXPORT_INVALID", "snmp.version invalid");
        }
        if (operation == null || !OPERATIONS.contains(operation)) {
            throw new DomainException("ENG_EXPORT_INVALID", "snmp.operation invalid");
        }
        if (oids == null || oids.isEmpty() || oids.size() > 128) {
            throw new DomainException("ENG_EXPORT_INVALID", "snmp.oids must contain 1..128 canonical OIDs");
        }
        for (String oid : oids) {
            if (oid == null || !oid.matches("^\\.[0-9]+(\\.[0-9]+)*$")) {
                throw new DomainException("ENG_EXPORT_INVALID", "Invalid canonical OID: " + oid);
            }
        }
        if (("WALK".equals(operation) || "BULKWALK".equals(operation)) && oids.size() != 1) {
            throw new DomainException("ENG_EXPORT_INVALID", operation + " requires exactly 1 OID root");
        }
        if (timeoutMs <= 0 || timeoutMs > 60_000L) {
            throw new DomainException("ENG_EXPORT_INVALID", "snmp.timeout_ms must be 1..60000");
        }
        Objects.requireNonNull(limits, "snmp.limits required");
        if (oids.size() > limits.maxOids()) {
            throw new DomainException("ENG_EXPORT_INVALID", "len(snmp.oids) must be <= limits.max_oids");
        }
        oids = List.copyOf(oids);
    }
}
