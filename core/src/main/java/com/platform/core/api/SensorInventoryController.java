package com.platform.core.api;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.sensorcontrol.SensorCapability;
import com.platform.core.sensorcontrol.SensorPrincipal;
import java.util.List;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
/** Tenant inventory selectors, independent of execution admission or credential disclosure. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/sensors")
public class SensorInventoryController {
    private final SensorControlRepository sensors;
    private final TenantService tenants;
    public SensorInventoryController(SensorControlRepository sensors,TenantService tenants){this.sensors=sensors;this.tenants=tenants;}
    public record SensorSummary(String sensorId,UUID tenantId,UUID siteId,String role,String status,String capabilityState,List<String> roleCapabilities,boolean executionCapabilityVerified) {}
    @GetMapping public PageResult<SensorSummary> list(@PathVariable UUID tenantId,@RequestParam(defaultValue="1") int page,@RequestParam(required=false) Integer limit) {
        if(page<1)throw new DomainException("VALIDATION_FAILED","page must be positive");
        int size=PageResult.normalizeLimit(limit);tenants.requireExists(tenantId);
        var items=sensors.listPrincipalsByTenant(tenantId,size,(long)(page-1)*size).stream().map(SensorInventoryController::summary).toList();
        long total=sensors.countPrincipalsByTenant(tenantId);
        return new PageResult<>(items,page,size,total,(long)page*size<total);
    }
    @GetMapping("/{sensorId}") public SensorSummary get(@PathVariable UUID tenantId,@PathVariable String sensorId) {
        if(sensorId==null || !sensorId.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}"))
            throw new DomainException("VALIDATION_FAILED","Invalid Sensor identity");
        tenants.requireExists(tenantId);
        return sensors.findPrincipalByTenantAndId(tenantId,sensorId).map(SensorInventoryController::summary)
                .orElseThrow(()->new DomainException("SENSOR_NOT_FOUND","Sensor not found"));
    }
    private static SensorSummary summary(SensorPrincipal p) {
        // Role is enrolled control-plane compatibility, not a runtime probe or a licence.
        var compatible=SensorCapability.capabilitiesForRole(p.role()).stream().map(Enum::name).sorted().toList();
        return new SensorSummary(p.sensorId(),p.tenantId(),p.siteId(),p.role().name(),p.status().name(),"NOT_REPORTED",compatible,false);
    }
}
