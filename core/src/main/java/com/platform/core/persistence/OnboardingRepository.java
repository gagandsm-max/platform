package com.platform.core.persistence;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.OnboardingDtos.DecisionResult;
import com.platform.core.domain.discovery.DiscoveryCandidate;
import com.platform.core.domain.onboarding.DiscoveryCandidateIdentity;
import com.platform.core.domain.onboarding.OnboardingCandidate;
import com.platform.core.id.UuidV7;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.dao.EmptyResultDataAccessException;
import com.platform.core.domain.DomainException;
import java.util.*;

@Repository
public class OnboardingRepository {
    private final NamedParameterJdbcTemplate jdbc;
    public OnboardingRepository(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }
    private static final RowMapper<OnboardingCandidate> MAPPER = (rs,n) -> new OnboardingCandidate(
        rs.getObject("candidate_id",UUID.class),rs.getObject("tenant_id",UUID.class),rs.getString("source_type"),
        rs.getString("source_ref"),rs.getString("dedupe_key"),rs.getObject("discovery_candidate_id",UUID.class),
        rs.getString("target_address"),rs.getObject("entity_id",UUID.class),rs.getString("lifecycle_state"),
        rs.getString("identity_conflict_state"),rs.getString("discovered_name"),rs.getString("proposed_display_name"),
        rs.getObject("proposed_site_id",UUID.class),rs.getLong("revision"),
        JdbcTime.instant(rs.getTimestamp("first_seen_at")),JdbcTime.instant(rs.getTimestamp("last_seen_at")));

