package com.platform.core.domain.onboarding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.dto.OnboardingDtos.*;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.credential.CredentialProfileService;
import com.platform.core.security.authorization.*;
import com.platform.core.security.http.PlatformAuthenticationToken;
import com.platform.core.security.identity.*;
import com.platform.core.support.PostgresTestSupport;
import com.platform.core.domain.onboarding.AsyncBulkOnboardingService.*;
import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** PostgreSQL + real Spring REQUIRED child proxy + NESTED savepoint obligations. NOT fixture certification. */
@Tag("postgres")
class AsyncBulkOnboardingIntegrationTest {
    static PostgresTestSupport pg;UUID tenant,subject;PrincipalContext actor;DataSourceTransactionManager manager;
    AsyncBulkOnboardingService service;PermissionGrantDirectory directory;RequiredChild child;AtomicBoolean authorized;
    @BeforeAll static void start()throws Exception{
        pg=new PostgresTestSupport();pg.start();pg.migrate();
        // Root integration adds V039 to the catalogue; standalone lane can also exercise it before integration.
        Boolean present=pg.jdbc().queryForObject("SELECT to_regclass('platform.async_operation') IS NOT NULL",Boolean.class);
        if(!Boolean.TRUE.equals(present))new ResourceDatabasePopulator(new ClassPathResource("db/migrations/V039__async_onboarding_operations.sql")).execute(pg.dataSource());
        pg.jdbc().execute("CREATE TABLE platform.async_child_fixture(tenant_id UUID NOT NULL,candidate_id UUID NOT NULL,PRIMARY KEY(tenant_id,candidate_id))");
    }
    @AfterAll static void stop(){if(pg!=null)pg.stop();}
    @BeforeEach void setup(){
        tenant=UUID.randomUUID();subject=UUID.randomUUID();pg.jdbc().update("INSERT INTO platform.tenant VALUES(?,'Async fixture','SINGLE','ACTIVE','UTC',now(),now())",tenant);
        manager=new DataSourceTransactionManager(pg.dataSource());
        actor=new PrincipalContext(subject.toString(),AuthenticationState.AUTHENTICATED,Set.of(tenant),Set.of(new PermissionGrant(tenant,PlatformPermissions.ONBOARDING_REVIEW,ResourceScope.tenantWide(ResourceType.TENANT))));
        authorized=new AtomicBoolean(true);directory=mock(PermissionGrantDirectory.class);
        when(directory.load(any())).thenAnswer(call->authorized.get()?new PermissionGrantDirectory.PrincipalAuthorization(actor.tenantScopes(),actor.permissionGrants()):new PermissionGrantDirectory.PrincipalAuthorization(Set.of(),Set.of()));
        child=new RequiredChild();
        OnboardingService childProxy=proxy(child);
        BulkOnboardingService bulk=proxy(new BulkOnboardingService(pg.namedJdbc(),new ObjectMapper(),childProxy,mock(ProvisioningPreflightService.class),mock(CredentialProfileService.class),manager));
        service=new AsyncBulkOnboardingService(pg.namedJdbc(),new ObjectMapper(),bulk,directory,manager,true);
    }
    @AfterEach void retireUnfinishedFixtureJobs(){pg.jdbc().update("UPDATE platform.async_operation SET state='FAILED' WHERE tenant_id=? AND state IN('QUEUED','RUNNING')",tenant);}
    @SuppressWarnings("unchecked") <T>T proxy(T target){
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("transactionManager",manager);
        var advice=new TransactionInterceptor(manager,new AnnotationTransactionAttributeSource());advice.setBeanFactory(beans);
        ProxyFactory factory=new ProxyFactory(target);factory.setProxyTargetClass(true);factory.addAdvice(advice);return (T)factory.getProxy();
    }
    PlatformAuthenticationToken token(Instant expiry){Instant now=Instant.now();var evidence=new AuthenticatedExternalIdentity(IdentityProviderType.LOCAL,new ProviderInstanceId("local"),new ExternalSubject("reviewer"),now.minusSeconds(1),AuthenticationAssurance.withoutVerifiedMfa(),expiry);return new PlatformAuthenticationToken(ResolvedAuthenticatedIdentity.current(new PlatformSubject(subject),evidence,now),actor);}
    Request request(int count){var items=new ArrayList<Candidate>();for(int i=0;i<count;i++)items.add(new Candidate(UUID.randomUUID(),1));return new Request(items,"REJECT","Explicit async review",null);}
    Status submit(Request input,String key){return service.submit(tenant,input,key,token(Instant.now().plusSeconds(600)));}
    Status get(Status original){return service.get(tenant,original.operationId(),actor);}
    int effects(){return pg.jdbc().queryForObject("SELECT count(*) FROM platform.async_child_fixture WHERE tenant_id=?",Integer.class,tenant);}
    public static class RequiredChild extends OnboardingService {
        Runnable action=()->{};final AtomicInteger calls=new AtomicInteger();
        public RequiredChild(){super(null,null,null);}
        @Override @Transactional("transactionManager") public DecisionResult decide(UUID tenant,UUID id,DecideRequest input,String key,String actor){
            calls.incrementAndGet();pg.jdbc().update("INSERT INTO platform.async_child_fixture VALUES(?,?)",tenant,id);action.run();
            return new DecisionResult(UUID.randomUUID(),id,input.decision(),2,"REJECTED",null,"NOT_REQUESTED");
        }
    }
    @Test void durableAdmissionReplayAndOneItemTick(){var input=request(2);var queued=submit(input,"same");assertEquals("QUEUED",queued.state());assertEquals(0,effects());assertEquals(queued,submit(input,"same"));service.tick();assertEquals("RUNNING",get(queued).state());assertEquals(1,effects());service.tick();assertEquals("SUCCEEDED",get(queued).state());assertEquals(2,effects());service.tick();assertEquals(2,child.calls.get());}
    @Test void requiredChildRollbackOnlyIsResetByNestedRollbackBeforeFailureAccounting(){var queued=submit(request(1),"fail");child.action=()->{throw new DomainException("STALE_VERSION","not leaked");};service.tick();var failed=get(queued);assertEquals("FAILED",failed.state());assertEquals("CONFLICT",failed.items().getFirst().result());assertEquals(0,effects());assertEquals(1,failed.failed());service.tick();assertEquals(1,child.calls.get());assertFalse(failed.toString().contains("not leaked"));}
    @Test void abortedPostgresStatementRollsBackBeforeDurableFailureReceipt(){
        var queued=submit(request(1),"sql-fail");
        child.action=()->pg.jdbc().update("INSERT INTO platform.async_child_fixture SELECT tenant_id,candidate_id FROM platform.async_child_fixture WHERE tenant_id=?",tenant);
        service.tick();assertEquals("FAILED",get(queued).state());assertEquals(1,get(queued).failed());assertEquals(0,effects());service.tick();assertEquals(1,child.calls.get());
    }
    @Test void rolledBackAttemptCanResumeFromDurableReceiptWithoutDuplicateEffect(){
        var queued=submit(request(1),"transaction-crash");
        child.action=()->TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){@Override public void beforeCommit(boolean readOnly){throw new IllegalStateException("simulated transaction abort");}});
        assertThrows(IllegalStateException.class,service::tick);assertEquals(0,effects());assertEquals("QUEUED",get(queued).state());
        child.action=()->{};service.tick();assertEquals("SUCCEEDED",get(queued).state());assertEquals(1,effects());service.tick();assertEquals(2,child.calls.get());
    }
    @Test void cancellationFlagWaitsForExecutorAndPreservesCommittedItemsEvenAfterRevocation(){var queued=submit(request(2),"cancel");service.tick();var running=get(queued);var flagged=service.cancel(tenant,queued.operationId(),running.revision(),"cancel-key",new Cancel("Stop remaining"),actor);assertEquals("RUNNING",flagged.state());assertTrue(flagged.cancelRequested());assertEquals(flagged,service.cancel(tenant,queued.operationId(),running.revision(),"cancel-key",new Cancel("Stop remaining"),actor));authorized.set(false);service.tick();var stopped=get(queued);assertEquals("CANCELLED",stopped.state());assertEquals(1,effects());assertEquals("CANCELLED_NOT_STARTED",stopped.items().getLast().result());}
    @Test void revokedOrUnavailableDirectoryStopsWithoutChildAction(){var queued=submit(request(1),"revoke");authorized.set(false);service.tick();assertEquals("FAILED",get(queued).state());assertEquals(0,effects());assertEquals(0,child.calls.get());}
    @Test void failedDirectoryStopsWithoutChildAction(){var queued=submit(request(1),"directory-fail");when(directory.load(any())).thenThrow(new IllegalStateException("private-detail"));service.tick();assertEquals("SCOPE_NOT_AUTHORIZED",get(queued).errorCode());assertEquals(0,effects());}
    @Test void expiredDatabaseAuthorityStopsBeforeItem(){var queued=submit(request(1),"expiry");pg.jdbc().update("UPDATE platform.async_operation SET expires_at=clock_timestamp() WHERE tenant_id=? AND operation_id=?",tenant,queued.operationId());service.tick();assertEquals("TIMED_OUT",get(queued).state());assertEquals(0,effects());}
    @Test void revocationAfterChildWriteRollsBackSavepointAndStops(){var queued=submit(request(1),"late-revoke");child.action=()->authorized.set(false);service.tick();assertEquals("FAILED",get(queued).state());assertEquals(0,effects());assertEquals("CANCELLED_NOT_STARTED",get(queued).items().getFirst().result());}
    @Test void beforeCommitReauthorizationPreventsLateChildCommit(){var queued=submit(request(1),"commit-revoke");child.action=()->TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){@Override public void beforeCommit(boolean readOnly){authorized.set(false);}});assertThrows(DomainException.class,service::tick);assertEquals(0,effects());assertEquals("QUEUED",get(queued).state());service.tick();assertEquals("FAILED",get(queued).state());assertEquals(1,child.calls.get());}
    @Test void heldAsyncRowCannotBeClaimedBySecondExecutor()throws Exception{
        var queued=submit(request(1),"lock");var locked=new CountDownLatch(1);var release=new CountDownLatch(1);var executor=Executors.newSingleThreadExecutor();
        try{var future=executor.submit(()->new TransactionTemplate(manager).executeWithoutResult(tx->{pg.jdbc().queryForObject("SELECT version FROM platform.async_operation WHERE tenant_id=? AND operation_id=? FOR UPDATE",Long.class,tenant,queued.operationId());locked.countDown();try{if(!release.await(5,TimeUnit.SECONDS))throw new AssertionError("release timeout");}catch(InterruptedException ex){Thread.currentThread().interrupt();throw new IllegalStateException(ex);}}));assertTrue(locked.await(5,TimeUnit.SECONDS));assertEquals("QUEUED",get(queued).state());service.tick();assertEquals(0,child.calls.get());release.countDown();future.get(5,TimeUnit.SECONDS);service.tick();assertEquals("SUCCEEDED",get(queued).state());}finally{release.countDown();executor.shutdownNow();}
    }
    @Test void tenantScopeAndIdempotencyMismatchCannotReadOrReplaceJob(){var queued=submit(request(1),"key");assertThrows(DomainException.class,()->submit(request(1),"key"));UUID other=UUID.randomUUID();assertThrows(DomainException.class,()->service.get(other,queued.operationId(),actor));assertEquals(0,effects());}
    @Test void disabledExecutorAndUnboundedAuthenticationCannotAdmit(){var disabled=new AsyncBulkOnboardingService(pg.namedJdbc(),new ObjectMapper(),mock(BulkOnboardingService.class),directory,manager,false);assertEquals("ASYNC_EXECUTOR_UNAVAILABLE",assertThrows(DomainException.class,()->disabled.submit(tenant,request(1),"disabled",token(Instant.now().plusSeconds(60)))).getCode());assertEquals("AUTHENTICATION_EXPIRY_REQUIRED",assertThrows(DomainException.class,()->service.submit(tenant,request(1),"unbounded",token(null))).getCode());}
    @Test void oneItemTicksRotateReadyBatchesInsteadOfDrainingOneBatchFirst(){
        var first=submit(request(2),"batch-a");var second=submit(request(1),"batch-b");
        service.tick();assertEquals("RUNNING",get(first).state());assertEquals("QUEUED",get(second).state());
        service.tick();assertEquals("SUCCEEDED",get(second).state());assertEquals("RUNNING",get(first).state());assertEquals(2,effects());
        service.tick();assertEquals("SUCCEEDED",get(first).state());assertEquals(3,effects());
    }

    @Test void acceptedOperationPreservesExistingNonUuidCoreCorrelation(){
        org.slf4j.MDC.put(com.platform.core.logging.CorrelationIdFilter.MDC_CORRELATION_ID_KEY,"review-batch:customer-42");
        try{var queued=submit(request(1),"correlation");assertEquals("review-batch:customer-42",queued.correlationId());assertEquals(queued.correlationId(),get(queued).correlationId());}
        finally{org.slf4j.MDC.remove(com.platform.core.logging.CorrelationIdFilter.MDC_CORRELATION_ID_KEY);}
    }

}
