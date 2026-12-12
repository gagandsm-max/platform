package com.platform.core.sensorcontrol.pollgrant;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.sensorcontrol.SensorControlException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.security.cert.X509Certificate;
import java.util.*;
/** Machine-only bound eligibility view. Does not claim a process slot or admit execution. */
@RestController @RequestMapping("/api/v1/sensor/poll-grants")
public class SensorPollGrantController {
 private final SensorAuthorityResolver authority;
 private final SensorBoundPollGrantService grants;
 public SensorPollGrantController(SensorAuthorityResolver authority,SensorBoundPollGrantService grants) {this.authority=authority;this.grants=grants;}
 @GetMapping("/{grantId}") public ResponseEntity<?> get(@PathVariable UUID grantId,HttpServletRequest request) {
  Object raw=request.getAttribute("jakarta.servlet.request.X509Certificate");
  if(!(raw instanceof X509Certificate[] certs)||certs.length==0)
   return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code","ERR_AUTH_CLIENT_CERT_REQUIRED"));
  try {
   var resolved=authority.resolveAuthority(certs[0]);
   if(resolved==null) return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code","ERR_SENSOR_AUTHORITY_UNAVAILABLE"));
   var bound=grants.requireBoundGrant(resolved,grantId);var grant=bound.grant();
   Map<String,Object> out=new LinkedHashMap<>();
   out.put("grantId",grant.grantId());out.put("tenantId",grant.tenantId());out.put("sensorId",grant.sensorId());
   out.put("entityId",grant.entityId());out.put("endpointId",grant.endpointId());out.put("protocol",grant.protocol());
   out.put("grantGeneration",grant.grantGeneration());out.put("assignmentId",bound.assignment().assignmentId());
   out.put("assignmentGeneration",grant.assignmentGeneration());out.put("planChecksum",bound.planChecksum());
   out.put("incarnationId",bound.incarnation().incarnationId());out.put("incarnationGeneration",bound.incarnation().incarnationGeneration());
   out.put("target",grant.issuedAddress());out.put("windowStart",grant.windowStart());out.put("windowEnd",grant.windowEnd());
   out.put("executionAdmissionAuthorized",false);
   return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(out);
  } catch(IngestionException ex) {
   return ResponseEntity.status(ex.getStatus()).body(Map.of("code",ex.getCode()));
  } catch(SensorControlException ex) {
   if(!"ERR_BOUND_POLL_GRANT_UNAVAILABLE".equals(ex.getCode())) throw ex;
   return ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).body(Map.of("code","RESOURCE_NOT_FOUND"));
  }
 }
}
