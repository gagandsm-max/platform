package com.platform.core.domain.onboarding;

import com.fasterxml.jackson.databind.*;
import com.platform.core.api.PageResult;
import com.platform.core.api.dto.OnboardingDtos.*;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.credential.CredentialProfileService;
import com.platform.core.security.authorization.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Internal bounded bulk coordination; this class itself does not admit asynchronous work.
 * AsyncBulkOnboardingService owns the governed decision-only admission/executor path.
 * No executor, new identity authority or giant batch transaction.
 * Parent/item receipt and the existing child service writes share EACH item transaction.
 */
@Service
@Transactional(value="transactionManager",propagation=Propagation.NEVER)
public class BulkOnboardingService {
    public static final int MAX_ITEMS=PageResult.MAX_LIMIT;
    public static final int ITEMS_PER_CALL=PageResult.DEFAULT_LIMIT;
    public record Item(UUID candidateId,String operation,DecideRequest decision,ProvisioningPreflightService.Request activation) {}
    public record Input(String reason,List<Item> items) {public Input{items=items==null?null:List.copyOf(items);}}
    public record Control(long expectedRevision,String reason) {}
    public record ItemResult(int index,UUID candidateId,String operation,String state,String errorCode,JsonNode result,String executedBy) {}
    public record Result(UUID requestId,long revision,String state,String executionMode,String requestedBy,String reason,List<ItemResult> items,boolean continuationRequired) {public Result{items=List.copyOf(items);}}
    private record Opened(UUID id,boolean created) {}
    private record Parent(UUID id,long revision,String state,String creator,String reason) {}
    private final NamedParameterJdbcTemplate jdbc;private final ObjectMapper json;
    private final OnboardingService onboarding;private final ProvisioningPreflightService provisioning;
    private final CredentialProfileService credentials;private final TransactionTemplate transaction;
    public BulkOnboardingService(NamedParameterJdbcTemplate jdbc,ObjectMapper json,OnboardingService onboarding,
            ProvisioningPreflightService provisioning,CredentialProfileService credentials,
            @Qualifier("transactionManager") PlatformTransactionManager manager){
        this.jdbc=jdbc;this.json=json.copy().findAndRegisterModules().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.onboarding=onboarding;this.provisioning=provisioning;this.credentials=credentials;
        this.transaction=new TransactionTemplate(manager);this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    /** Internal convenience for an already executing, authenticated bounded invocation. Not HTTP admission. */
    public Result submit(UUID tenant,Input input,String key,PrincipalContext principal){return coordinate(tenant,input,key,principal,true);}
    /** Durable coordination only; never claims that an asynchronous executor was scheduled. */
    public Result createPending(UUID tenant,Input input,String key,PrincipalContext principal){return coordinate(tenant,input,key,principal,false);}
    private Result coordinate(UUID tenant,Input input,String key,PrincipalContext principal,boolean execute){
        authorize(principal,tenant,PlatformPermissions.ONBOARDING_REVIEW);input=normalize(input);bounded(key,128);
        final Input normalized=input;String hash=hash(encode(input));
        Opened opened=transaction.execute(tx->{
            // No parent tenant lock spans execution. The unique key serializes duplicate submissions.
            UUID id=UUID.randomUUID();var p=new MapSqlParameterSource("tenant",tenant).addValue("id",id).addValue("key",key).addValue("hash",hash).addValue("input",encode(normalized)).addValue("actor",principal.subjectId()).addValue("reason",normalized.reason()).addValue("count",normalized.items().size());
            boolean created=jdbc.update("INSERT INTO platform.bulk_onboarding_request(tenant_id,request_id,idempotency_key,request_sha256,input,requested_by,reason,state,item_count) VALUES(:tenant,:id,:key,:hash,CAST(:input AS jsonb),:actor,:reason,'PENDING',:count) ON CONFLICT(tenant_id,idempotency_key) DO NOTHING",p)==1;
            var rows=jdbc.query("SELECT request_id,request_sha256 FROM platform.bulk_onboarding_request WHERE tenant_id=:tenant AND idempotency_key=:key",p,(rs,n)->new String[]{rs.getString(1),rs.getString(2)});
            if(rows.size()!=1||!hash.equals(rows.get(0)[1]))throw error("IDEMPOTENCY_CONFLICT");
            if(!created)return new Opened(UUID.fromString(rows.get(0)[0]),false);
            for(int i=0;i<normalized.items().size();i++){
                var item=normalized.items().get(i);p.addValue("index",i).addValue("candidate",item.candidateId()).addValue("operation",item.operation()).addValue("item",encode(item));
                jdbc.update("INSERT INTO platform.bulk_onboarding_item(tenant_id,request_id,item_index,candidate_id,operation,input,state) VALUES(:tenant,:id,:index,:candidate,:operation,CAST(:item AS jsonb),'PENDING')",p);
            }
            return new Opened(id,true);
        });
        if(opened.created()&&execute)process(tenant,opened.id(),principal);
        return get(tenant,opened.id(),principal);
    }
    public Result get(UUID tenant,UUID id,PrincipalContext principal){
        authorize(principal,tenant,PlatformPermissions.ONBOARDING_REVIEW);
        return transaction.execute(tx->{
            Parent parent=parent(tenant,id,true);
            var results=jdbc.query("SELECT item_index,candidate_id,operation,state,error_code,result,executed_by FROM platform.bulk_onboarding_item WHERE tenant_id=:tenant AND request_id=:id ORDER BY item_index",params(tenant,id),(rs,n)->new ItemResult(rs.getInt(1),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getString(5),decodeResult(rs.getString(6)),rs.getString(7)));
            return new Result(id,parent.revision(),parent.state(),"INTERNAL_COORDINATION_ONLY",parent.creator(),parent.reason(),results,results.stream().anyMatch(i->"PENDING".equals(i.state())));
        });
    }
    public Result continueRequest(UUID tenant,UUID id,Control control,String key,PrincipalContext principal){
        boolean accepted=control(tenant,id,control,key,"CONTINUE",principal);
        if(accepted)process(tenant,id,principal);return get(tenant,id,principal);
    }
    public Result cancel(UUID tenant,UUID id,Control control,String key,PrincipalContext principal){control(tenant,id,control,key,"CANCEL",principal);return get(tenant,id,principal);}
    private boolean control(UUID tenant,UUID id,Control input,String key,String action,PrincipalContext principal){
        authorize(principal,tenant,PlatformPermissions.ONBOARDING_REVIEW);bounded(key,128);
        if(input==null||input.expectedRevision()<1)throw error("VALIDATION_FAILED");reason(input.reason());
        String hash=hash(id+":"+action+":"+encode(input));
        return transaction.execute(tx->{
            Parent parent=parent(tenant,id,true);var p=params(tenant,id).addValue("key",key).addValue("hash",hash).addValue("action",action).addValue("revision",input.expectedRevision()).addValue("reason",input.reason()).addValue("actor",principal.subjectId());
            var prior=jdbc.query("SELECT request_sha256 FROM platform.bulk_onboarding_control WHERE tenant_id=:tenant AND idempotency_key=:key",p,(rs,n)->rs.getString(1));
            if(!prior.isEmpty()){if(!hash.equals(prior.get(0)))throw error("IDEMPOTENCY_CONFLICT");return false;}
            if(parent.revision()!=input.expectedRevision())throw error("STALE_VERSION");
            if(!Set.of("PENDING","RUNNING").contains(parent.state()))throw error("INVALID_STATE_TRANSITION");
            if(jdbc.update("INSERT INTO platform.bulk_onboarding_control(tenant_id,request_id,idempotency_key,request_sha256,action,expected_revision,actor_id,reason) VALUES(:tenant,:id,:key,:hash,:action,:revision,:actor,:reason) ON CONFLICT(tenant_id,idempotency_key) DO NOTHING",p)!=1)throw error("IDEMPOTENCY_CONFLICT");
            if("CANCEL".equals(action)){
                jdbc.update("UPDATE platform.bulk_onboarding_item SET state='CANCELLED_NOT_STARTED',error_code='CANCELLED_NOT_STARTED',executed_by=:actor,finished_at=clock_timestamp() WHERE tenant_id=:tenant AND request_id=:id AND state='PENDING'",p);
                jdbc.update("UPDATE platform.bulk_onboarding_request SET state='CANCELLED',cancel_reason=:reason,revision=revision+1,updated_at=clock_timestamp() WHERE tenant_id=:tenant AND request_id=:id",p);
            }else jdbc.update("UPDATE platform.bulk_onboarding_request SET revision=revision+1,updated_at=clock_timestamp() WHERE tenant_id=:tenant AND request_id=:id",p);
            return true;
        });
    }
    private void process(UUID tenant,UUID id,PrincipalContext principal){
        for(int completed=0;completed<ITEMS_PER_CALL;completed++){
            final int[] index={-1};
            try{
                Boolean applied=transaction.execute(tx->{
                    Parent parent=parent(tenant,id,true);if(!Set.of("PENDING","RUNNING").contains(parent.state()))return false;
                    var next=jdbc.query("SELECT item_index,input FROM platform.bulk_onboarding_item WHERE tenant_id=:tenant AND request_id=:id AND state='PENDING' ORDER BY item_index LIMIT 1 FOR UPDATE",params(tenant,id),(rs,n)->new Pending(rs.getInt(1),decodeItem(rs.getString(2))));
                    if(next.isEmpty())return false;var pending=next.get(0);index[0]=pending.index();
                    Object result=executeItem(tenant,pending.item(),"bulk:"+id+":"+pending.index(),principal);
                    boolean preflight=result instanceof ProvisioningPreflightService.Result activation && !"ACTIVE".equals(activation.state());
                    var p=params(tenant,id).addValue("index",pending.index()).addValue("actor",principal.subjectId()).addValue("result",encode(result)).addValue("state",preflight?"SKIPPED":"APPLIED").addValue("code",preflight?"PREFLIGHT_BLOCKED":null);
                    if(jdbc.update("UPDATE platform.bulk_onboarding_item SET state=:state,error_code=:code,result=CAST(:result AS jsonb),executed_by=:actor,finished_at=clock_timestamp() WHERE tenant_id=:tenant AND request_id=:id AND item_index=:index AND state='PENDING'",p)!=1)throw error("BULK_ITEM_CONFLICT");
                    summarize(tenant,id);return true;
                });
                if(!Boolean.TRUE.equals(applied))break;
            }catch(RuntimeException failure){
                if(index[0]<0)throw failure;
                // Child transaction/interceptor may have marked rollback-only. Persist failure only
                // AFTER that transaction rolled back, never alongside partially committed child work.
                String code=failure instanceof DomainException d?stable(d.getCode()):"BULK_ITEM_EXECUTION_FAILED";
                transaction.executeWithoutResult(tx->{
                    parent(tenant,id,true);var p=params(tenant,id).addValue("index",index[0]).addValue("actor",principal.subjectId()).addValue("code",code).addValue("state",Set.of("STALE_VERSION","IDEMPOTENCY_CONFLICT","BULK_ITEM_CONFLICT").contains(code)?"CONFLICT":"FAILED");
                    jdbc.update("UPDATE platform.bulk_onboarding_item SET state=:state,error_code=:code,executed_by=:actor,finished_at=clock_timestamp() WHERE tenant_id=:tenant AND request_id=:id AND item_index=:index AND state='PENDING'",p);summarize(tenant,id);
                });
            }
        }
    }
    /** Async executor owns the outer PostgreSQL row lock and savepoint transaction. */
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY)
    public Object executeDurableDecision(UUID tenant,Item item,String key,PrincipalContext principal){
        if(!"DECIDE".equals(item.operation()))throw error("VALIDATION_FAILED");
        return executeItem(tenant,item,key,principal);
    }
    /** Reapplies every existing controller-only rule, including per-profile credential use. */
    Object executeItem(UUID tenant,Item item,String key,PrincipalContext principal){
        authorize(principal,tenant,PlatformPermissions.ONBOARDING_REVIEW);
        if("DECIDE".equals(item.operation())){
            if("REOPEN".equals(item.decision().decision()))authorize(principal,tenant,PlatformPermissions.EXCLUSION_REOPEN);
            return onboarding.decide(tenant,item.candidateId(),item.decision(),key,principal.subjectId());
        }
        authorize(principal,tenant,PlatformPermissions.PROFILE_ASSIGN);
        if(item.activation().selection()!=null&&item.activation().selection().credentialProfileRef()!=null)credentials.authorizeReferenceForUse(principal,tenant,item.activation().selection().credentialProfileRef());
        return provisioning.activate(tenant,item.candidateId(),item.activation(),key,principal.subjectId());
    }
    private void summarize(UUID tenant,UUID id){
        var p=params(tenant,id);
        jdbc.update("""
            UPDATE platform.bulk_onboarding_request b SET state=CASE
             WHEN b.state='CANCELLED' THEN 'CANCELLED'
             WHEN EXISTS(SELECT 1 FROM platform.bulk_onboarding_item i WHERE i.tenant_id=b.tenant_id AND i.request_id=b.request_id AND i.state='PENDING') THEN 'RUNNING'
             WHEN NOT EXISTS(SELECT 1 FROM platform.bulk_onboarding_item i WHERE i.tenant_id=b.tenant_id AND i.request_id=b.request_id AND i.state<>'APPLIED') THEN 'SUCCEEDED'
             WHEN EXISTS(SELECT 1 FROM platform.bulk_onboarding_item i WHERE i.tenant_id=b.tenant_id AND i.request_id=b.request_id AND i.state='APPLIED') THEN 'PARTIAL' ELSE 'FAILED' END,
             revision=revision+1,updated_at=clock_timestamp() WHERE tenant_id=:tenant AND request_id=:id
            """,p);
    }
    private Parent parent(UUID tenant,UUID id,boolean lock){var rows=jdbc.query("SELECT request_id,revision,state,requested_by,reason FROM platform.bulk_onboarding_request WHERE tenant_id=:tenant AND request_id=:id"+(lock?" FOR UPDATE":""),params(tenant,id),(rs,n)->new Parent(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5)));if(rows.isEmpty())throw error("RESOURCE_NOT_FOUND");
        // An admitted async parent has its own deadline, grants and cancellation protocol.
        // Legacy internal entrypoints must never drain or mutate that same parent.
        if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM platform.async_operation WHERE tenant_id=:tenant AND operation_id=:id)",params(tenant,id),Boolean.class)))throw error("INVALID_STATE_TRANSITION");
        return rows.get(0);
    }
    static Input normalize(Input input){
        if(input==null||input.items()==null||input.items().isEmpty()||input.items().size()>MAX_ITEMS)throw error("QUERY_LIMIT_EXCEEDED");reason(input.reason());
        var seen=new HashSet<String>();var items=new ArrayList<Item>();
        for(var item:input.items()){
            if(item==null||item.candidateId()==null||item.operation()==null||!Set.of("DECIDE","ACTIVATE").contains(item.operation())||!seen.add(item.candidateId()+":"+item.operation()))throw error("VALIDATION_FAILED");
            if("DECIDE".equals(item.operation())){
                if(item.decision()==null||item.activation()!=null||item.decision().expectedRevision()<1)throw error("VALIDATION_FAILED");
                var d=item.decision();String reason=d.reason()==null||d.reason().isBlank()?input.reason():d.reason();reason(reason);
                items.add(new Item(item.candidateId(),item.operation(),new DecideRequest(d.decision(),d.expectedRevision(),reason,d.displayName()),null));
            }else{
                if(item.activation()==null||item.decision()!=null||item.activation().expectedRevision()<1)throw error("VALIDATION_FAILED");
                var a=item.activation();String reason=a.reason()==null||a.reason().isBlank()?input.reason():a.reason();reason(reason);
                items.add(new Item(item.candidateId(),item.operation(),null,new ProvisioningPreflightService.Request(a.expectedRevision(),reason,a.selection())));
            }
        }
        return new Input(input.reason(),items);
    }
    static void authorize(PrincipalContext principal,UUID tenant,Permission permission){if(tenant==null||principal==null)throw error("SCOPE_NOT_AUTHORIZED");if(!new AuthorizationEvaluator().authorize(principal,new AuthorizationRequest(tenant,permission,ResourceType.TENANT,tenant)).allowed())throw error("SCOPE_NOT_AUTHORIZED");}
    private static void reason(String value){bounded(value,1000);com.platform.core.domain.discovery.DiscoveryLimits.validateNoSecrets(value);}
    private static void bounded(String value,int max){if(value==null||value.isBlank()||value.length()>max)throw error("VALIDATION_FAILED");}
    private static String stable(String code){return code!=null&&code.matches("[A-Z][A-Z0-9_]{0,127}")?code:"BULK_ITEM_EXECUTION_FAILED";}
    private MapSqlParameterSource params(UUID tenant,UUID id){return new MapSqlParameterSource("tenant",tenant).addValue("id",id);}
    private String encode(Object input){try{String out=json.writeValueAsString(input);if(out.getBytes(StandardCharsets.UTF_8).length>524288)throw error("QUERY_LIMIT_EXCEEDED");return out;}catch(java.io.IOException ex){throw error("VALIDATION_FAILED");}}
    private Item decodeItem(String input){try{return json.readValue(input,Item.class);}catch(java.io.IOException ex){throw error("BULK_RECEIPT_INVALID");}}
    private JsonNode decodeResult(String input){try{return input==null?null:json.readTree(input);}catch(java.io.IOException ex){throw error("BULK_RECEIPT_INVALID");}}
    private static String hash(String input){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));}catch(Exception ex){throw new IllegalStateException(ex);}}
    private static DomainException error(String code){return new DomainException(code,"Bulk onboarding operation could not satisfy its bounded contract");}
    private record Pending(int index,Item item) {}
}
