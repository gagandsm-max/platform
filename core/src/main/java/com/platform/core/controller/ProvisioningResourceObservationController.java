package com.platform.core.controller;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.provisioningprofile.ProvisioningResourceBudgetService;
import com.platform.core.domain.provisioningprofile.QualifiedWorkloadModelService.SchedulerObservation;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.IngestionException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.math.BigDecimal;
import java.security.cert.X509Certificate;
import java.util.Map;

/** Only actual enrolled mTLS Sensor authority may report its measured resource occupancy. */
@RestController
@RequestMapping("/api/v1/sensor/provisioning/resource-observations")
public class ProvisioningResourceObservationController {
    public record Observation(String kind,String resourceId,Long totalBytes,Long usedBytes,String modelVersion,
                              BigDecimal usedUnits,Instant observedAt,Instant validUntil,
                              Long recurringGeneration,String recurringChecksum,Long controlGeneration,
                              String controlChecksum,SchedulerObservation scheduler) {
        /** Legacy storage wire compatibility; raw execution units are deliberately refused. */
        public Observation(String kind,String resourceId,Long totalBytes,Long usedBytes,String modelVersion,
                           BigDecimal usedUnits,Instant observedAt,Instant validUntil){
            this(kind,resourceId,totalBytes,usedBytes,modelVersion,usedUnits,observedAt,validUntil,null,null,null,null,null);
        }
    }
    private final SensorAuthorityResolver resolver;
    private final ProvisioningResourceBudgetService budgets;
    public ProvisioningResourceObservationController(SensorAuthorityResolver resolver,ProvisioningResourceBudgetService budgets){this.resolver=resolver;this.budgets=budgets;}
    @PostMapping @Transactional("transactionManager")
    public ResponseEntity<?> record(@RequestBody Observation input,HttpServletRequest request){
        Object raw=request.getAttribute("jakarta.servlet.request.X509Certificate");
        if(!(raw instanceof X509Certificate[] chain)||chain.length==0)
            return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).body(Map.of("code","ERR_AUTH_CLIENT_CERT_REQUIRED"));
        if(input==null)throw new DomainException("VALIDATION_FAILED","Measured observation required");
        try {
            var authority=resolver.resolveAuthority(chain[0]);
            if("SENSOR_STORAGE".equals(input.kind())){
                if(input.totalBytes()==null||input.usedBytes()==null||input.modelVersion()!=null||input.usedUnits()!=null
                        ||input.recurringGeneration()!=null||input.recurringChecksum()!=null||input.controlGeneration()!=null
                        ||input.controlChecksum()!=null||input.scheduler()!=null)
                    throw new DomainException("VALIDATION_FAILED","Storage observation requires only measured byte totals");
                budgets.recordSensorStorage(authority,input.resourceId(),input.totalBytes(),input.usedBytes(),input.observedAt(),input.validUntil());
            }else if("SENSOR_CAPACITY".equals(input.kind())){
                if(input.totalBytes()!=null||input.usedBytes()!=null||input.usedUnits()!=null||input.resourceId()!=null
                        ||input.modelVersion()==null||input.recurringGeneration()==null||input.recurringChecksum()==null
                        ||input.controlGeneration()==null||input.controlChecksum()==null||input.scheduler()==null)
                    throw new DomainException("VALIDATION_FAILED","Execution observation cannot supply its own envelope");
                budgets.recordMeasuredSensorCapacity(authority,input.modelVersion(),input.recurringGeneration(),input.recurringChecksum(),
                        input.controlGeneration(),input.controlChecksum(),input.scheduler(),input.observedAt(),input.validUntil());
            }else throw new DomainException("VALIDATION_FAILED","Unsupported resource observation kind");
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        }catch(IngestionException error){return ResponseEntity.status(error.getStatus()).cacheControl(CacheControl.noStore()).body(Map.of("code",error.getCode()));}
    }
}
