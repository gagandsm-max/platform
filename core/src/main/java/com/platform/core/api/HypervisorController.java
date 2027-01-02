package com.platform.core.api;

import com.platform.core.domain.hypervisor.HypervisorService;
import com.platform.core.domain.hypervisor.HypervisorService.Item;
import com.platform.core.domain.hypervisor.HypervisorService.Settings;
import com.platform.core.domain.hypervisor.HypervisorService.Source;
import com.platform.core.security.http.PlatformSecurityContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Operator API for virtualization platforms. No response carries a credential secret. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class HypervisorController {

    private final HypervisorService hypervisors;

    public HypervisorController(HypervisorService hypervisors) {
        this.hypervisors = hypervisors;
    }

    @GetMapping("/hypervisor-sources")
    public List<Source> list(@PathVariable UUID tenantId) {
        return hypervisors.list(tenantId);
    }

    @PutMapping("/entities/{entityId}/hypervisor-source")
    public Source configure(@PathVariable UUID tenantId, @PathVariable UUID entityId,
                            @RequestBody Settings settings) {
        return hypervisors.configure(tenantId, entityId, settings,
                PlatformSecurityContext.requirePrincipal().subjectId());
    }

    @GetMapping("/entities/{entityId}/hypervisor-objects")
    public List<Item> objects(@PathVariable UUID tenantId, @PathVariable UUID entityId) {
        return hypervisors.objects(tenantId, entityId);
    }
}
