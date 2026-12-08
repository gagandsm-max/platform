package com.platform.core.domain.onboarding;

import java.time.Instant;
import java.util.*;

/** Core-only seam for existing authoritative entitlement/profile/capacity providers.
 * Implementations must hold their authority/reservation locks through the caller transaction.
 * No HTTP request or Sensor assertion implements this authority. */
public interface ProvisioningAuthority {
    record Selection(UUID profileId,long profileVersion,String sensorId,String credentialProfileRef) {}
    enum Requirement { ENTITLEMENT, MONITORING_PROFILE, CORE_STORAGE, SENSOR_STORAGE, SENSOR_CAPACITY, CREDENTIAL, SENSOR_ASSIGNMENT, DEVICE_PREFLIGHT }
    record Evidence(UUID tenantId,UUID entityId,Requirement requirement,String reference,Instant validUntil) {}
    record Reservation(UUID tenantId,UUID entityId,String sensorId,long generation,List<Evidence> evidence) {
        public Reservation {evidence=List.copyOf(evidence);}
    }
    /** Inspect and lock authoritative prerequisites without mutating monitoring desired state.
     * Must not grant an ACTIVE state based solely on connectivity or discovery success. */
    Reservation inspect(OnboardingCandidate candidate,Selection selection);
    /** Called only after complete evidence verification, within the same caller transaction.
     * Install/reserve via the canonical recurring assignment service in the SAME transaction/connection; failures roll back. No REQUIRES_NEW, autocommit or outbound ACTIVE publication before commit. */
    void install(OnboardingCandidate candidate,Selection selection,Reservation reservation);
}
