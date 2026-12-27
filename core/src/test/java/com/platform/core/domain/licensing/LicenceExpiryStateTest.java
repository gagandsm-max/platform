package com.platform.core.domain.licensing;
import org.junit.jupiter.api.Test;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;
class LicenceExpiryStateTest {
    final Instant expiry=Instant.parse("2026-12-31T00:00:00Z");
    @Test void preExpiryBoundariesAreDistinctFromPostExpiryGrace(){
        assertEquals("VALID",EntitlementAdmissionService.expiryState(expiry.minus(Duration.ofDays(30)).minusNanos(1),expiry));
        assertEquals("EXPIRING_30D",EntitlementAdmissionService.expiryState(expiry.minus(Duration.ofDays(30)),expiry));
        assertEquals("EXPIRING_7D_BANNER",EntitlementAdmissionService.expiryState(expiry.minus(Duration.ofDays(7)),expiry));
        assertEquals("EXPIRED_GRACE_15D",EntitlementAdmissionService.expiryState(expiry,expiry));
    }
    @Test void exactlyFifteenDaysEndsGraceWithoutDeletingHistory(){
        assertEquals("EXPIRED_GRACE_15D",EntitlementAdmissionService.expiryState(expiry.plus(Duration.ofDays(15)).minusNanos(1),expiry));
        assertEquals("POLLING_SUSPENDED",EntitlementAdmissionService.expiryState(expiry.plus(Duration.ofDays(15)),expiry));
    }
    @Test void signedPerpetualGrantHasNoInventedExpiry(){assertEquals("VALID",EntitlementAdmissionService.expiryState(expiry,null));}
}
