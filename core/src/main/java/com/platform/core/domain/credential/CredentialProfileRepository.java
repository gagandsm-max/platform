package com.platform.core.domain.credential;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.*;

/** Tenant-bound metadata and encrypted, immutable secret snapshots. Never persists reusable plaintext. */
@Repository
public class CredentialProfileRepository {
    public enum Lock { NONE, SHARE, UPDATE }
    public record Snapshot(CredentialProfile profile,UUID secretId,long secretRevision,CredentialCipher.Sealed sealed) {
        @Override public String toString(){return "CredentialSnapshot[REDACTED]";}
    }
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    public CredentialProfileRepository(NamedParameterJdbcTemplate jdbc,ObjectMapper json){this.jdbc=jdbc;this.json=json;}
    public List<CredentialProfile> list(UUID tenant,int limit,int offset){
        if(limit<1||limit>100||offset<0||offset>100000)throw new IllegalArgumentException("Credential page is outside bounds");
        return jdbc.query("SELECT p.* FROM platform.credential_profile p WHERE p.tenant_id=:tenant ORDER BY p.profile_id LIMIT :limit OFFSET :offset",
            new MapSqlParameterSource("tenant",tenant).addValue("limit",limit).addValue("offset",offset),profileMapper());
    }
    /** Callers requesting locks must retain their surrounding transaction through use of the snapshot. */
    public Optional<Snapshot> find(UUID tenant,UUID id,Lock lock){
        Objects.requireNonNull(lock);
        String suffix=switch(lock){case NONE->"";case SHARE->" FOR SHARE OF p";case UPDATE->" FOR UPDATE OF p";};
        var rows=jdbc.query("SELECT p.*,s.secret_id,s.secret_revision,s.key_id,s.nonce,s.ciphertext FROM platform.credential_profile p JOIN platform.credential_secret s ON s.tenant_id=p.tenant_id AND s.profile_id=p.profile_id AND s.secret_id=p.encrypted_secret_ref WHERE p.tenant_id=:tenant AND p.profile_id=:id"+suffix,
            new MapSqlParameterSource("tenant",tenant).addValue("id",id),(rs,n)->new Snapshot(profileMapper().mapRow(rs,n),rs.getObject("secret_id",UUID.class),rs.getLong("secret_revision"),new CredentialCipher.Sealed(rs.getString("key_id"),rs.getBytes("nonce"),rs.getBytes("ciphertext"))));
        return rows.stream().findFirst();
    }
    @Transactional("transactionManager")
    public void create(CredentialProfile profile,UUID secretId,CredentialCipher.Sealed sealed){
        if(profile.revision()!=1||!"ACTIVE".equals(profile.status()))throw new IllegalArgumentException("Invalid initial credential state");
        jdbc.update("INSERT INTO platform.credential_profile(tenant_id,profile_id,type,display_name,status,revision,encrypted_secret_ref,allowed_sensor_ids,nonsecret_parameters,created_by,updated_at) VALUES(:tenant,:id,:type,:name,:status,:revision,:secret,CAST(:sensors AS jsonb),CAST(:parameters AS jsonb),:creator,:updated)",parameters(profile).addValue("secret",secretId));
        insertSecret(profile,secretId,sealed);
    }
    @Transactional("transactionManager")
    public boolean rotate(CredentialProfile existing,CredentialProfile next,UUID secretId,CredentialCipher.Sealed sealed){
        validateTransition(existing,next,"ACTIVE");
        int changed=jdbc.update("UPDATE platform.credential_profile SET display_name=:name,status=:status,revision=:revision,encrypted_secret_ref=:secret,allowed_sensor_ids=CAST(:sensors AS jsonb),nonsecret_parameters=CAST(:parameters AS jsonb),updated_at=:updated WHERE tenant_id=:tenant AND profile_id=:id AND revision=:previous AND status='ACTIVE'",
            parameters(next).addValue("secret",secretId).addValue("previous",existing.revision()));
        if(changed==0)return false;
        insertSecret(next,secretId,sealed);return true;
    }
    @Transactional("transactionManager")
    public boolean revoke(CredentialProfile existing,CredentialProfile next){
        validateTransition(existing,next,"REVOKED");
        return jdbc.update("UPDATE platform.credential_profile SET status='REVOKED',revision=:revision,updated_at=:updated WHERE tenant_id=:tenant AND profile_id=:id AND revision=:previous AND status='ACTIVE'",
            parameters(next).addValue("previous",existing.revision()))==1;
    }
    public void audit(CredentialProfile profile,String action,String actor,String operationRef,Instant at){
        jdbc.update("INSERT INTO platform.credential_profile_audit(audit_id,tenant_id,profile_id,action,actor_id,operation_ref,profile_revision,occurred_at) VALUES(:audit,:tenant,:id,:action,:actor,:operation,:revision,:at)",
            new MapSqlParameterSource("audit",UUID.randomUUID()).addValue("tenant",profile.tenantId()).addValue("id",profile.profileId()).addValue("action",action).addValue("actor",actor).addValue("operation",operationRef).addValue("revision",profile.revision()).addValue("at",Timestamp.from(at)));
    }
    private void insertSecret(CredentialProfile profile,UUID id,CredentialCipher.Sealed sealed){
        jdbc.update("INSERT INTO platform.credential_secret(tenant_id,profile_id,secret_id,secret_revision,key_id,nonce,ciphertext) VALUES(:tenant,:id,:secret,:revision,:key,:nonce,:ciphertext)",
            new MapSqlParameterSource("tenant",profile.tenantId()).addValue("id",profile.profileId()).addValue("secret",id).addValue("revision",profile.revision()).addValue("key",sealed.keyId()).addValue("nonce",sealed.nonce()).addValue("ciphertext",sealed.ciphertext()));
    }
    private static void validateTransition(CredentialProfile existing,CredentialProfile next,String status){
        if(!existing.tenantId().equals(next.tenantId())||!existing.profileId().equals(next.profileId())||!existing.type().equals(next.type())||!existing.createdBy().equals(next.createdBy())||!"ACTIVE".equals(existing.status())||!status.equals(next.status())||next.revision()!=Math.addExact(existing.revision(),1))
            throw new IllegalArgumentException("Invalid credential transition");
    }
    private MapSqlParameterSource parameters(CredentialProfile profile){
        try{return new MapSqlParameterSource("tenant",profile.tenantId()).addValue("id",profile.profileId()).addValue("type",profile.type()).addValue("name",profile.displayName()).addValue("status",profile.status()).addValue("revision",profile.revision()).addValue("sensors",json.writeValueAsString(new TreeSet<>(profile.allowedSensorIds()))).addValue("parameters",json.writeValueAsString(profile.nonsecretParameters())).addValue("creator",profile.createdBy()).addValue("updated",Timestamp.from(profile.updatedAt()));}
        catch(JsonProcessingException ex){throw unavailable();}
    }
    private RowMapper<CredentialProfile> profileMapper(){return (rs,n)->{
        try{return new CredentialProfile(rs.getObject("profile_id",UUID.class),rs.getObject("tenant_id",UUID.class),rs.getString("type"),rs.getString("display_name"),rs.getString("status"),rs.getLong("revision"),json.readValue(rs.getString("allowed_sensor_ids"),new TypeReference<Set<String>>(){}),json.readValue(rs.getString("nonsecret_parameters"),new TypeReference<Map<String,Object>>(){}),rs.getString("created_by"),rs.getTimestamp("updated_at").toInstant());}
        catch(JsonProcessingException ex){throw unavailable();}
    };}
    private static DomainException unavailable(){return new DomainException("CREDENTIAL_STORE_UNAVAILABLE","Credential metadata integrity verification failed");}
}
