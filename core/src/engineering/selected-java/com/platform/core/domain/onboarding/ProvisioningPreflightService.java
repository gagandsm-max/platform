package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import com.platform.core.persistence.OnboardingRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;

/** Governed approval remains distinct from actual activation. Unknown authority is durable denial. */
@Service
public class ProvisioningPreflightService {
    public record Request(long expectedRevision,String reason,ProvisioningAuthority.Selection selection) {}
    public record Result(UUID requestId,UUID candidateId,long candidateRevision,String state,List<String> blockers) {
        public Result {blockers=List.copyOf(blockers);}
    }
    private final OnboardingRepository onboarding;
    private final ProvisioningRepository repository;
    private final ObjectProvider<ProvisioningAuthority> authorities;
    private final com.platform.core.domain.provisioningprofile.EngineeringWorkloadCapacityAuthority capacityContext;
    public ProvisioningPreflightService(OnboardingRepository onboarding,ProvisioningRepository repository,ObjectProvider<ProvisioningAuthority> authorities,com.platform.core.domain.provisioningprofile.EngineeringWorkloadCapacityAuthority capacityContext){this.capacityContext=capacityContext;this.onboarding=onboarding;this.repository=repository;this.authorities=authorities;}
    @Transactional("transactionManager")
    public Result activate(UUID tenant,UUID id,Request input,String key,String actor) {
        if(input==null||input.expectedRevision()<1||input.reason()==null||input.reason().isBlank()||input.reason().length()>1000||input.selection()==null||input.selection().profileId()==null||input.selection().profileVersion()<1||input.selection().sensorId()==null||input.selection().sensorId().isBlank()||input.selection().sensorId().length()>128||key==null||key.isBlank()||key.length()>128||actor==null||actor.isBlank()||actor.length()>256)
            throw new DomainException("VALIDATION_FAILED","Provisioning identity, selection, reason and idempotency key are required");
        if(!input.selection().sensorId().matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}"))
            throw new DomainException("VALIDATION_FAILED","Invalid Sensor identity");
        if(input.selection().credentialProfileRef()!=null)
            com.platform.core.domain.credential.CredentialProfileService.parseReference(input.selection().credentialProfileRef());
        com.platform.core.domain.discovery.DiscoveryLimits.validateNoSecrets(input.reason());
        String hash=repository.hash(id,input);
        var authority=authorities.getIfUnique();
        if(authority!=null)authority.beforeTenantLock();
        capacityContext.beforeTenantLock(tenant);
        onboarding.lockTenant(tenant);
        var previous=repository.find(tenant,key);
        if(previous.isPresent()){
            if(!hash.equals(previous.get().hash()))throw new DomainException("IDEMPOTENCY_CONFLICT","Provisioning key already names different input");
            return previous.get().result();
        }
        var candidate=onboarding.find(tenant,id,true).orElseThrow(()->new DomainException("RESOURCE_NOT_FOUND","Candidate not found"));
        if(candidate.revision()!=input.expectedRevision())throw new DomainException("STALE_VERSION","Candidate changed before preflight");
        if(!"PROVISIONING".equals(candidate.lifecycleState())||candidate.entityId()==null||!"NONE".equals(candidate.identityConflictState()))
            throw new DomainException("INVALID_STATE_TRANSITION","Approved conflict-free candidate with provisioned inventory is required");
        var blockers=new ArrayList<String>();
        ProvisioningAuthority.Reservation reservation=null;
        if(authority==null)blockers.add("PROVISIONING_AUTHORITY_UNAVAILABLE");
        else {
            try {
                reservation=authority.inspect(candidate,input.selection());
                blockers.addAll(validateReservation(candidate,input.selection(),reservation,repository.now()));
            } catch(ProvisioningAuthority.Blocked unavailable) {
                blockers.addAll(unavailable.blockerCodes());
            }
        }
        UUID request=UUID.randomUUID();
        if(blockers.isEmpty()) {
            repository.stageEntity(candidate);
            authority.install(candidate,input.selection(),reservation);
            // Revalidate freshness after installation before changing lifecycle state.
            if(!validateReservation(candidate,input.selection(),reservation,repository.now()).isEmpty())
                throw new DomainException("PREFLIGHT_AUTHORITY_EXPIRED","Provisioning authority expired during installation");
            repository.activate(candidate,input.selection(),reservation);
        }
        var result=new Result(request,id,candidate.revision()+(blockers.isEmpty()?1:0),blockers.isEmpty()?"ACTIVE":"PREFLIGHT",blockers);
        repository.save(tenant,candidate,input,key,hash,actor,result,reservation);
        return result;
    }
    static List<String> validateReservation(OnboardingCandidate candidate,ProvisioningAuthority.Selection selection,ProvisioningAuthority.Reservation reservation,Instant now){
        var blockers=new ArrayList<String>();
        if(reservation==null||!candidate.tenantId().equals(reservation.tenantId())||!candidate.entityId().equals(reservation.entityId())||!selection.sensorId().equals(reservation.sensorId())||reservation.generation()<1||reservation.generation()>9007199254740991L)return List.of("PROVISIONING_AUTHORITY_INCONSISTENT");
        for(var required:ProvisioningAuthority.Requirement.values()) {
            long matches=reservation.evidence().stream().filter(e->e!=null&&required==e.requirement()&&candidate.tenantId().equals(e.tenantId())&&candidate.entityId().equals(e.entityId())&&e.reference()!=null&&!e.reference().isBlank()&&e.reference().length()<=512&&e.validUntil()!=null&&e.validUntil().isAfter(now)).count();
            if(matches!=1)blockers.add("PREFLIGHT_"+required.name()+"_UNVERIFIED");
        }
        return List.copyOf(blockers);
    }
}
