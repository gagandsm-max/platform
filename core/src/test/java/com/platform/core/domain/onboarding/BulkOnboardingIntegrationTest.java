package com.platform.core.domain.onboarding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.dto.OnboardingDtos.*;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.credential.CredentialProfileService;
import com.platform.core.security.authorization.*;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Actual coordinator PostgreSQL transactions; child authority boundaries are explicitly mocked. */
@Tag("postgres")
class BulkOnboardingIntegrationTest {
    static PostgresTestSupport pg;UUID tenant;OnboardingService onboarding;ProvisioningPreflightService provisioning;BulkOnboardingService service;
    @BeforeAll static void start()throws Exception{pg=new PostgresTestSupport();pg.start();pg.migrate();pg.jdbc().execute("CREATE TABLE platform.bulk_onboarding_fixture_effect(tenant_id UUID NOT NULL,candidate_id UUID NOT NULL,PRIMARY KEY(tenant_id,candidate_id))");}
    @AfterAll static void stop(){if(pg!=null)pg.stop();}
    @BeforeEach void setup(){
        tenant=UUID.randomUUID();pg.jdbc().update("INSERT INTO platform.tenant VALUES(?,'Bulk fixture','SINGLE','ACTIVE','UTC',now(),now())",tenant);
        onboarding=mock(OnboardingService.class);provisioning=mock(ProvisioningPreflightService.class);
        service=new BulkOnboardingService(pg.namedJdbc(),new ObjectMapper(),onboarding,provisioning,mock(CredentialProfileService.class),new DataSourceTransactionManager(pg.dataSource()));
        when(onboarding.decide(eq(tenant),any(),any(),anyString(),anyString())).thenAnswer(call->{UUID candidate=call.getArgument(1);DecideRequest input=call.getArgument(2);pg.jdbc().update("INSERT INTO platform.bulk_onboarding_fixture_effect VALUES(?,?)",tenant,candidate);return new DecisionResult(UUID.randomUUID(),candidate,input.decision(),input.expectedRevision()+1,"PROVISIONING",UUID.randomUUID(),"PENDING_PREFLIGHT");});
    }
    PrincipalContext actor(UUID scope){return new PrincipalContext("bulk-reviewer",AuthenticationState.AUTHENTICATED,Set.of(scope),List.of(new PermissionGrant(scope,PlatformPermissions.ONBOARDING_REVIEW,ResourceScope.tenantWide(ResourceType.TENANT)),new PermissionGrant(scope,PlatformPermissions.PROFILE_ASSIGN,ResourceScope.tenantWide(ResourceType.TENANT))));}
    BulkOnboardingService.Item item(UUID id){return new BulkOnboardingService.Item(id,"DECIDE",new DecideRequest("APPROVE",1,"Explicit review",null),null);}
    BulkOnboardingService.Input input(BulkOnboardingService.Item...items){return new BulkOnboardingService.Input("Common audited review",List.of(items));}
    int effects(){return pg.jdbc().queryForObject("SELECT count(*) FROM platform.bulk_onboarding_fixture_effect WHERE tenant_id=?",Integer.class,tenant);}
    @Test void createReplayPreservesExactResultsWithoutDuplicatingChildWrites(){var payload=input(item(UUID.randomUUID()));var first=service.submit(tenant,payload,"same-key",actor(tenant));var replay=service.submit(tenant,payload,"same-key",actor(tenant));assertEquals(first,replay);assertEquals("SUCCEEDED",first.state());assertEquals(1,effects());verify(onboarding,times(1)).decide(eq(tenant),any(),any(),anyString(),eq("bulk-reviewer"));}
    @Test void sameKeyDifferentInputIsConflict(){service.submit(tenant,input(item(UUID.randomUUID())),"key",actor(tenant));assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(DomainException.class,()->service.submit(tenant,input(item(UUID.randomUUID())),"key",actor(tenant))).getCode());assertEquals(1,effects());}
    @Test void itemFailureRollsBackChildEffectThenPreservesPartialStableFailure(){UUID failed=UUID.randomUUID();when(onboarding.decide(eq(tenant),eq(failed),any(),anyString(),anyString())).thenAnswer(call->{pg.jdbc().update("INSERT INTO platform.bulk_onboarding_fixture_effect VALUES(?,?)",tenant,failed);throw new DomainException("STALE_VERSION","secret-canary not returned");});var result=service.submit(tenant,input(item(UUID.randomUUID()),item(failed)),"partial",actor(tenant));assertEquals("PARTIAL",result.state());assertEquals("APPLIED",result.items().getFirst().state());assertEquals("CONFLICT",result.items().getLast().state());assertEquals("STALE_VERSION",result.items().getLast().errorCode());assertNull(result.items().getLast().result());assertEquals(1,effects());assertFalse(result.toString().contains("secret-canary"));}
    @Test void tenantMismatchCannotRetrieveOrActOnForeignRequest(){var result=service.submit(tenant,input(item(UUID.randomUUID())),"key",actor(tenant));UUID other=UUID.randomUUID();assertEquals("RESOURCE_NOT_FOUND",assertThrows(DomainException.class,()->service.get(other,result.requestId(),actor(other))).getCode());assertEquals("SCOPE_NOT_AUTHORIZED",assertThrows(DomainException.class,()->service.get(tenant,result.requestId(),actor(other))).getCode());assertEquals(1,effects());}
    @Test void boundedInternalDrainAndCasContinuationPreserveCommittedItems(){var items=new ArrayList<BulkOnboardingService.Item>();for(int i=0;i<BulkOnboardingService.ITEMS_PER_CALL+1;i++)items.add(item(UUID.randomUUID()));var first=service.submit(tenant,new BulkOnboardingService.Input("Bounded review",items),"batch",actor(tenant));assertTrue(first.continuationRequired());assertEquals(BulkOnboardingService.ITEMS_PER_CALL,effects());var done=service.continueRequest(tenant,first.requestId(),new BulkOnboardingService.Control(first.revision(),"Resume internal coordination"),"continue-key",actor(tenant));assertEquals("SUCCEEDED",done.state());assertEquals(BulkOnboardingService.ITEMS_PER_CALL+1,effects());var replay=service.continueRequest(tenant,first.requestId(),new BulkOnboardingService.Control(first.revision(),"Resume internal coordination"),"continue-key",actor(tenant));assertEquals(done,replay);}
    @Test void cancellationRetainsAppliedItemsAndMarksOnlyUnstartedItems(){var items=new ArrayList<BulkOnboardingService.Item>();for(int i=0;i<BulkOnboardingService.ITEMS_PER_CALL+1;i++)items.add(item(UUID.randomUUID()));var first=service.submit(tenant,new BulkOnboardingService.Input("Review",items),"batch",actor(tenant));var cancelled=service.cancel(tenant,first.requestId(),new BulkOnboardingService.Control(first.revision(),"Cancel remaining candidates"),"cancel-key",actor(tenant));assertEquals("CANCELLED",cancelled.state());assertFalse(cancelled.continuationRequired());assertEquals(BulkOnboardingService.ITEMS_PER_CALL,effects());assertEquals("CANCELLED_NOT_STARTED",cancelled.items().getLast().state());assertEquals("APPLIED",cancelled.items().getFirst().state());assertEquals(cancelled,service.cancel(tenant,first.requestId(),new BulkOnboardingService.Control(first.revision(),"Cancel remaining candidates"),"cancel-key",actor(tenant)));}
    @Test void staleParentRevisionCannotCancelUnstartedItems(){var items=new ArrayList<BulkOnboardingService.Item>();for(int i=0;i<BulkOnboardingService.ITEMS_PER_CALL+1;i++)items.add(item(UUID.randomUUID()));var first=service.submit(tenant,new BulkOnboardingService.Input("Review",items),"batch",actor(tenant));assertEquals("STALE_VERSION",assertThrows(DomainException.class,()->service.cancel(tenant,first.requestId(),new BulkOnboardingService.Control(1,"Stale cancel"),"cancel-key",actor(tenant))).getCode());assertEquals(first,service.get(tenant,first.requestId(),actor(tenant)));}
    @Test void preflightDenialIsPreservedAndCannotCountAsActiveMonitoring(){UUID candidate=UUID.randomUUID();var activation=new ProvisioningPreflightService.Request(2,"Activate after approval",new ProvisioningAuthority.Selection(UUID.randomUUID(),1,"sensor",null));when(provisioning.activate(eq(tenant),eq(candidate),eq(activation),anyString(),anyString())).thenReturn(new ProvisioningPreflightService.Result(UUID.randomUUID(),candidate,2,"PREFLIGHT",List.of("PREFLIGHT_SENSOR_CAPACITY_UNVERIFIED")));var result=service.submit(tenant,input(new BulkOnboardingService.Item(candidate,"ACTIVATE",null,activation)),"activation",actor(tenant));assertEquals("SKIPPED",result.items().getFirst().state());assertEquals("PREFLIGHT_BLOCKED",result.items().getFirst().errorCode());assertEquals("PREFLIGHT",result.items().getFirst().result().path("state").asText());assertEquals(0,effects());}
    @Test void durableCreationDoesNotClaimOrLaunchAnAsyncExecutor(){var created=service.createPending(tenant,input(item(UUID.randomUUID())),"pending",actor(tenant));assertEquals("PENDING",created.state());assertTrue(created.continuationRequired());assertEquals("INTERNAL_COORDINATION_ONLY",created.executionMode());assertEquals(0,effects());verifyNoInteractions(onboarding,provisioning);}

    private BulkOnboardingService.Result asyncOwnedParent(BulkOnboardingService.Input payload){
        var pending=service.createPending(tenant,payload,"async-parent",actor(tenant));
        pg.jdbc().update("INSERT INTO platform.async_operation(tenant_id,operation_id,kind,requested_by,created_by,updated_by,resource_scope,total_count,result_ref,correlation_id,expires_at) VALUES(?,?,'ONBOARDING_BULK_DECIDE','bulk-reviewer','bulk-reviewer','bulk-reviewer','{}'::jsonb,1,'/status','fixture',clock_timestamp()+interval '1 minute')",tenant,pending.requestId());
        return pending;
    }
    @Test void legacyInternalControlsCannotBypassAdmittedAsyncLifecycle(){
        var pending=asyncOwnedParent(input(item(UUID.randomUUID())));var control=new BulkOnboardingService.Control(pending.revision(),"Legacy invocation");
        assertEquals("INVALID_STATE_TRANSITION",assertThrows(DomainException.class,()->service.continueRequest(tenant,pending.requestId(),control,"continue",actor(tenant))).getCode());
        assertEquals("INVALID_STATE_TRANSITION",assertThrows(DomainException.class,()->service.cancel(tenant,pending.requestId(),control,"cancel",actor(tenant))).getCode());
        assertEquals("INVALID_STATE_TRANSITION",assertThrows(DomainException.class,()->service.get(tenant,pending.requestId(),actor(tenant))).getCode());
        assertEquals(0,effects());assertEquals("QUEUED",pg.jdbc().queryForObject("SELECT state FROM platform.async_operation WHERE operation_id=?",String.class,pending.requestId()));
        assertEquals(0,pg.jdbc().queryForObject("SELECT count(*) FROM platform.bulk_onboarding_control WHERE request_id=?",Integer.class,pending.requestId()));
    }
    @Test void legacySubmitReplayCannotDrainAdmittedAsyncParent(){
        var payload=input(item(UUID.randomUUID()));asyncOwnedParent(payload);
        assertEquals("INVALID_STATE_TRANSITION",assertThrows(DomainException.class,()->service.submit(tenant,payload,"async-parent",actor(tenant))).getCode());
        assertEquals(0,effects());verifyNoInteractions(onboarding,provisioning);
    }

}
