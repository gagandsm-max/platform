package com.platform.core.sensorcontrol.pollgrant;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
class SensorPollLeaseTest {
 static final Instant NOW=Instant.parse("2026-12-07T12:00:00Z");
 static final UUID OWNER=UUID.randomUUID(),TOKEN=UUID.randomUUID();
 SensorPollLease lease(){return new SensorPollLease(UUID.randomUUID(),UUID.randomUUID(),"sensor-1",UUID.randomUUID(),"monitor","ICMP",UUID.randomUUID(),OWNER,TOKEN,3,NOW,NOW.plusSeconds(10),"HELD");}
 @Test void ownerProofAndExpiryAreBothRequired(){var x=lease();assertTrue(x.authorizes(OWNER,TOKEN,NOW));assertFalse(x.authorizes(UUID.randomUUID(),TOKEN,NOW));assertFalse(x.authorizes(OWNER,UUID.randomUUID(),NOW));assertFalse(x.authorizes(OWNER,TOKEN,x.expiresAt()));}
 @Test void terminalLeaseCannotAuthorizeButRetainsExclusionUntilExpiry(){var x=lease();var canceled=x.withStatus("CANCELLED");assertFalse(canceled.authorizes(OWNER,TOKEN,NOW));assertTrue(canceled.excludesReplacement(NOW));assertFalse(canceled.excludesReplacement(x.expiresAt()));}
 @Test void expiredAuthorityIsDistinctFromUnresolvedCustody(){var x=lease();assertFalse(x.authorizes(OWNER,TOKEN,x.expiresAt()));assertTrue(x.excludesReplacement(x.expiresAt()));assertEquals("EXPIRED_AWAITING_COMPLETION",x.executionState(x.expiresAt()));}
 @Test void leaseDiagnosticsNeverExposeToken(){assertFalse(lease().toString().contains(TOKEN.toString()));}
}
