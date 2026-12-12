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
    /** Explicit incomplete authority is persisted as actionable preflight blockers.
     * This is not a reservation and contains no reusable credential material. */
    final class Blocked extends RuntimeException {
        private final List<Requirement> requirements;
        private final List<String> blockerCodes;
        public Blocked(List<Requirement> requirements) {
            super("Authoritative provisioning prerequisites are unavailable");
            this.requirements=List.copyOf(requirements);
            this.blockerCodes=this.requirements.stream().map(r->"PREFLIGHT_"+r.name()+"_UNVERIFIED").toList();
            if(this.requirements.isEmpty() || new HashSet<>(this.requirements).size()!=this.requirements.size())
                throw new IllegalArgumentException("Distinct unmet prerequisites are required");
        }
        public Blocked(Requirement requirement,String code) {
            super("Authoritative provisioning prerequisite was not satisfied");
            if(code==null||!code.matches("[A-Z][A-Z0-9_]{0,100}"))throw new IllegalArgumentException("Stable blocker code required");
            this.requirements=List.of(requirement);this.blockerCodes=List.of("PREFLIGHT_"+requirement.name()+"_"+code);
        }
        public List<String> blockerCodes(){return blockerCodes;}
        public List<Requirement> requirements(){return requirements;}
    }
    /** Inspect and lock authoritative prerequisites without mutating monitoring desired state.
     * Must not grant an ACTIVE state based solely on connectivity or discovery success. */
    default void beforeTenantLock() {}
    Reservation inspect(OnboardingCandidate candidate,Selection selection);
    /** Called only after complete evidence verification, within the same caller transaction.
     * Install/reserve via the canonical recurring assignment service in the SAME transaction/connection; failures roll back. No REQUIRES_NEW, autocommit or outbound ACTIVE publication before commit. */
    void install(OnboardingCandidate candidate,Selection selection,Reservation reservation);
}
