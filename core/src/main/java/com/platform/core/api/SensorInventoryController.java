package com.platform.core.api;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.sensorcontrol.SensorControlRepository;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
/** Tenant inventory selectors, independent of execution admission or credential disclosure. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/sensors")
public class SensorInventoryController {
    private final SensorControlRepository sensors;
    private final TenantService tenants;
    public SensorInventoryController(SensorControlRepository sensors,TenantService tenants){this.sensors=sensors;this.tenants=tenants;}
    public record SensorSummary(String sensorId,UUID tenantId,UUID siteId,String role,String status,String capabilityState) {}
    @GetMapping public PageResult<SensorSummary> list(@PathVariable UUID tenantId,@RequestParam(defaultValue="1") int page,@RequestParam(required=false) Integer limit) {
        if(page<1)throw new DomainException("VALIDATION_FAILED","page must be positive");
        int size=PageResult.normalizeLimit(limit);tenants.requireExists(tenantId);
        var items=sensors.listPrincipalsByTenant(tenantId,size,(long)(page-1)*size).stream().map(p->new SensorSummary(p.sensorId(),p.tenantId(),p.siteId(),p.role().name(),p.status().name(),"NOT_REPORTED")).toList();
        long total=sensors.countPrincipalsByTenant(tenantId);
        return new PageResult<>(items,page,size,total,(long)page*size<total);
    }
}
