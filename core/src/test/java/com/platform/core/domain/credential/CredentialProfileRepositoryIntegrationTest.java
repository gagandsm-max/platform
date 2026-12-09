package com.platform.core.domain.credential;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Actual PostgreSQL obligation; requires separately admitted runtime execution. */
@Tag("runtime")
@Tag("postgres")
class CredentialProfileRepositoryIntegrationTest {
    private static PostgresTestSupport postgres;
    private CredentialProfileRepository repository;
    private UUID tenant;
    @BeforeAll static void start() throws Exception {postgres=new PostgresTestSupport();postgres.start();postgres.migrate();}
    @AfterAll static void stop(){if(postgres!=null)postgres.stop();}
    @BeforeEach void setup(){
        tenant=UUID.randomUUID();repository=new CredentialProfileRepository(postgres.namedJdbc(),new ObjectMapper());
        postgres.jdbc().update("INSERT INTO platform.tenant VALUES (?,'Credential fixture','SINGLE','ACTIVE','UTC',now(),now())",tenant);
    }
    private CredentialProfile profile(UUID id,long revision,String status){return new CredentialProfile(id,tenant,"SNMP","Router credential",status,revision,Set.of("sensor-1"),Map.of("version","3"),"reviewer",Instant.now());}
    private CredentialCipher.Sealed sealed(int value){byte[] encrypted=new byte[32];Arrays.fill(encrypted,(byte)value);return new CredentialCipher.Sealed("a".repeat(64),new byte[12],encrypted);}
    private CredentialProfile create(){var p=profile(UUID.randomUUID(),1,"ACTIVE");postgres.tx().executeWithoutResult(status->repository.create(p,UUID.randomUUID(),sealed(7)));return p;}
    @Test void encryptedSnapshotPersistsWithTenantIsolationAndRedaction(){
        var p=create();var snapshot=repository.find(tenant,p.profileId(),CredentialProfileRepository.Lock.NONE).orElseThrow();
        assertEquals(p.profileId(),snapshot.profile().profileId());assertEquals(1,snapshot.secretRevision());assertArrayEquals(sealed(7).ciphertext(),snapshot.sealed().ciphertext());
        assertTrue(repository.find(UUID.randomUUID(),p.profileId(),CredentialProfileRepository.Lock.NONE).isEmpty());assertTrue(repository.list(UUID.randomUUID(),10,0).isEmpty());
        assertEquals(1,repository.list(tenant,10,0).size());assertEquals("CredentialSnapshot[REDACTED]",snapshot.toString());
        assertThrows(IllegalArgumentException.class,()->repository.list(tenant,101,0));
    }
    @Test void rotationIsCasAndOldCiphertextIsImmutable(){
        var p=create();var next=profile(p.profileId(),2,"ACTIVE");assertTrue(postgres.tx().<Boolean>execute(status->repository.rotate(p,next,UUID.randomUUID(),sealed(8))));
        assertFalse(postgres.tx().<Boolean>execute(status->repository.rotate(p,next,UUID.randomUUID(),sealed(9))));
        assertEquals(2,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.credential_secret WHERE tenant_id=?",Integer.class,tenant));
        var snapshot=repository.find(tenant,p.profileId(),CredentialProfileRepository.Lock.NONE).orElseThrow();assertEquals(2,snapshot.secretRevision());assertArrayEquals(sealed(8).ciphertext(),snapshot.sealed().ciphertext());
    }
    @Test void revocationPreservesSecretRevisionAndAuditIsDurable(){
        var p=create();var revoked=profile(p.profileId(),2,"REVOKED");assertTrue(postgres.tx().<Boolean>execute(status->repository.revoke(p,revoked)));assertFalse(postgres.tx().<Boolean>execute(status->repository.revoke(p,revoked)));
        repository.audit(revoked,"REVOKE","reviewer","operation-1",Instant.now());
        var snapshot=repository.find(tenant,p.profileId(),CredentialProfileRepository.Lock.NONE).orElseThrow();assertEquals("REVOKED",snapshot.profile().status());assertEquals(1,snapshot.secretRevision());
        assertEquals(1,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.credential_profile_audit WHERE tenant_id=? AND profile_revision=2",Integer.class,tenant));
    }
    @Test void rollbackPreservesOldProfileAndSecret(){
        var p=create();postgres.tx().executeWithoutResult(status->{assertTrue(repository.rotate(p,profile(p.profileId(),2,"ACTIVE"),UUID.randomUUID(),sealed(8)));status.setRollbackOnly();});
        assertEquals(1,repository.find(tenant,p.profileId(),CredentialProfileRepository.Lock.NONE).orElseThrow().profile().revision());
        assertEquals(1,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.credential_secret WHERE tenant_id=?",Integer.class,tenant));
    }
    @Test void failedSecretInsertionRollsBackProfileAndAudit() {
        var p=profile(UUID.randomUUID(),1,"ACTIVE");
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->postgres.tx().executeWithoutResult(status->{
            repository.create(p,UUID.randomUUID(),new CredentialCipher.Sealed("a".repeat(64),new byte[11],new byte[32]));
            repository.audit(p,"CREATE","reviewer","create",Instant.now());
        }));
        assertTrue(repository.find(tenant,p.profileId(),CredentialProfileRepository.Lock.NONE).isEmpty());
        assertEquals(0,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.credential_profile WHERE tenant_id=?",Integer.class,tenant));
        assertEquals(0,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.credential_profile_audit WHERE tenant_id=?",Integer.class,tenant));
    }
    @Test void concurrentRotationAllowsExactlyOneRevisionWinner() throws Exception {
        var p=create();var start=new java.util.concurrent.CyclicBarrier(2);var executor=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var a=executor.submit(()->{start.await();return postgres.tx().<Boolean>execute(status->repository.rotate(p,profile(p.profileId(),2,"ACTIVE"),UUID.randomUUID(),sealed(8)));});
            var b=executor.submit(()->{start.await();return postgres.tx().<Boolean>execute(status->repository.rotate(p,profile(p.profileId(),2,"ACTIVE"),UUID.randomUUID(),sealed(9)));});
            assertNotEquals(a.get(20,java.util.concurrent.TimeUnit.SECONDS),b.get(20,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(2,postgres.jdbc().queryForObject("SELECT count(*) FROM platform.credential_secret WHERE tenant_id=?",Integer.class,tenant));
        } finally {executor.shutdownNow();}
    }
    @Test void rowLocksAreValidInsideTransactionAndCrossIdentityMutationsAreRejected(){
        var p=create();postgres.tx().executeWithoutResult(status->{assertTrue(repository.find(tenant,p.profileId(),CredentialProfileRepository.Lock.SHARE).isPresent());assertTrue(repository.find(tenant,p.profileId(),CredentialProfileRepository.Lock.UPDATE).isPresent());});
        assertThrows(IllegalArgumentException.class,()->repository.rotate(p,profile(UUID.randomUUID(),2,"ACTIVE"),UUID.randomUUID(),sealed(8)));
    }
}
