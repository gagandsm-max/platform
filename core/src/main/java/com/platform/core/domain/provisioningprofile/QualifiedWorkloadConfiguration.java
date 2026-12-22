package com.platform.core.domain.provisioningprofile;

import com.platform.core.domain.DomainException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.io.IOException;
import java.nio.file.*;

/** Deployment-controlled, independently pinned calibration inputs. Empty configuration imports nothing. */
@Component
public class QualifiedWorkloadConfiguration implements ApplicationRunner {
    private final ProvisioningRuntimeSettings settings;
    private final QualifiedWorkloadModelService models;
    public QualifiedWorkloadConfiguration(ProvisioningRuntimeSettings settings,QualifiedWorkloadModelService models){
        this.settings=settings;this.models=models;
    }
    @Override @Transactional("transactionManager")
    public void run(ApplicationArguments arguments){
        for(var artifact:settings.getQualifiedArtifacts()){
            if(artifact==null||artifact.path()==null||artifact.sha256()==null||!artifact.sha256().matches("[0-9a-f]{64}")
                    ||artifact.approvalReference()==null||artifact.approvalReference().isBlank())throw invalid();
            Path path=Path.of(artifact.path());
            if(!path.isAbsolute())throw invalid();
            try(var stream=Files.newInputStream(path)){
                byte[] bytes=stream.readNBytes(262145);
                if(bytes.length==0||bytes.length>262144||!QualifiedWorkloadModelService.sha(bytes).equals(artifact.sha256()))throw invalid();
                // The importer re-verifies these same captured bytes before parsing or persistence.
                models.importQualified(bytes,artifact.sha256(),artifact.approvalReference());
            }catch(IOException|SecurityException failure){throw invalid();}
        }
    }
    private static DomainException invalid(){return new DomainException("WORKLOAD_QUALIFICATION_INTEGRITY","Pinned qualified workload configuration unavailable or changed");}
}
