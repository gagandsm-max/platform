package com.platform.core.domain.onboarding;

import com.fasterxml.jackson.databind.*;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.onboarding.AsyncBulkOnboardingService.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AsyncBulkOnboardingServiceTest {
    Request request(List<Candidate> items,String decision,Enrichment enrichment){return new Request(items,decision,"Explicit review",enrichment);}
    @Test void typedDisplayNameUsesExistingDecisionContractWithoutActivation(){var input=AsyncBulkOnboardingService.normalize(request(List.of(new Candidate(UUID.randomUUID(),4)),"APPROVE",new Enrichment("Reviewed switch")));assertEquals("Reviewed switch",input.items().getFirst().decision().displayName());assertEquals(4,input.items().getFirst().decision().expectedRevision());assertNull(input.items().getFirst().activation());}
    @Test void arbitraryEnrichmentCannotSilentlyEnterReceiptEvenWithLenientMapper(){var mapper=new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);assertThrows(Exception.class,()->mapper.readValue("{\"monitoring_profile_ref\":\"invented\"}",Enrichment.class));}
    @Test void bulkReopenCannotExpandAdmittedAuthority(){assertThrows(DomainException.class,()->AsyncBulkOnboardingService.normalize(request(List.of(new Candidate(UUID.randomUUID(),1)),"REOPEN",null)));}
    @Test void duplicateCandidateAndStaleRevisionAreRejectedBeforeAdmission(){UUID id=UUID.randomUUID();assertThrows(DomainException.class,()->AsyncBulkOnboardingService.normalize(request(List.of(new Candidate(id,1),new Candidate(id,2)),"REJECT",null)));assertThrows(DomainException.class,()->AsyncBulkOnboardingService.normalize(request(List.of(new Candidate(id,0)),"REJECT",null)));}
    @Test void noCandidateAndOversizedBatchCannotCreateJob(){assertThrows(DomainException.class,()->AsyncBulkOnboardingService.normalize(request(List.of(),"REJECT",null)));var items=new ArrayList<Candidate>();for(int i=0;i<201;i++)items.add(new Candidate(UUID.randomUUID(),1));assertThrows(DomainException.class,()->AsyncBulkOnboardingService.normalize(request(items,"REJECT",null)));}
    @Test void secretEnrichmentIsRejected(){assertThrows(DomainException.class,()->AsyncBulkOnboardingService.normalize(request(List.of(new Candidate(UUID.randomUUID(),1)),"REJECT",new Enrichment("password=canary"))));}
    @Test void executorFlagRejectsBooleanAliasesThatDoNotEnableScheduledBean(){
        // Spring's general Boolean converter accepts yes/on/1, but ConditionalOnProperty
        // havingValue=true does not. Admission must never accept that mismatch.
        for(String alias:List.of("yes","on","1"," true ","false ",""))assertThrows(IllegalArgumentException.class,()->AsyncBulkOnboardingService.strictEnabled(alias));
    }
    @Test void executorFlagMatchesTheActualSchedulerCondition(){
        String required=AsyncBulkOnboardingScheduler.class.getAnnotation(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class).havingValue();
        for(String value:List.of("true","TRUE","false","FALSE"))assertEquals(required.equalsIgnoreCase(value),AsyncBulkOnboardingService.strictEnabled(value));
    }

}
