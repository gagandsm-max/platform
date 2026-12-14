package com.platform.core.api;
import com.platform.core.api.dto.DiscoveryDtos.CreateDiscoveryRequest;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.credential.CredentialProfileService;
import com.platform.core.domain.discovery.DiscoveryService;
import com.platform.core.sensorcontrol.DiscoveryPlacementService;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class DiscoveryCredentialContractTest {
 @Test void missingSnmpProfileFailsBeforePersistence(){
  var discovery=mock(DiscoveryService.class);var profiles=mock(CredentialProfileService.class);
  var controller=new DiscoveryController(discovery,mock(DiscoveryPlacementService.class),profiles);
  var input=new CreateDiscoveryRequest("scan",List.of("192.0.2.1"),List.of("SNMP"),null,null,null,161,1000,0,"key","actor");
  assertEquals("VALIDATION_FAILED",assertThrows(DomainException.class,()->controller.create(UUID.randomUUID(),input,"key","correlation")).getCode());
  verifyNoInteractions(discovery,profiles);
 }
}
