package com.platform.core.domain.onboarding;

import com.fasterxml.jackson.annotation.*;
import com.fasterxml.jackson.databind.*;
import com.platform.core.api.dto.OnboardingDtos.DecideRequest;
import com.platform.core.domain.DomainException;
import com.platform.core.security.authorization.*;
import com.platform.core.security.http.PlatformAuthenticationToken;
import com.platform.core.security.identity.PlatformSubject;
import org.springframework.beans.factory.annotation.*;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/** One item per tick. Row locks, receipts and savepoints belong to PostgreSQL, never a JVM queue. */
@Service
public class AsyncBulkOnboardingService {
    public record Candidate(UUID id,@JsonProperty("expected_revision") long expectedRevision) {}
    public record Enrichment(@JsonProperty("display_name") String displayName) {
        // Fail closed even if application-wide Jackson ignores unknown properties.
        @JsonAnySetter public void unsupported(String name,Object value){throw error("UNSUPPORTED_ENRICHMENT");}
    }
    public record Request(List<Candidate> items,String decision,String reason,Enrichment enrichment) {}
    public record Cancel(String reason) {}
    public record ItemStatus(int index,@JsonProperty("candidate_id") UUID candidateId,String result,
        @JsonProperty("error_code") String errorCode,@JsonProperty("after_revision") Long afterRevision,JsonNode detail) {}
    public record Status(@JsonProperty("operation_id") UUID operationId,@JsonProperty("version") long revision,String state,
        @JsonProperty("correlation_id") String correlationId,@JsonProperty("status_url") String statusUrl,
        @JsonProperty("cancel_requested") boolean cancelRequested,@JsonProperty("total_count") int total,@JsonProperty("success_count") int succeeded,@JsonProperty("failed_count") int failed,@JsonProperty("skipped_count") int skipped,
        @JsonProperty("error_code") String errorCode,@JsonProperty("results") List<ItemStatus> items) {}
    private record Row(UUID tenant,UUID id,String actor,String state,boolean cancel,Instant expires,long revision,String correlation,int total,int success,int failed,int skipped,String error) {}
    private record Pending(int index,BulkOnboardingService.Item item) {}
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final BulkOnboardingService bulk;
    private final PermissionGrantDirectory directory;
    private final TransactionTemplate outer,nested,read;
    private final boolean enabled;
    @Autowired
    public AsyncBulkOnboardingService(NamedParameterJdbcTemplate jdbc,ObjectMapper json,BulkOnboardingService bulk,
        PermissionGrantDirectory directory,@Qualifier("transactionManager") PlatformTransactionManager manager,
        @Value("${platform.onboarding.bulk.executor.enabled:false}") String enabled){
        this(jdbc,json,bulk,directory,manager,strictEnabled(enabled));
    }
    // Direct bounded fixtures only. Production construction uses the same literal gate as the scheduler.
    AsyncBulkOnboardingService(NamedParameterJdbcTemplate jdbc,ObjectMapper json,BulkOnboardingService bulk,
        PermissionGrantDirectory directory,PlatformTransactionManager manager,boolean enabled){
        this.jdbc=jdbc;this.json=json.copy().findAndRegisterModules();this.bulk=bulk;this.directory=directory;this.enabled=enabled;
        outer=new TransactionTemplate(manager);outer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);outer.setTimeout(30);
        nested=new TransactionTemplate(manager);nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        read=new TransactionTemplate(manager);read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        read.setReadOnly(true);read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);read.setTimeout(30);
    }
    public Status submit(UUID tenant,Request request,String key,PlatformAuthenticationToken authentication){
        if(!enabled)throw error("ASYNC_EXECUTOR_UNAVAILABLE");
        var principal=verified(authentication);authorize(principal,tenant);bounded(key,128);
        var input=normalize(request);var expiry=authentication.resolvedIdentity().authenticationEvidence().expiresAt();
        if(expiry==null)throw error("AUTHENTICATION_EXPIRY_REQUIRED");
        return outer.execute(tx->{
            Instant now=now();if(!authentication.resolvedIdentity().authenticationEvidence().isCurrentAt(now)||!expiry.isAfter(now))throw error("AUTHENTICATION_EXPIRED");
            Instant deadline=expiry.isBefore(now.plusSeconds(900))?expiry:now.plusSeconds(900);
            var p=new MapSqlParameterSource("tenant",tenant).addValue("key",key).addValue("hash",hash(encode(input)));
            // The unique V038 key serializes concurrent admission and binds the complete typed request.
            UUID id=UUID.randomUUID();p.addValue("id",id).addValue("input",encode(input)).addValue("actor",principal.subjectId()).addValue("reason",input.reason()).addValue("count",input.items().size());
            boolean created=jdbc.update("INSERT INTO platform.bulk_onboarding_request(tenant_id,request_id,idempotency_key,request_sha256,input,requested_by,reason,state,item_count) VALUES(:tenant,:id,:key,:hash,CAST(:input AS jsonb),:actor,:reason,'PENDING',:count) ON CONFLICT(tenant_id,idempotency_key) DO NOTHING",p)==1;
            var existing=jdbc.query("SELECT request_id,request_sha256,requested_by FROM platform.bulk_onboarding_request WHERE tenant_id=:tenant AND idempotency_key=:key",p,(rs,n)->new String[]{rs.getString(1),rs.getString(2),rs.getString(3)}).get(0);
            if(!existing[1].equals(p.getValue("hash"))||!existing[2].equals(principal.subjectId()))throw error("IDEMPOTENCY_CONFLICT");
            if(!created){id=UUID.fromString(existing[0]);return status(row(tenant,id,true));}
            for(int i=0;i<input.items().size();i++){
                var item=input.items().get(i);p.addValue("index",i).addValue("candidate",item.candidateId()).addValue("item",encode(item));
                jdbc.update("INSERT INTO platform.bulk_onboarding_item(tenant_id,request_id,item_index,candidate_id,operation,input,state) VALUES(:tenant,:id,:index,:candidate,'DECIDE',CAST(:item AS jsonb),'PENDING')",p);
            }
            p.addValue("expires",java.sql.Timestamp.from(deadline)).addValue("correlation",requestCorrelation()).addValue("ref",url(tenant,id));
            jdbc.update("INSERT INTO platform.async_operation(tenant_id,operation_id,kind,requested_by,created_by,updated_by,resource_scope,total_count,result_ref,correlation_id,expires_at) VALUES(:tenant,:id,'ONBOARDING_BULK_DECIDE',:actor,:actor,:actor,jsonb_build_object('batch_id',CAST(:id AS text)),:count,:ref,:correlation,:expires)",p);
            return status(row(tenant,id,true));
        });
    }
    static String requestCorrelation(){
        String value=org.slf4j.MDC.get(com.platform.core.logging.CorrelationIdFilter.MDC_CORRELATION_ID_KEY);
        return value==null?UUID.randomUUID().toString():new com.platform.core.security.audit.CorrelationId(value).value();
    }
    static boolean strictEnabled(String value){
        if("true".equalsIgnoreCase(value))return true;
        if("false".equalsIgnoreCase(value))return false;
        throw new IllegalArgumentException("Bulk executor flag must be literal true or false");
    }
    static BulkOnboardingService.Input normalize(Request request){
        if(request==null||request.decision()==null||!Set.of("APPROVE","UNMANAGED","REJECT","EXCLUDE").contains(request.decision()))throw error("VALIDATION_FAILED");
        String display=request.enrichment()==null?null:request.enrichment().displayName();
        if(display!=null&&(display.isBlank()||display.length()>255))throw error("VALIDATION_FAILED");
        if(display!=null)com.platform.core.domain.discovery.DiscoveryLimits.validateNoSecrets(display);
        if(request.items()==null)throw error("VALIDATION_FAILED");
        var items=request.items().stream().map(i->{if(i==null)throw error("VALIDATION_FAILED");return new BulkOnboardingService.Item(i.id(),"DECIDE",new DecideRequest(request.decision(),i.expectedRevision(),request.reason(),display),null);}).toList();
        return BulkOnboardingService.normalize(new BulkOnboardingService.Input(request.reason(),items));
    }
    public Status get(UUID tenant,UUID id,PrincipalContext principal){authorize(principal,tenant);return read.execute(tx->status(row(tenant,id,false)));}
    public Status cancel(UUID tenant,UUID id,long revision,String key,Cancel request,PrincipalContext principal){
        authorize(principal,tenant);bounded(key,128);if(request==null)throw error("VALIDATION_FAILED");bounded(request.reason(),1000);
        com.platform.core.domain.discovery.DiscoveryLimits.validateNoSecrets(request.reason());
        return outer.execute(tx->{
            Row r=row(tenant,id,true);var p=params(r).addValue("key",key).addValue("hash",hash(id+":"+revision+":"+request.reason())).addValue("revision",revision).addValue("actor",principal.subjectId()).addValue("reason",request.reason());
            var previous=jdbc.query("SELECT request_sha256 FROM platform.bulk_onboarding_control WHERE tenant_id=:tenant AND idempotency_key=:key",p,(rs,n)->rs.getString(1));
            if(!previous.isEmpty()){if(!previous.get(0).equals(p.getValue("hash")))throw error("IDEMPOTENCY_CONFLICT");return status(r);}
            if(r.revision()!=revision)throw error("STALE_VERSION");if(!active(r))throw error("INVALID_STATE_TRANSITION");
            jdbc.update("INSERT INTO platform.bulk_onboarding_control(tenant_id,request_id,idempotency_key,request_sha256,action,expected_revision,actor_id,reason) VALUES(:tenant,:id,:key,:hash,'CANCEL',:revision,:actor,:reason)",p);
            jdbc.update("UPDATE platform.async_operation SET cancel_requested=true,version=version+1,updated_at=clock_timestamp(),updated_by=:actor WHERE tenant_id=:tenant AND operation_id=:id",p);
            return status(row(tenant,id,true));
        });
    }
    /** Retain async and parent locks across child savepoint rollback and failure accounting. */
    public void tick(){if(!enabled)return;outer.executeWithoutResult(tx->{
        var rows=jdbc.query("SELECT tenant_id,operation_id FROM platform.async_operation WHERE kind='ONBOARDING_BULK_DECIDE' AND state IN('QUEUED','RUNNING') ORDER BY updated_at,operation_id LIMIT 1 FOR UPDATE SKIP LOCKED",Map.of(),(rs,n)->new UUID[]{rs.getObject(1,UUID.class),rs.getObject(2,UUID.class)});
        if(rows.isEmpty())return;Row r=row(rows.get(0)[0],rows.get(0)[1],false);var p=params(r);
        jdbc.queryForObject("SELECT revision FROM platform.bulk_onboarding_request WHERE tenant_id=:tenant AND request_id=:id FOR UPDATE",p,Long.class);
        // Cancellation needs no renewed commercial or authentication authority.
        if(r.cancel()){stop(r,"CANCELLED","CANCELLED_NOT_STARTED");return;}
        if(!now().isBefore(r.expires())){stop(r,"TIMED_OUT","OPERATION_EXPIRED");return;}
        final PrincipalContext principal;
        try{principal=current(r);authorize(principal,r.tenant());}catch(RuntimeException ex){stop(r,"FAILED","SCOPE_NOT_AUTHORIZED");return;}
        var next=jdbc.query("SELECT item_index,input::text FROM platform.bulk_onboarding_item WHERE tenant_id=:tenant AND request_id=:id AND state='PENDING' ORDER BY item_index LIMIT 1 FOR UPDATE",p,(rs,n)->new Pending(rs.getInt(1),decode(rs.getString(2),BulkOnboardingService.Item.class)));
        if(next.isEmpty()){summarize(r);return;}
        Pending item=next.get(0);
        try{
            nested.executeWithoutResult(child->{
                Object result=bulk.executeDurableDecision(r.tenant(),item.item(),"async:"+r.id()+":"+item.index(),principal);
                // A long-running child may not commit beyond its admitted authentication window.
                requireCurrent(r);
                jdbc.update("UPDATE platform.bulk_onboarding_item SET state='APPLIED',result=CAST(:result AS jsonb),executed_by=:actor,finished_at=clock_timestamp() WHERE tenant_id=:tenant AND request_id=:id AND item_index=:index AND state='PENDING'",params(r).addValue("index",item.index()).addValue("actor",r.actor()).addValue("result",encode(result)));
            });
        }catch(RuntimeException ex){
            String code=ex instanceof DomainException d?d.getCode():"BULK_ITEM_EXECUTION_FAILED";
            if("OPERATION_EXPIRED".equals(code)){stop(r,"TIMED_OUT",code);return;}
            if("SCOPE_NOT_AUTHORIZED".equals(code)){stop(r,"FAILED",code);return;}
            if(code==null||!code.matches("[A-Z][A-Z0-9_]{0,127}"))code="BULK_ITEM_EXECUTION_FAILED";
            jdbc.update("UPDATE platform.bulk_onboarding_item SET state=:state,error_code=:code,executed_by=:actor,finished_at=clock_timestamp() WHERE tenant_id=:tenant AND request_id=:id AND item_index=:index AND state='PENDING'",params(r).addValue("index",item.index()).addValue("actor",r.actor()).addValue("code",code).addValue("state",Set.of("STALE_VERSION","IDEMPOTENCY_CONFLICT").contains(code)?"CONFLICT":"FAILED"));
        }
        summarize(r);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){@Override public void beforeCommit(boolean readOnly){requireCurrent(r);}});
    });}
    private void requireCurrent(Row r){if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT clock_timestamp()<expires_at FROM platform.async_operation WHERE tenant_id=:tenant AND operation_id=:id",params(r),Boolean.class)))throw error("OPERATION_EXPIRED");authorize(current(r),r.tenant());}
    private PrincipalContext current(Row r){try{var grants=directory.load(new PlatformSubject(UUID.fromString(r.actor())));return new PrincipalContext(r.actor(),AuthenticationState.AUTHENTICATED,grants.tenantScopes(),grants.permissionGrants());}catch(RuntimeException ex){throw error("SCOPE_NOT_AUTHORIZED");}}
    private void stop(Row r,String state,String code){
        var p=params(r).addValue("actor",r.actor()).addValue("code",code).addValue("state",state);
        jdbc.update("UPDATE platform.bulk_onboarding_item SET state='CANCELLED_NOT_STARTED',error_code=:code,executed_by=:actor,finished_at=clock_timestamp() WHERE tenant_id=:tenant AND request_id=:id AND state='PENDING'",p);
        summarize(r);
        jdbc.update("UPDATE platform.async_operation SET state=:state,error_code=:code,ended_at=clock_timestamp(),version=version+1,updated_at=clock_timestamp(),updated_by=:actor WHERE tenant_id=:tenant AND operation_id=:id AND state IN('QUEUED','RUNNING','FAILED','PARTIAL')",p);
        jdbc.update("UPDATE platform.bulk_onboarding_request SET state=:state,revision=revision+1,updated_at=clock_timestamp() WHERE tenant_id=:tenant AND request_id=:id",p.addValue("state","TIMED_OUT".equals(state)?"FAILED":state));
    }
    private void summarize(Row r){var p=params(r);jdbc.update("""
        UPDATE platform.async_operation a SET success_count=c.ok,failed_count=c.bad,skipped_count=c.skip,
         state=CASE WHEN c.pending>0 THEN 'RUNNING' WHEN c.ok=a.total_count THEN 'SUCCEEDED' WHEN c.ok>0 THEN 'PARTIAL' ELSE 'FAILED' END,
         started_at=coalesce(started_at,clock_timestamp()),ended_at=CASE WHEN c.pending=0 THEN clock_timestamp() ELSE NULL END,
         cursor=jsonb_build_object('processed',c.ok+c.bad+c.skip),version=version+1,updated_at=clock_timestamp(),updated_by=a.requested_by
        FROM (SELECT count(*) FILTER(WHERE state='APPLIED')::int ok,count(*) FILTER(WHERE state IN('FAILED','CONFLICT'))::int bad,
         count(*) FILTER(WHERE state IN('SKIPPED','CANCELLED_NOT_STARTED'))::int skip,count(*) FILTER(WHERE state='PENDING')::int pending
         FROM platform.bulk_onboarding_item WHERE tenant_id=:tenant AND request_id=:id) c
        WHERE a.tenant_id=:tenant AND a.operation_id=:id
        """,p);
        jdbc.update("UPDATE platform.bulk_onboarding_request b SET state=a.state,revision=b.revision+1,updated_at=clock_timestamp() FROM platform.async_operation a WHERE b.tenant_id=:tenant AND b.request_id=:id AND a.tenant_id=b.tenant_id AND a.operation_id=b.request_id",p);
    }
    private Row row(UUID tenant,UUID id,boolean lock){var rows=jdbc.query("SELECT tenant_id,operation_id,requested_by,state,cancel_requested,expires_at,version,correlation_id,total_count,success_count,failed_count,skipped_count,error_code FROM platform.async_operation WHERE tenant_id=:tenant AND operation_id=:id AND kind='ONBOARDING_BULK_DECIDE'"+(lock?" FOR UPDATE":""),new MapSqlParameterSource("tenant",tenant).addValue("id",id),(rs,n)->new Row(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getBoolean(5),rs.getTimestamp(6).toInstant(),rs.getLong(7),rs.getString(8),rs.getInt(9),rs.getInt(10),rs.getInt(11),rs.getInt(12),rs.getString(13)));if(rows.isEmpty())throw error("RESOURCE_NOT_FOUND");return rows.get(0);}
    private Status status(Row r){
        var items=jdbc.query("SELECT item_index,candidate_id,state,error_code,result::text FROM platform.bulk_onboarding_item WHERE tenant_id=:tenant AND request_id=:id AND state<>'PENDING' ORDER BY item_index",params(r),(rs,n)->{
            JsonNode detail=rs.getString(5)==null?null:decode(rs.getString(5),JsonNode.class);
            JsonNode revision=detail==null?null:detail.has("after_revision")?detail.get("after_revision"):detail.get("afterRevision");
            return new ItemStatus(rs.getInt(1),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),revision!=null&&revision.isIntegralNumber()?revision.longValue():null,detail);
        });
        return new Status(r.id(),r.revision(),r.state(),r.correlation(),url(r.tenant(),r.id()),r.cancel(),r.total(),r.success(),r.failed(),r.skipped(),r.error(),items);
    }
    private Instant now(){return jdbc.queryForObject("SELECT clock_timestamp()",Map.of(),java.sql.Timestamp.class).toInstant();}
    private static boolean active(Row r){return Set.of("QUEUED","RUNNING").contains(r.state());}
    static PrincipalContext verified(PlatformAuthenticationToken token){if(token==null||!token.isAuthenticated()||!token.resolvedIdentity().platformSubject().subjectId().toString().equals(token.principalContext().subjectId()))throw error("SCOPE_NOT_AUTHORIZED");return token.principalContext();}
    private static void authorize(PrincipalContext principal,UUID tenant){BulkOnboardingService.authorize(principal,tenant,PlatformPermissions.ONBOARDING_REVIEW);}
    private static String url(UUID tenant,UUID id){return "/api/v1/tenants/"+tenant+"/operations/"+id;}
    private static MapSqlParameterSource params(Row r){return new MapSqlParameterSource("tenant",r.tenant()).addValue("id",r.id());}
    private static void bounded(String value,int max){if(value==null||value.isBlank()||value.length()>max)throw error("VALIDATION_FAILED");}
    private String encode(Object object){try{return json.writeValueAsString(object);}catch(java.io.IOException ex){throw error("VALIDATION_FAILED");}}
    private <T>T decode(String value,Class<T> type){try{return json.readValue(value,type);}catch(java.io.IOException ex){throw error("BULK_RECEIPT_INVALID");}}
    private static String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception ex){throw new IllegalStateException(ex);}}
    private static DomainException error(String code){return new DomainException(code,"Asynchronous bulk onboarding contract could not be satisfied");}
}
