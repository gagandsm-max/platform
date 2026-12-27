package com.platform.core.persistence;

import com.platform.core.domain.discovery.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.jdbc.core.namedparam.*;
import java.time.Instant;
import java.util.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DiscoveryOnboardingBridgeTest {
    @Test void legacyUpsertReturnsActualPersistedIdentityBeforeNewObservation() {
        var jdbc=mock(NamedParameterJdbcTemplate.class);var repository=new DiscoveryRepository(jdbc);
        UUID tenant=UUID.randomUUID(),persisted=UUID.randomUUID();Instant now=Instant.now();
        when(jdbc.queryForObject(contains("FOR UPDATE"),any(SqlParameterSource.class),eq(UUID.class))).thenReturn(tenant);
        when(jdbc.queryForObject(contains("RETURNING candidate_id"),any(SqlParameterSource.class),eq(UUID.class))).thenReturn(persisted);
        repository.upsertCandidate(new DiscoveryCandidate(UUID.randomUUID(),tenant,UUID.randomUUID(),"10.0.0.1","router",null,null,
            List.of(),Map.of(),DiscoveryConfidence.HIGH,CandidateReviewStatus.PENDING_REVIEW,false,null,null,now,now,now,now));
        verify(jdbc).queryForObject(contains("RETURNING candidate_id"),any(SqlParameterSource.class),eq(UUID.class));
        var params=ArgumentCaptor.forClass(SqlParameterSource.class);
        verify(jdbc).query(contains("INSERT INTO platform.onboarding_candidate"),params.capture(),any(RowMapper.class));
        assertEquals(persisted,params.getValue().getValue("discovery"));
    }
    @Test void excludedIdentityNeverCreatesLegacyCandidate() {
        var jdbc=mock(NamedParameterJdbcTemplate.class);var repository=new DiscoveryRepository(jdbc);
        UUID tenant=UUID.randomUUID();Instant now=Instant.now();
        when(jdbc.queryForObject(contains("FOR UPDATE"),any(SqlParameterSource.class),eq(UUID.class))).thenReturn(tenant);
        when(jdbc.queryForObject(contains("SELECT EXISTS"),any(SqlParameterSource.class),eq(Boolean.class))).thenReturn(true);
        repository.upsertCandidate(new DiscoveryCandidate(UUID.randomUUID(),tenant,UUID.randomUUID(),"10.0.0.1","router",null,null,
            List.of(),Map.of(),DiscoveryConfidence.HIGH,CandidateReviewStatus.PENDING_REVIEW,false,null,null,now,now,now,now));
        verify(jdbc,never()).queryForObject(contains("INSERT INTO platform.discovery_candidate"),any(SqlParameterSource.class),eq(UUID.class));
    }
    @Test void sourceIdentityMutationUsesExistingTenantRowLock() {
        var jdbc=mock(NamedParameterJdbcTemplate.class);var repository=new OnboardingRepository(jdbc);
        UUID tenant=UUID.randomUUID();Instant now=Instant.now();
        when(jdbc.queryForObject(contains("FOR UPDATE"),any(SqlParameterSource.class),eq(UUID.class))).thenReturn(tenant);
        repository.observe(new DiscoveryCandidate(UUID.randomUUID(),tenant,UUID.randomUUID(),"10.0.0.1","router",null,null,List.of(),
            Map.of(),DiscoveryConfidence.HIGH,CandidateReviewStatus.PENDING_REVIEW,false,null,null,now,now,now,now));
        verify(jdbc).queryForObject(contains("SELECT tenant_id FROM platform.tenant"),any(SqlParameterSource.class),eq(UUID.class));
    }
}
