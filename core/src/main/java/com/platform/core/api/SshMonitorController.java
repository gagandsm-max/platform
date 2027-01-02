package com.platform.core.api;

import com.platform.core.domain.sshmonitor.SshMonitorService;
import com.platform.core.domain.sshmonitor.SshMonitorService.Monitor;
import com.platform.core.domain.sshmonitor.SshMonitorService.Settings;
import com.platform.core.security.http.PlatformSecurityContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Operator API for agentless SSH monitoring. No response carries a credential secret. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class SshMonitorController {

    private final SshMonitorService monitors;

    public SshMonitorController(SshMonitorService monitors) {
        this.monitors = monitors;
    }

    @GetMapping("/ssh-monitors")
    public List<Monitor> list(@PathVariable UUID tenantId) {
        return monitors.list(tenantId);
    }

    @PutMapping("/entities/{entityId}/ssh-monitor")
    public Monitor configure(@PathVariable UUID tenantId, @PathVariable UUID entityId,
                             @RequestBody Settings settings) {
        return monitors.configure(tenantId, entityId, settings,
                PlatformSecurityContext.requirePrincipal().subjectId());
    }
}
