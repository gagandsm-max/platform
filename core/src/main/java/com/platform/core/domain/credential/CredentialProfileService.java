package com.platform.core.domain.credential;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.security.authorization.*;
import com.platform.core.sensorcontrol.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

/** USE, EDIT and REVEAL remain separate. No ordinary API reveals reusable material. */
@Service
public class CredentialProfileService {
    private final CredentialProfileRepository repository;
    private final CredentialCipher cipher;
    private final SensorControlRepository sensors;
    private final ObjectMapper json;
    private final AuthorizationEvaluator authorization=new AuthorizationEvaluator();
    public CredentialProfileService(CredentialProfileRepository repository,CredentialCipher cipher,
            SensorControlRepository sensors,ObjectMapper json) {
        this.repository=repository;this.cipher=cipher;this.sensors=sensors;this.json=json;
    }
    public record Write(String displayName,Set<String> allowedSensorIds,SnmpCredentialMaterial material) {
        @Override public String toString(){return "CredentialWrite[REDACTED]";}
    }
    public void authorize(PrincipalContext actor,UUID tenant,UUID profile,Permission permission) {
        if (!authorization.authorize(actor,new AuthorizationRequest(tenant,permission,ResourceType.CREDENTIAL,profile)).allowed())
            throw new DomainException("CREDENTIAL_ACCESS_DENIED","Credential operation is not authorized");
    }
    public List<CredentialProfile> list(PrincipalContext actor,UUID tenant,int limit,int offset) {
        authorize(actor,tenant,null,PlatformPermissions.CREDENTIAL_USE);
        if(limit<1||limit>100||offset<0||offset>100000) invalid();
        return repository.list(tenant,limit,offset);
    }
    public CredentialProfile get(PrincipalContext actor,UUID tenant,UUID id) {
        authorize(actor,tenant,id,PlatformPermissions.CREDENTIAL_USE);return activeSnapshot(tenant,id,CredentialProfileRepository.Lock.NONE).profile();
    }
    @Transactional("transactionManager")
    public CredentialProfile create(PrincipalContext actor,UUID tenant,Write input) {
        authorize(actor,tenant,null,PlatformPermissions.CREDENTIAL_EDIT);validate(tenant,input);
        UUID id=UUID.randomUUID();Instant now=Instant.now();
        CredentialProfile profile=new CredentialProfile(id,tenant,"SNMP",input.displayName(),"ACTIVE",1,
            input.allowedSensorIds(),input.material().publicParameters(),actor.subjectId(),now);
        repository.create(profile,UUID.randomUUID(),seal(profile,input.material()));
        repository.audit(profile,"CREATE",actor.subjectId(),id.toString(),now);return profile;
    }
    @Transactional("transactionManager")
    public CredentialProfile rotate(PrincipalContext actor,UUID tenant,UUID id,long expected,Write input) {
        authorize(actor,tenant,id,PlatformPermissions.CREDENTIAL_EDIT);validate(tenant,input);
        var old=activeSnapshot(tenant,id,CredentialProfileRepository.Lock.UPDATE).profile();match(old,expected);
        var next=new CredentialProfile(id,tenant,"SNMP",input.displayName(),"ACTIVE",Math.addExact(old.revision(),1),
            input.allowedSensorIds(),input.material().publicParameters(),old.createdBy(),Instant.now());
        if(!repository.rotate(old,next,UUID.randomUUID(),seal(next,input.material()))) conflict();
        repository.audit(next,"ROTATE",actor.subjectId(),id.toString(),next.updatedAt());return next;
    }
    @Transactional("transactionManager")
    public CredentialProfile revoke(PrincipalContext actor,UUID tenant,UUID id,long expected) {
        authorize(actor,tenant,id,PlatformPermissions.CREDENTIAL_EDIT);
        var old=activeSnapshot(tenant,id,CredentialProfileRepository.Lock.UPDATE).profile();match(old,expected);
        var next=new CredentialProfile(id,tenant,old.type(),old.displayName(),"REVOKED",Math.addExact(old.revision(),1),
            old.allowedSensorIds(),old.nonsecretParameters(),old.createdBy(),Instant.now());
        if(!repository.revoke(old,next)) conflict();
        repository.audit(next,"REVOKE",actor.subjectId(),id.toString(),next.updatedAt());return next;
    }
    public void authorizeReferenceForUse(PrincipalContext actor,UUID tenant,String ref) {
        UUID id=parseReference(ref);authorize(actor,tenant,id,PlatformPermissions.CREDENTIAL_USE);
        activeSnapshot(tenant,id,CredentialProfileRepository.Lock.NONE);
    }
    public boolean sensorAllowed(UUID tenant,String ref,String sensor) {
        return activeSnapshot(tenant,parseReference(ref),CredentialProfileRepository.Lock.NONE).profile().allowedSensorIds().contains(sensor);
    }
    CredentialProfileRepository.Snapshot activeSnapshot(UUID tenant,UUID id,CredentialProfileRepository.Lock lock) {
        var snapshot=repository.find(tenant,id,lock).orElseThrow(CredentialProfileService::denied);
        if(!"ACTIVE".equals(snapshot.profile().status())) throw denied();return snapshot;
    }
    SnmpCredentialMaterial unseal(CredentialProfileRepository.Snapshot snapshot) {
        byte[] bytes=cipher.decrypt(snapshot.profile().tenantId(),snapshot.profile().profileId(),snapshot.secretRevision(),snapshot.sealed());
        try {var material=json.readValue(bytes,SnmpCredentialMaterial.class);material.validate();return material;}
        catch(Exception ex){throw new DomainException("CREDENTIAL_STORE_UNAVAILABLE","Credential integrity verification failed");}
        finally{Arrays.fill(bytes,(byte)0);}
    }
    private CredentialCipher.Sealed seal(CredentialProfile profile,SnmpCredentialMaterial material) {
        byte[] bytes=null;
        try {bytes=json.writeValueAsBytes(material);return cipher.encrypt(profile.tenantId(),profile.profileId(),profile.revision(),bytes);}
        catch(com.fasterxml.jackson.core.JsonProcessingException ex){throw new DomainException("CREDENTIAL_STORE_UNAVAILABLE","Credential encoding failed");}
        finally{if(bytes!=null)Arrays.fill(bytes,(byte)0);}
    }
    private void validate(UUID tenant,Write input) {
        if(input==null||input.displayName()==null||input.displayName().isBlank()||input.displayName().length()>255
                ||input.displayName().chars().anyMatch(c->c<32)||input.material()==null||input.allowedSensorIds()==null
                ||input.allowedSensorIds().isEmpty()||input.allowedSensorIds().size()>256||input.allowedSensorIds().stream().anyMatch(Objects::isNull)) invalid();
        input.material().validate();
        for(String sensor:new TreeSet<>(input.allowedSensorIds())) {
            if(sensor==null||sensor.isBlank()||sensor.length()>128) invalid();
            var principal=sensors.lockPrincipalForShare(tenant,sensor);
            if(principal.status()!=SensorLifecycleStatus.ACTIVE||!SensorCapability.roleAllows(principal.role(),SensorCapability.SNMP)) throw denied();
        }
    }
    public static UUID parseReference(String ref) {
        try {UUID id=UUID.fromString(ref);if(!id.toString().equalsIgnoreCase(ref)) invalid();return id;}
        catch(IllegalArgumentException|NullPointerException ex){throw new DomainException("VALIDATION_FAILED","Credential profile reference must be a UUID");}
    }
    private static void match(CredentialProfile profile,long expected){if(profile.revision()!=expected)conflict();}
    private static void conflict(){throw new DomainException("CREDENTIAL_REVISION_CONFLICT","Credential profile revision changed");}
    static DomainException denied(){return new DomainException("CREDENTIAL_ACCESS_DENIED","Credential operation is not authorized");}
    private static void invalid(){throw new DomainException("VALIDATION_FAILED","Credential profile configuration is invalid");}
}
