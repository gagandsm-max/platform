package com.platform.core.domain.onboarding;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;
class OnboardingBackfillContractTest {
    @Test void backfillPreservesAnyConflictingSourceObservation() throws Exception {
        String sql;
        try (var input=OnboardingBackfillContractTest.class.getResourceAsStream("/db/migrations/V024__governed_discovery_onboarding.sql")) {
            assertNotNull(input,"Maintained migration must be present on the test classpath");
            sql=new String(input.readAllBytes(),StandardCharsets.UTF_8);
        }
        assertTrue(sql.contains("bool_or(conflict_detected) OVER"),"Collapsed observations must retain any recorded identity conflict");
        assertTrue(sql.contains("WHEN any_identity_conflict THEN 'REVIEW_REQUIRED'"));
    }
}