    /** Same transaction as discovery ingestion. Rediscovery never resets review/exclusion state. */
    @Transactional("transactionManager")
    public boolean observe(DiscoveryCandidate candidate) {
        lockTenant(candidate.tenantId());
        return observeBound(candidate,candidate.candidateId());
    }
    /** Existing tenant row serializes review/source identity mutation; caller holds its transaction. */
    public void lockTenant(UUID tenant) {
        try {
            UUID locked=jdbc.queryForObject("SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant FOR UPDATE",
                new MapSqlParameterSource("tenant",tenant),UUID.class);
            if (locked==null) throw new DomainException("TENANT_NOT_FOUND","Tenant not found");
        } catch (EmptyResultDataAccessException absent) {throw new DomainException("TENANT_NOT_FOUND","Tenant not found");}
    }
    /** Called under the tenant row lock, before any legacy candidate insertion. */
    boolean isExcluded(DiscoveryCandidate candidate) {
        Boolean excluded=jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM platform.onboarding_candidate WHERE tenant_id=:tenant AND dedupe_key=:key AND lifecycle_state='EXCLUDED')",
            new MapSqlParameterSource("tenant",candidate.tenantId()).addValue("key",DiscoveryCandidateIdentity.dedupeKey(DiscoveryCandidateIdentity.sourceRef(candidate))),Boolean.class);
        return Boolean.TRUE.equals(excluded);
    }
    /** Caller already holds the tenant row lock; persisted ID is obtained from legacy UPSERT RETURNING. */
    boolean observeBound(DiscoveryCandidate candidate,UUID persistedDiscoveryCandidateId) {
        String source = DiscoveryCandidateIdentity.sourceRef(candidate);
        var p = new MapSqlParameterSource().addValue("id", UuidV7.generate()).addValue("tenant",candidate.tenantId())
            .addValue("source",source).addValue("key",DiscoveryCandidateIdentity.dedupeKey(source))
            .addValue("discovery",persistedDiscoveryCandidateId).addValue("address",candidate.targetAddress())
            .addValue("name",candidate.discoveredName()).addValue("site",candidate.siteId())
            .addValue("conflict",candidate.conflictDetected() ? "REVIEW_REQUIRED" : "NONE")
            .addValue("first",JdbcTime.ts(candidate.firstSeenAt())).addValue("last",JdbcTime.ts(candidate.lastSeenAt()));
        // The tenant row lock makes this sibling update and the following insertion one identity decision.
        // Existing security holds remain stronger; revision changes invalidate an already-open review form.
        jdbc.update("""
            UPDATE platform.onboarding_candidate SET identity_conflict_state='REVIEW_REQUIRED',revision=revision+1
             WHERE tenant_id=:tenant AND target_address=:address
               AND proposed_site_id IS NOT DISTINCT FROM CAST(:site AS uuid)
               AND dedupe_key<>:key AND identity_conflict_state='NONE'
            """,p);
        List<String> states = jdbc.query("""
            INSERT INTO platform.onboarding_candidate(candidate_id,tenant_id,source_type,source_ref,dedupe_key,
                discovery_candidate_id,target_address,lifecycle_state,identity_conflict_state,discovered_name,
                proposed_site_id,revision,first_seen_at,last_seen_at)
            VALUES (:id,:tenant,'NETWORK_DISCOVERY',:source,:key,:discovery,:address,'PENDING_APPROVAL',
                CASE WHEN EXISTS (SELECT 1 FROM platform.onboarding_candidate prior WHERE prior.tenant_id=:tenant
                    AND prior.target_address=:address AND prior.proposed_site_id IS NOT DISTINCT FROM CAST(:site AS uuid)
                    AND prior.dedupe_key<>:key) THEN 'REVIEW_REQUIRED' ELSE :conflict END,:name,:site,1,:first,:last)
            ON CONFLICT (tenant_id,dedupe_key) DO UPDATE SET
                first_seen_at=LEAST(platform.onboarding_candidate.first_seen_at,EXCLUDED.first_seen_at),
                last_seen_at=GREATEST(platform.onboarding_candidate.last_seen_at,EXCLUDED.last_seen_at),
                discovered_name=COALESCE(EXCLUDED.discovered_name,platform.onboarding_candidate.discovered_name),
                target_address=EXCLUDED.target_address,
                identity_conflict_state=CASE WHEN platform.onboarding_candidate.identity_conflict_state='SECURITY_HOLD' THEN 'SECURITY_HOLD'
                    WHEN platform.onboarding_candidate.source_ref<>EXCLUDED.source_ref THEN 'REVIEW_REQUIRED'
                    WHEN EXCLUDED.identity_conflict_state <> 'NONE'
                    THEN EXCLUDED.identity_conflict_state ELSE platform.onboarding_candidate.identity_conflict_state END,
                revision=platform.onboarding_candidate.revision+1
            RETURNING lifecycle_state
            """,p,(rs,n)->rs.getString(1));
        return !states.isEmpty() && "EXCLUDED".equals(states.getFirst());
    }
    public Optional<OnboardingCandidate> find(UUID tenant,UUID id,boolean lock) {
        return jdbc.query("SELECT * FROM platform.onboarding_candidate WHERE tenant_id=:tenant AND candidate_id=:id" + (lock ? " FOR UPDATE" : ""),
            Map.of("tenant",tenant,"id",id),MAPPER).stream().findFirst();
    }
    public PageResult<OnboardingCandidate> list(UUID tenant,String state,int page,int limit) {
        var p = new MapSqlParameterSource().addValue("tenant",tenant).addValue("state",state)
            .addValue("limit",limit).addValue("offset",PageResult.offset(page,limit));
        String filter=" WHERE tenant_id=:tenant"+(state==null ? "" : " AND lifecycle_state=:state");
        Long total=jdbc.queryForObject("SELECT count(*) FROM platform.onboarding_candidate"+filter,p,Long.class);
        List<OnboardingCandidate> rows=jdbc.query("SELECT * FROM platform.onboarding_candidate"+filter+
            " ORDER BY last_seen_at DESC,candidate_id LIMIT :limit OFFSET :offset",p,MAPPER);
        long count=total==null ? 0 : total;
        return new PageResult<>(rows,page,limit,count,PageResult.offset(page,limit)+rows.size()<count);
    }
    public void updateDecision(OnboardingCandidate candidate,String state,UUID entity,String displayName) {
        int updated=jdbc.update("""
            UPDATE platform.onboarding_candidate SET lifecycle_state=:state,entity_id=:entity,
                proposed_display_name=:name,revision=revision+1 WHERE tenant_id=:tenant AND candidate_id=:id AND revision=:revision
            """,new MapSqlParameterSource().addValue("state",state).addValue("entity",entity).addValue("name",displayName)
            .addValue("tenant",candidate.tenantId()).addValue("id",candidate.candidateId()).addValue("revision",candidate.revision()));
        if (updated!=1) throw new DomainException("STALE_VERSION","Candidate changed before decision persistence");
        // Keep the legacy discovery projection compatible without emitting any new CHECK vocabulary.
        String legacy=switch (state) {
            case "PROVISIONING" -> "APPROVED_FOR_PROVISIONING";
            case "UNMANAGED" -> "LEFT_UNMANAGED";
            case "REJECTED" -> "IGNORED";
            case "EXCLUDED" -> "EXCLUDED_PERMANENTLY";
            case "PENDING_APPROVAL" -> "PENDING_REVIEW";
            default -> throw new IllegalArgumentException("Unsupported governed review state");
        };
        jdbc.update("UPDATE platform.discovery_candidate SET review_status=:state,updated_at=now() WHERE tenant_id=:tenant AND candidate_id=:id",
            Map.of("state",legacy,"tenant",candidate.tenantId(),"id",candidate.discoveryCandidateId()));
    }
    public record SavedDecision(String requestHash,DecisionResult result) {}
    public Optional<SavedDecision> findDecision(UUID tenant,String key) {
        return jdbc.query("SELECT * FROM platform.onboarding_decision WHERE tenant_id=:tenant AND idempotency_key=:key",
            Map.of("tenant",tenant,"key",key),(rs,n)-> new SavedDecision(rs.getString("request_hash"),
                new DecisionResult(rs.getObject("decision_id",UUID.class),rs.getObject("candidate_id",UUID.class),
                rs.getString("decision"),rs.getLong("after_revision"),rs.getString("resulting_state"),
                rs.getObject("entity_id",UUID.class),"PROVISIONING".equals(rs.getString("resulting_state")) ? "PENDING_PREFLIGHT" : "NOT_REQUESTED")))
            .stream().findFirst();
    }
    public void appendDecision(OnboardingCandidate candidate,DecisionResult result,String actor,String reason,String key,String hash) {
        jdbc.update("""
            INSERT INTO platform.onboarding_decision(decision_id,tenant_id,candidate_id,decision,actor_id,reason,
                before_revision,after_revision,idempotency_key,request_hash,resulting_state,entity_id,source_ref,decided_at)
            VALUES (:id,:tenant,:candidate,:decision,:actor,:reason,:before,:after,:key,:hash,:state,:entity,:source,now())
            """,new MapSqlParameterSource().addValue("id",result.decisionId()).addValue("tenant",candidate.tenantId())
            .addValue("candidate",candidate.candidateId()).addValue("decision",result.decision()).addValue("actor",actor)
            .addValue("reason",reason).addValue("before",candidate.revision()).addValue("after",result.afterRevision())
            .addValue("key",key).addValue("hash",hash).addValue("state",result.lifecycleState()).addValue("entity",result.entityId())
            .addValue("source",candidate.sourceRef()));
    }
}
