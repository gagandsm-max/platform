package com.platform.core.domain.provisioningprofile;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Minimal Java 21 look-alike of the real QualifiedWorkloadModelService opt-in seam.
 * PACKAGE-PRIVATE multi-arg constructor ending in boolean engineering.
 * Fixture only — not product code.
 */
public class QualifiedWorkloadModelService {
    private final boolean engineering;

    public QualifiedWorkloadModelService(NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        this(jdbc, json, false);
    }

    QualifiedWorkloadModelService(
            NamedParameterJdbcTemplate jdbc, ObjectMapper json, boolean engineering) {
        this.engineering = engineering;
    }

    public boolean engineering() {
        return engineering;
    }
}
