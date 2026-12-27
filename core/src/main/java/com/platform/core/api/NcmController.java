package com.platform.core.api;

import com.platform.core.domain.ncm.NcmModels.DeviceStatusPage;
import com.platform.core.domain.ncm.NcmModels.ConfigVersion;
import com.platform.core.domain.ncm.NcmModels.CredentialProfile;
import com.platform.core.domain.ncm.NcmModels.Device;
import com.platform.core.domain.ncm.NcmModels.Job;
import com.platform.core.domain.ncm.NcmService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** NCM v1 operator API. No response carries a credential secret; configuration text is redacted. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
public class NcmController {

    private final NcmService ncm;

    public NcmController(NcmService ncm) {
        this.ncm = ncm;
    }

    public record CreateProfileRequest(String displayName, String username, String authKind, String secret) {
        @Override
        public String toString() {
            return "CreateProfileRequest[secret omitted]";
        }
    }

    public record ConfigureDeviceRequest(String vendor, Integer sshPort, UUID credentialProfileId, String sensorId,
                                         Integer intervalSeconds, String hostKeyPolicy, String hostKeySha256,
                                         Boolean enabled) {
    }

    public record BackupRequest(UUID entityId, String reason) {
    }

    @PostMapping("/credential-profiles")
    public ResponseEntity<CredentialProfile> createProfile(@PathVariable UUID tenantId,
                                                           @RequestBody CreateProfileRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ncm.createProfile(tenantId, request.displayName(),
                request.username(), request.authKind(), request.secret()));
    }

    @GetMapping("/credential-profiles")
    public List<CredentialProfile> listProfiles(@PathVariable UUID tenantId) {
        return ncm.listProfiles(tenantId);
    }

    @PutMapping("/entities/{entityId}/ncm")
    public Device configure(@PathVariable UUID tenantId, @PathVariable UUID entityId,
                            @RequestBody ConfigureDeviceRequest request) {
        return ncm.configureDevice(tenantId, entityId, request.vendor(), request.sshPort(),
                request.credentialProfileId(), request.sensorId(), request.intervalSeconds(),
                request.hostKeyPolicy(), request.hostKeySha256(), request.enabled());
    }

    @GetMapping("/entities/{entityId}/ncm")
    public Device device(@PathVariable UUID tenantId, @PathVariable UUID entityId) {
        return ncm.getDevice(tenantId, entityId);
    }

    @GetMapping("/ncm/devices")
    public DeviceStatusPage devices(@PathVariable UUID tenantId,
                                    @RequestParam(name = "page", defaultValue = "1") int page,
                                    @RequestParam(name = "limit", defaultValue = "50") int limit) {
        return ncm.listDeviceStatus(tenantId, page, limit);
    }

    @PostMapping("/ncm/jobs")
    public ResponseEntity<Map<String, Object>> backup(@PathVariable UUID tenantId,
                                                      @RequestBody BackupRequest request) {
        UUID jobId = ncm.requestBackup(tenantId, request.entityId(), request.reason());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("jobId", jobId));
    }

    @GetMapping("/ncm/jobs")
    public List<Job> jobs(@PathVariable UUID tenantId) {
        return ncm.listJobs(tenantId);
    }

    @GetMapping("/ncm/changes")
    public List<ConfigVersion> changes(@PathVariable UUID tenantId) {
        return ncm.listChanges(tenantId);
    }

    @GetMapping("/entities/{entityId}/configs")
    public List<ConfigVersion> versions(@PathVariable UUID tenantId, @PathVariable UUID entityId) {
        return ncm.listVersions(tenantId, entityId);
    }

    @GetMapping("/entities/{entityId}/configs/{versionId}")
    public ResponseEntity<NcmService.VersionContent> content(@PathVariable UUID tenantId,
                                                             @PathVariable UUID entityId,
                                                             @PathVariable UUID versionId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ncm.getContent(tenantId, entityId, versionId));
    }

    @GetMapping("/ncm/diffs")
    public ResponseEntity<Map<String, Object>> diff(@PathVariable UUID tenantId, @RequestParam("from") UUID from,
                                                    @RequestParam("to") UUID to) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("from", from, "to", to, "unifiedDiff", ncm.diff(tenantId, from, to)));
    }
}
