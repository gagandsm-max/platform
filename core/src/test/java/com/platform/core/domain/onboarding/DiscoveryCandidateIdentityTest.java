package com.platform.core.domain.onboarding;

import com.platform.core.domain.discovery.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DiscoveryCandidateIdentityTest {
    private DiscoveryCandidate candidate(String address,UUID site,Map<String,Object> attributes) {
        Instant now=Instant.now();
        return new DiscoveryCandidate(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),address,"router",null,null,List.of(),
            attributes,DiscoveryConfidence.HIGH,CandidateReviewStatus.PENDING_REVIEW,false,null,site,now,now,now,now);
    }
    @Test void strongerIdentitySurvivesAddressChangeAndSourceKeyAliases() {
        String oldRef=DiscoveryCandidateIdentity.sourceRef(candidate("10.1.1.1",null,Map.of("serial_number","  SN01  ")));
        String newRef=DiscoveryCandidateIdentity.sourceRef(candidate("10.1.1.2",null,Map.of("serialNumber","SN01")));
        assertEquals(oldRef,newRef);assertEquals(64,DiscoveryCandidateIdentity.dedupeKey(oldRef).length());
    }
    @Test void fallbackAddressIdentityIsScopedToSite() {
        assertNotEquals(DiscoveryCandidateIdentity.sourceRef(candidate("10.1.1.1",UUID.randomUUID(),Map.of())),
            DiscoveryCandidateIdentity.sourceRef(candidate("10.1.1.1",UUID.randomUUID(),Map.of())));
    }
    @Test void sysObjectIdOrDisplayNameCannotSubstituteForUniqueDeviceIdentity() {
        String ref=DiscoveryCandidateIdentity.sourceRef(candidate("10.1.1.1",null,Map.of("sysObjectId","1.3.6.1.4.1.9")));
        assertEquals("site:none|address:10.1.1.1",ref);
    }
}
