package com.platform.core.domain.provisioningprofile;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import java.time.*;
import java.math.BigDecimal;
import java.util.*;

/** Trusted deployment configuration only. Empty defaults never create a capacity entitlement. */
@Component
@ConfigurationProperties(prefix="platform.provisioning")
public class ProvisioningRuntimeSettings {
    private Map<String,String> coreVolumes=new HashMap<>();
    private Duration observationTtl=Duration.ofSeconds(30);
    private List<SensorEnvelope> sensorEnvelopes=new ArrayList<>();
    private List<QualifiedArtifact> qualifiedArtifacts=new ArrayList<>();
    public record QualifiedArtifact(String path,String sha256,String approvalReference) {}
    public List<QualifiedArtifact> getQualifiedArtifacts(){return qualifiedArtifacts;}
    public void setQualifiedArtifacts(List<QualifiedArtifact> values){qualifiedArtifacts=List.copyOf(values);}
    public record SensorEnvelope(UUID tenantId,String sensorId,String modelVersion,BigDecimal capacity,String certificationReference,Instant validUntil) {}
    public Map<String,String> getCoreVolumes(){return coreVolumes;}
    public void setCoreVolumes(Map<String,String> values){coreVolumes=Map.copyOf(values);}
    public Duration getObservationTtl(){return observationTtl;}
    public void setObservationTtl(Duration value){if(value==null||value.isNegative()||value.isZero()||value.compareTo(Duration.ofHours(1))>0)throw new IllegalArgumentException("Bounded observation validity required");observationTtl=value;}
    public List<SensorEnvelope> getSensorEnvelopes(){return sensorEnvelopes;}
    public void setSensorEnvelopes(List<SensorEnvelope> values){sensorEnvelopes=List.copyOf(values);}
}
