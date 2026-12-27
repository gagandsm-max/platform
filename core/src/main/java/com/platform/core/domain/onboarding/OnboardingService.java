package com.platform.core.domain.onboarding;

import com.platform.core.api.PageResult;
import com.platform.core.api.dto.OnboardingDtos.DecideRequest;
import com.platform.core.api.dto.OnboardingDtos.DecisionResult;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.inventory.*;
import com.platform.core.id.UuidV7;
import java.math.BigDecimal;
import java.util.List;
import com.platform.core.persistence.OnboardingRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.Set;
import java.util.UUID;

@Service
public class OnboardingService {
    private final OnboardingRepository repository;
    private final EntityService entities;
    private final EntityManagementEndpointService endpoints;
    public OnboardingService(OnboardingRepository repository,EntityService entities,EntityManagementEndpointService endpoints) {
        this.repository=repository;this.entities=entities;this.endpoints=endpoints;
    }
    @Transactional(value="transactionManager",readOnly=true)
    public PageResult<OnboardingCandidate> list(UUID tenant,String state,int page,Integer limit) {
        if (state!=null && !Set.of("PENDING_APPROVAL","PROVISIONING","ACTIVE","UNMANAGED","REJECTED","EXCLUDED").contains(state))
            throw new DomainException("VALIDATION_FAILED","Unsupported candidate state");
        return repository.list(tenant,state,PageResult.normalizePage(page),PageResult.normalizeLimit(limit));
    }
    @Transactional(value="transactionManager",readOnly=true)
    public OnboardingCandidate get(UUID tenant,UUID id) {
        return repository.find(tenant,id,false).orElseThrow(()->new DomainException("RESOURCE_NOT_FOUND","Onboarding candidate not found"));
    }
    @Transactional("transactionManager")
    public DecisionResult decide(UUID tenant,UUID id,DecideRequest request,String key,String actor) {
        if (key==null || key.isBlank() || key.length()>128 || actor==null || actor.isBlank())
            throw new DomainException("VALIDATION_FAILED","Authenticated actor and Idempotency-Key are required");
        if (request==null || request.expectedRevision()<1)
            throw new DomainException("VALIDATION_FAILED","Positive expected revision is required");
        if (request.displayName()!=null && (request.displayName().isBlank() || request.displayName().length()>255))
            throw new DomainException("VALIDATION_FAILED","Display name must contain 1..255 characters");
        com.platform.core.domain.discovery.DiscoveryLimits.validateNoSecrets(request.reason());
        // Length-prefixed values prevent delimiter collisions in the idempotency identity.
        String hash=DiscoveryCandidateIdentity.dedupeKey(id+"|"+request.expectedRevision()+"|"+
            encode(request.decision())+encode(request.reason())+encode(request.displayName()));
        repository.lockTenant(tenant);
        OnboardingCandidate candidate=repository.find(tenant,id,true)
            .orElseThrow(()->new DomainException("RESOURCE_NOT_FOUND","Onboarding candidate not found"));
        var previous=repository.findDecision(tenant,key);
        if (previous.isPresent()) {
            if (!previous.get().requestHash().equals(hash))
                throw new DomainException("IDEMPOTENCY_CONFLICT","Idempotency key was already used for different input");
            return previous.get().result();
        }
        if (candidate.revision()!=request.expectedRevision())
            throw new DomainException("STALE_VERSION","Candidate revision changed; reload before deciding");
        String state=OnboardingPolicy.transition(candidate.lifecycleState(),candidate.identityConflictState(),request.decision(),request.reason());
        UUID entityId=candidate.entityId();
        String name=request.displayName()!=null ? request.displayName() : candidate.proposedDisplayName();
        if ("APPROVE".equals(request.decision())) {
            if (entityId==null) {
                Entity created=entities.create(tenant,"NETWORK_DEVICE",name!=null ? name :
                    candidate.discoveredName()!=null ? candidate.discoveredName() : candidate.targetAddress(),
                    null,candidate.discoveredName(),LifecycleState.DISCOVERED,candidate.proposedSiteId(),"NORMAL",null,null,null,actor,
                    List.of(new EntityService.IdentifierInput("SOURCE_REF","NETWORK_DISCOVERY",candidate.dedupeKey(),
                        BigDecimal.ONE,candidate.firstSeenAt(),candidate.lastSeenAt())));
                entityId=created.entityId();
                String address=candidate.targetAddress();
                ManagementEndpointAddressType addressType=address.contains(":") ? ManagementEndpointAddressType.IPV6 :
                    address.matches("[0-9.]+") ? ManagementEndpointAddressType.IPV4 : ManagementEndpointAddressType.FQDN;
                endpoints.createFromApprovedSource(tenant,entityId,addressType,address,ManagementEndpointSource.DISCOVERY,true);
            }
        }
        DecisionResult result=new DecisionResult(UuidV7.generate(),id,request.decision(),candidate.revision()+1,state,entityId,
            "PROVISIONING".equals(state) ? "PENDING_PREFLIGHT" : "NOT_REQUESTED");
        repository.updateDecision(candidate,state,entityId,name);
        try { repository.appendDecision(candidate,result,actor,request.reason(),key,hash); }
        catch (DuplicateKeyException ex) { throw new DomainException("IDEMPOTENCY_CONFLICT","Concurrent decision already used this key"); }
        return result;
    }
    private static String encode(String value) { return value==null ? "-1:" : value.length()+":"+value; }
}
