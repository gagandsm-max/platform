package com.platform.core.controller;
import com.platform.core.domain.credential.*;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.IngestionException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.security.cert.X509Certificate;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/sensor/credentials")
public class SensorCredentialController {
    private final SensorAuthorityResolver resolver;
    private final SensorCredentialResolutionService service;
    public SensorCredentialController(SensorAuthorityResolver resolver,SensorCredentialResolutionService service){this.resolver=resolver;this.service=service;}
    @PostMapping("/discovery:resolve") public ResponseEntity<?> discovery(@RequestBody SensorCredentialResolutionService.Request input,HttpServletRequest request) {
        Object attr=request.getAttribute("jakarta.servlet.request.X509Certificate");
        if(!(attr instanceof X509Certificate[] chain)||chain.length==0)
            return ResponseEntity.status(401).cacheControl(CacheControl.noStore()).body(Map.of("code","ERR_AUTH_CLIENT_CERT_REQUIRED"));
        try {return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Pragma","no-cache").body(service.resolveDiscovery(resolver.resolveAuthority(chain[0]),input));}
        catch(IngestionException ex){return ResponseEntity.status(ex.getStatus()).cacheControl(CacheControl.noStore()).body(Map.of("code",ex.getCode()));}
    }
}
