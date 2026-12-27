package com.platform.core.domain.provisioningprofile;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalMatchers.aryEq;

class QualifiedWorkloadConfigurationTest {
    @TempDir Path directory;
    final ProvisioningRuntimeSettings settings=new ProvisioningRuntimeSettings();
    final QualifiedWorkloadModelService models=mock(QualifiedWorkloadModelService.class);
    final QualifiedWorkloadConfiguration loader=new QualifiedWorkloadConfiguration(settings,models);
    @Test void emptyConfigurationCreatesNoProductionAuthority(){loader.run(null);verifyNoInteractions(models);}
    @Test void capturedBytesMustMatchIndependentlyConfiguredPinBeforeImport()throws Exception{
        byte[] accepted="independently qualified artifact".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Path file=directory.resolve("model.json");Files.write(file,accepted);
        String pin=QualifiedWorkloadModelService.sha(accepted);
        settings.setQualifiedArtifacts(List.of(new ProvisioningRuntimeSettings.QualifiedArtifact(file.toString(),pin,"review-reference")));
        loader.run(null);verify(models).importQualified(aryEq(accepted),eq(pin),eq("review-reference"));
    }
    @Test void substitutedBytesNeverReachImporter()throws Exception{
        byte[] accepted="accepted".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Path file=directory.resolve("model.json");Files.writeString(file,"substituted");
        settings.setQualifiedArtifacts(List.of(new ProvisioningRuntimeSettings.QualifiedArtifact(file.toString(),QualifiedWorkloadModelService.sha(accepted),"review-reference")));
        assertEquals("WORKLOAD_QUALIFICATION_INTEGRITY",assertThrows(DomainException.class,()->loader.run(null)).getCode());verifyNoInteractions(models);
    }
    @Test void missingFileOrUnpinnedInputCannotCreateAuthority(){
        for(var artifact:List.of(new ProvisioningRuntimeSettings.QualifiedArtifact(directory.resolve("missing").toString(),"a".repeat(64),"review"),new ProvisioningRuntimeSettings.QualifiedArtifact("relative.json","a".repeat(64),"review"),new ProvisioningRuntimeSettings.QualifiedArtifact(directory.resolve("file").toString(),null,"review"))){
            settings.setQualifiedArtifacts(List.of(artifact));assertThrows(DomainException.class,()->loader.run(null));
        }verifyNoInteractions(models);
    }
    @Test void oversizedArtifactIsRejectedBeforeImport()throws Exception{
        Path file=directory.resolve("large.json");Files.write(file,new byte[262145]);
        settings.setQualifiedArtifacts(List.of(new ProvisioningRuntimeSettings.QualifiedArtifact(file.toString(),"a".repeat(64),"review")));
        assertThrows(DomainException.class,()->loader.run(null));verifyNoInteractions(models);
    }
}
