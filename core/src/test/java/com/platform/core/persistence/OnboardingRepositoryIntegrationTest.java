package com.platform.core.persistence;

import com.platform.core.api.dto.OnboardingDtos.DecisionResult;
import com.platform.core.domain.discovery.*;
import com.platform.core.domain.onboarding.OnboardingCandidate;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataIntegrityViolationException;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Requires separately admitted PostgreSQL harness; never part of source-only qualification. */
@Tag("runtime")
@Tag("postgres")
class OnboardingRepositoryIntegrationTest {
    private static PostgresTestSupport postgres;
    private OnboardingRepository repository;
    private UUID tenant;
    @BeforeAll static void start() throws Exception {postgres=new PostgresTestSupport();postgres.start();postgres.migrate();}
    @AfterAll static void stop() {if(postgres!=null) postgres.stop();}
    @BeforeEach void setup() {
        tenant=UUID.randomUUID();repository=new OnboardingRepository(postgres.namedJdbc());
        postgres.jdbc().update("INSERT INTO platform.tenant VALUES (?,'Onboarding fixture','SINGLE','ACTIVE','UTC',now(),now())",tenant);
    }
    private DiscoveryCandidate observation(String address,String serial) {
        Instant now=Instant.now();
        return new DiscoveryCandidate(UUID.randomUUID(),tenant,UUID.randomUUID(),address,"router",null,null,List.of(DiscoveryMethod.SNMP),
            Map.of("serial_number",serial),DiscoveryConfidence.HIGH,CandidateReviewStatus.PENDING_REVIEW,false,null,null,now,now,now,now);
    }
    private OnboardingCandidate onlyCandidate() {return repository.list(tenant,null,1,50).items().getFirst();}
    @Test void exclusionAndAuditPersistAcrossNewDiscoveryRequest() {
        assertFalse(repository.observe(observation("10.0.0.1","SERIAL1")));var initial=onlyCandidate();
        postgres.tx().executeWithoutResult(status->{
            repository.updateDecision(initial,"EXCLUDED",null,null);
            repository.appendDecision(initial,new DecisionResult(UUID.randomUUID(),initial.candidateId(),"EXCLUDE",2,"EXCLUDED",null,"NOT_REQUESTED"),
                "reviewer","Explicit permanent exclusion","exclude-key","hash");
        });
        assertTrue(repository.observe(observation("10.0.0.2","SERIAL1")));
        assertEquals(1,repository.list(tenant,null,1,50).total());assertEquals("EXCLUDED",onlyCandidate().lifecycleState());
        assertEquals(1,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.onboarding_decision WHERE tenant_id=?",Integer.class,tenant));
        assertEquals("EXCLUDED",repository.findDecision(tenant,"exclude-key").orElseThrow().result().lifecycleState());
    }
    @Test void contradictoryDurableIdentityAtSameAddressRequiresReview() {
        repository.observe(observation("10.0.0.1","SERIAL1"));repository.observe(observation("10.0.0.1","SERIAL2"));
        assertEquals(2,repository.list(tenant,null,1,50).total());
        assertTrue(repository.list(tenant,null,1,50).items().stream().allMatch(c->c.identityConflictState().equals("REVIEW_REQUIRED")));
    }
    @Test void tenantIsolationAndCrossTenantEntityReferenceAreEnforced() {
        repository.observe(observation("10.0.0.1","SERIAL1"));var initial=onlyCandidate();
        assertTrue(repository.find(UUID.randomUUID(),initial.candidateId(),false).isEmpty());
        assertThrows(DataIntegrityViolationException.class,()->postgres.tx().executeWithoutResult(status->
            repository.updateDecision(initial,"PROVISIONING",UUID.randomUUID(),null)));
        assertEquals("PENDING_APPROVAL",onlyCandidate().lifecycleState());
    }
    @Test void concurrentContradictorySourcesAreSerializedByExistingTenantRow() throws Exception {
        var start=new java.util.concurrent.CyclicBarrier(2);
        var executor=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first=executor.submit(()->{start.await();postgres.tx().executeWithoutResult(status->repository.observe(observation("10.0.0.1","SERIAL1")));return true;});
            var second=executor.submit(()->{start.await();postgres.tx().executeWithoutResult(status->repository.observe(observation("10.0.0.1","SERIAL2")));return true;});
            assertTrue(first.get(20,java.util.concurrent.TimeUnit.SECONDS));assertTrue(second.get(20,java.util.concurrent.TimeUnit.SECONDS));
            var candidates=repository.list(tenant,null,1,50).items();assertEquals(2,candidates.size());
            assertTrue(candidates.stream().allMatch(c->c.identityConflictState().equals("REVIEW_REQUIRED")));
        } finally {executor.shutdownNow();}
    }
    @Test void transactionRollbackDoesNotLeaveUnauditedDecision() {
        repository.observe(observation("10.0.0.1","SERIAL1"));var initial=onlyCandidate();
        postgres.tx().executeWithoutResult(status->{repository.updateDecision(initial,"EXCLUDED",null,null);status.setRollbackOnly();});
        assertEquals("PENDING_APPROVAL",onlyCandidate().lifecycleState());assertTrue(repository.findDecision(tenant,"missing").isEmpty());
    }
}
