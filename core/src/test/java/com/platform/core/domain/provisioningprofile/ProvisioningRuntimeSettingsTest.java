package com.platform.core.domain.provisioningprofile;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class ProvisioningRuntimeSettingsTest {
    @Test void defaultsCreateNoPhysicalCapacityOrCertifiedEnvelope(){var config=new ProvisioningRuntimeSettings();assertTrue(config.getCoreVolumes().isEmpty());assertTrue(config.getSensorEnvelopes().isEmpty());}
    @Test void invalidOrUnboundedObservationValidityIsRejected(){var config=new ProvisioningRuntimeSettings();for(var ttl:List.of(Duration.ZERO,Duration.ofSeconds(-1),Duration.ofHours(2)))assertThrows(IllegalArgumentException.class,()->config.setObservationTtl(ttl));assertThrows(IllegalArgumentException.class,()->config.setObservationTtl(null));}
    @Test void callerCannotMutateTheConfiguredVolumeMap(){var input=new HashMap<String,String>();input.put("core-data","/configured/path");var config=new ProvisioningRuntimeSettings();config.setCoreVolumes(input);input.put("browser-selected","/untrusted/path");assertFalse(config.getCoreVolumes().containsKey("browser-selected"));assertThrows(UnsupportedOperationException.class,()->config.getCoreVolumes().put("arbitrary","/tmp"));}
}
