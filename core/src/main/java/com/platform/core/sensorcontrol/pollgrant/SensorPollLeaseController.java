package com.platform.core.sensorcontrol.pollgrant;
import com.platform.core.ingestion.authority.*;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.domain.credential.RecurringCredentialResolutionService;
import com.platform.core.sensorcontrol.SensorControlException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.UUID;
@RestController @RequestMapping("/api/v1/sensor")
public class SensorPollLeaseController {
 private final SensorAuthorityResolver authority;private final SensorPollExecutionService execution;private final RecurringCredentialResolutionService credentials;
 public SensorPollLeaseController(SensorAuthorityResolver authority,SensorPollExecutionService execution,RecurringCredentialResolutionService credentials){this.authority=authority;this.execution=execution;this.credentials=credentials;}
 public record CredentialRequest(UUID grantId,UUID ownerId,UUID token){@Override public String toString(){return "CredentialRequest[REDACTED]";}}
 public record View(UUID leaseId,UUID grantId,UUID ownerId,UUID token,long fence,Instant slotDue,Instant expiresAt,Instant serverNow,String assignmentId,long assignmentGeneration,String planChecksum,UUID tenantId,String sensorId,UUID entityId,String protocol,String target,String status){@Override public String toString(){return "LeaseView[REDACTED]";}}
 @PostMapping("/poll-leases:claim") public ResponseEntity<?> claim(@RequestBody SensorPollExecutionService.Claim input,HttpServletRequest request){return response(()->{var a=resolve(request);var lease=execution.claim(a,input);return execution.view(a,lease.leaseId(),new SensorPollExecutionService.Proof(lease.ownerId(),lease.token()));});}
 @PostMapping("/poll-leases/{leaseId}:renew") public ResponseEntity<?> renew(@PathVariable UUID leaseId,@RequestBody SensorPollExecutionService.Proof proof,HttpServletRequest request){return response(()->{var a=resolve(request);execution.renew(a,leaseId,proof);return execution.view(a,leaseId,proof);});}
 @PostMapping("/poll-leases/{leaseId}:cancel") public ResponseEntity<?> cancel(@PathVariable UUID leaseId,@RequestBody SensorPollExecutionService.Proof proof,HttpServletRequest request){return response(()->{var row=execution.cancel(resolve(request),leaseId,proof);return java.util.Map.of("leaseId",row.leaseId(),"status",row.status(),"fence",row.fence());});}
 @PostMapping("/poll-leases/{leaseId}:credentials") public ResponseEntity<?> credentials(@PathVariable UUID leaseId,@RequestBody CredentialRequest input,HttpServletRequest request){return response(()->credentials.resolve(resolve(request),input.grantId(),leaseId,input.ownerId(),input.token()));}
 private ResolvedSensorAuthority resolve(HttpServletRequest r){Object raw=r.getAttribute("jakarta.servlet.request.X509Certificate");if(!(raw instanceof X509Certificate[] certs)||certs.length==0)throw new IngestionException(HttpStatus.UNAUTHORIZED,"ERR_AUTH_CLIENT_CERT_REQUIRED","Client certificate required");var a=authority.resolveAuthority(certs[0]);if(a==null)throw new SensorControlException("ERR_POLL_LEASE_UNAVAILABLE","Sensor authority unavailable");return a;}
 private ResponseEntity<?> response(java.util.function.Supplier<Object> operation){try{return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(operation.get());}catch(IngestionException ex){return ResponseEntity.status(ex.getStatus()).cacheControl(CacheControl.noStore()).body(java.util.Map.of("code",ex.getCode()));}catch(SensorControlException ex){return ResponseEntity.status("ERR_POLL_LEASE_BUSY".equals(ex.getCode())?HttpStatus.CONFLICT:HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).body(java.util.Map.of("code",ex.getCode()));}}
}
