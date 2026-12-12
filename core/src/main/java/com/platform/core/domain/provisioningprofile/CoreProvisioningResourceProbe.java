package com.platform.core.domain.provisioningprofile;

import com.platform.core.domain.onboarding.ProvisioningAuthority;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.nio.file.*;
import java.io.IOException;
import java.sql.Timestamp;
import java.util.*;

/** Reads configured Core volumes only; profile/browser data cannot select arbitrary paths. */
@Service
public class CoreProvisioningResourceProbe {
    private final ProvisioningRuntimeSettings settings;
    private final ProvisioningResourceBudgetService budgets;
    private final NamedParameterJdbcTemplate jdbc;
    public CoreProvisioningResourceProbe(ProvisioningRuntimeSettings settings,ProvisioningResourceBudgetService budgets,NamedParameterJdbcTemplate jdbc){this.settings=settings;this.budgets=budgets;this.jdbc=jdbc;}
    public void refresh(UUID tenant,String sensor,MonitoringProfileService.ProfileSnapshot profile){
        String id=profile.definition().demand().coreResourceId();
        String configured=settings.getCoreVolumes().get(id);
        if(configured==null)throw blocked(ProvisioningAuthority.Requirement.CORE_STORAGE);
        try {
            Path path=Path.of(configured);
            if(!path.isAbsolute())throw blocked(ProvisioningAuthority.Requirement.CORE_STORAGE);
            path=path.toRealPath();
            Object device=Files.getAttribute(path,"unix:dev");
            // Prevent different logical IDs from reserving the same physical capacity twice.
            for(var entry:settings.getCoreVolumes().entrySet())if(!entry.getKey().equals(id)
                    && device.equals(Files.getAttribute(Path.of(entry.getValue()).toRealPath(),"unix:dev")))
                throw blocked(ProvisioningAuthority.Requirement.CORE_STORAGE);
            var store=Files.getFileStore(path);long total=store.getTotalSpace(),usable=store.getUsableSpace();
            if(total<=0||usable<0||usable>total)throw blocked(ProvisioningAuthority.Requirement.CORE_STORAGE);
            var now=jdbc.queryForObject("SELECT clock_timestamp()",Map.of(),Timestamp.class).toInstant();
            budgets.recordCoreStorage(id,total,total-usable,now,now.plus(settings.getObservationTtl()));
        }catch(IOException|UnsupportedOperationException|SecurityException failure){throw blocked(ProvisioningAuthority.Requirement.CORE_STORAGE);}
        for(var envelope:settings.getSensorEnvelopes())if(tenant.equals(envelope.tenantId())&&sensor.equals(envelope.sensorId())
                &&profile.definition().demand().costModelVersion().equals(envelope.modelVersion())){
            if(envelope.certificationReference()==null||!envelope.certificationReference().matches("sha256:[0-9a-f]{64}"))
                throw blocked(ProvisioningAuthority.Requirement.SENSOR_CAPACITY);
            budgets.configureSensorEnvelope(tenant,sensor,envelope.modelVersion(),envelope.capacity(),envelope.certificationReference(),envelope.validUntil());
        }
    }
    private static ProvisioningAuthority.Blocked blocked(ProvisioningAuthority.Requirement r){return new ProvisioningAuthority.Blocked(List.of(r));}
}
