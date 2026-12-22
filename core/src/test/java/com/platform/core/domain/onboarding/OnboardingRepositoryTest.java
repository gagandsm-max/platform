package com.platform.core.domain.onboarding;

import com.platform.core.domain.discovery.*;
import com.platform.core.domain.DomainException;
import com.platform.core.persistence.OnboardingRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OnboardingRepositoryTest {
    @Test @SuppressWarnings("unchecked") void permanentExclusionSuppressesRediscoveryAndBindsTenant() {
        var jdbc=mock(NamedParameterJdbcTemplate.class);var repo=new OnboardingRepository(jdbc);
        when(jdbc.query(anyString(),any(SqlParameterSource.class),any(RowMapper.class))).thenReturn(List.of("EXCLUDED"));
        UUID tenant=UUID.randomUUID();Instant now=Instant.now();
        when(jdbc.queryForObject(contains("FOR UPDATE"),any(SqlParameterSource.class),eq(UUID.class))).thenReturn(tenant);
        var candidate=new DiscoveryCandidate(UUID.randomUUID(),tenant,UUID.randomUUID(),"10.0.0.1","router",null,null,List.of(),
            Map.of("serial_number","SN1"),DiscoveryConfidence.HIGH,CandidateReviewStatus.PENDING_REVIEW,false,null,null,now,now,now,now);
        assertTrue(repo.observe(candidate));
        var params=ArgumentCaptor.forClass(SqlParameterSource.class);var sql=ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(),params.capture(),any(RowMapper.class));
        assertEquals(tenant,params.getValue().getValue("tenant"));
        assertEquals(DiscoveryCandidateIdentity.dedupeKey("identity:serial_number:SN1"),params.getValue().getValue("key"));
        assertFalse(sql.getValue().substring(sql.getValue().indexOf("DO UPDATE")).contains("lifecycle_state="));
    }
    @Test void contradictoryNewIdentityAlsoMarksExistingSiblingForReview() {
        var jdbc=mock(NamedParameterJdbcTemplate.class);var repo=new OnboardingRepository(jdbc);
        UUID tenant=UUID.randomUUID();Instant now=Instant.now();
        when(jdbc.queryForObject(contains("FOR UPDATE"),any(SqlParameterSource.class),eq(UUID.class))).thenReturn(tenant);
        repo.observe(new DiscoveryCandidate(UUID.randomUUID(),tenant,UUID.randomUUID(),"10.0.0.1","router",null,null,List.of(),
            Map.of("serial_number","NEW_SERIAL"),DiscoveryConfidence.HIGH,CandidateReviewStatus.PENDING_REVIEW,false,null,null,now,now,now,now));
        verify(jdbc).update(contains("identity_conflict_state='REVIEW_REQUIRED'"),any(SqlParameterSource.class));
    }
    @Test void lostRevisionUpdateCannotBecomeSuccessfulDecision() {
        var jdbc=mock(NamedParameterJdbcTemplate.class);var repo=new OnboardingRepository(jdbc);Instant now=Instant.now();
        var candidate=new OnboardingCandidate(UUID.randomUUID(),UUID.randomUUID(),"NETWORK_DISCOVERY","source","key",UUID.randomUUID(),
            "10.0.0.1",null,"PENDING_APPROVAL","NONE","router",null,null,1,now,now);
        DomainException error=assertThrows(DomainException.class,()->repo.updateDecision(candidate,"EXCLUDED",null,null));
        assertEquals("STALE_VERSION",error.getCode());
    }
}
