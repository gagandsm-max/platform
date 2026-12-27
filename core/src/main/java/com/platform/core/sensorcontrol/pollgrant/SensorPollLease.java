package com.platform.core.sensorcontrol.pollgrant;
import java.time.Instant;
import java.util.UUID;
/** Durable Core-issued exclusive execution authority, distinct from a grant snapshot. */
public record SensorPollLease(UUID leaseId,UUID tenantId,String sensorId,UUID entityId,String monitorId,String protocol,
        UUID grantId,UUID ownerId,UUID token,long fence,Instant slotDue,Instant expiresAt,String status) {
    public boolean authorizes(UUID owner,UUID proof,Instant now) {
        return "HELD".equals(status)&&ownerId.equals(owner)&&token.equals(proof)&&!now.isBefore(slotDue)&&now.isBefore(expiresAt);
    }
    // Cancellation cannot prove the remote child stopped: retain exclusion until original expiry.
    public boolean excludesReplacement(Instant now){return "HELD".equals(status)||now.isBefore(expiresAt);}
    public String executionState(Instant now){return "HELD".equals(status)?(now.isBefore(expiresAt)?"ACTIVE":"EXPIRED_AWAITING_COMPLETION"):status;}
    public SensorPollLease withStatus(String state){return new SensorPollLease(leaseId,tenantId,sensorId,entityId,monitorId,protocol,grantId,ownerId,token,fence,slotDue,expiresAt,state);}
    @Override public String toString(){return "SensorPollLease["+leaseId+",fence="+fence+",status="+status+",proof=REDACTED]";}
}
