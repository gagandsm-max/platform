package com.platform.core.sensorcontrol.enrollment;

import com.platform.core.agentcontrol.AgentControlRepository;
import com.platform.core.agentcontrol.AgentControlService;
import com.platform.core.agentcontrol.AssignmentMetrics;
import com.platform.core.domain.inventory.EntityService;
import com.platform.core.domain.tenant.Tenant;
import com.platform.core.domain.tenant.TenantMode;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.domain.tenant.TenantStatus;
import com.platform.core.persistence.EntityAttributeRepository;
import com.platform.core.persistence.EntityGroupRepository;
import com.platform.core.persistence.EntityIdentifierRepository;
import com.platform.core.persistence.EntityRepository;
import com.platform.core.persistence.MembershipRepository;
import com.platform.core.persistence.SiteRepository;
import com.platform.core.persistence.TagRepository;
import com.platform.core.persistence.TenantRepository;
import com.platform.core.domain.inventory.EntityGroupService;
import com.platform.core.domain.inventory.TagService;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.sensorcontrol.CertificateFingerprints;
import com.platform.core.sensorcontrol.SensorControlRepository;
import com.platform.core.sensorcontrol.SensorControlService;
import com.platform.core.sensorcontrol.SensorRole;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PostgreSQL coverage for Agent enrollment, using keys and certificate requests made by openssl. */
@Tag("postgres")
class AgentEnrollmentServiceIntegrationTest {

    @TempDir
    Path dir;

    private PostgresTestSupport pg;
    private Tenant tenant;
    private AgentControlRepository agentRepository;
    private AgentControlService agents;
    private AgentEnrollmentService enrollment;
    private final UUID actor = UUID.randomUUID();
    private String sensorId;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        var named = pg.namedJdbc();
        var audit = new SecurityAuditEmitter();
        var tenants = new TenantService(new TenantRepository(named));
        var entities = new EntityService(new EntityRepository(named), new EntityIdentifierRepository(named),
                new EntityAttributeRepository(named), new MembershipRepository(named), new SiteRepository(named),
                new EntityGroupService(new EntityGroupRepository(named), tenants),
                new TagService(new TagRepository(named), tenants), tenants);
        String run = UUID.randomUUID().toString().substring(0, 8);
        tenant = tenants.create("Agent-" + run, TenantMode.SINGLE, TenantStatus.ACTIVE, "UTC");
        var sensorRepository = new SensorControlRepository(named);
        sensorId = "infra-" + run;
        new SensorControlService(sensorRepository, audit)
                .enrollSensor(sensorId, tenant.tenantId(), null, SensorRole.INFRASTRUCTURE, false);
        agentRepository = new AgentControlRepository(named);
        agents = new AgentControlService(agentRepository, sensorRepository, audit, new AssignmentMetrics());

        openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "30", "-subj", "/CN=test-ca",
                "-keyout", "ca.key", "-out", "ca.crt");
        var signer = new SensorCertificateSigner(dir.resolve("ca.crt").toString(),
                dir.resolve("ca.key").toString(), dir.resolve("ca.crt").toString());
        enrollment = new AgentEnrollmentService(named, agents, agentRepository, entities, signer, audit,
                "https://sensor.test:8443", sensorId);
    }

    @AfterEach
    void tearDown() {
        if (pg != null) {
            pg.stop();
        }
    }

    private static final String HOST_A = "host-00000000000000aa";
    private static final String HOST_B = "host-00000000000000bb";

    @Test
    void enrolledAgentHasACredentialAServerBindingAndASensorAssignment() throws Exception {
        String token = issue(null);

        var result = enrollment.enroll(token, csr("a"), HOST_A, "web-01", "Linux", "6.8");

        var credential = agentRepository.findCredentialByFingerprint(fingerprint(result.certificatePem()))
                .orElseThrow();
        assertEquals(result.agentId(), credential.agentId());
        assertEquals(result.entityId(), agentRepository
                .findActiveEntityBinding(tenant.tenantId(), result.agentId()).orElseThrow().entityId());
        assertEquals(sensorId, agentRepository
                .findActiveAssignmentForAgent(tenant.tenantId(), result.agentId()).orElseThrow().sensorId());
        assertEquals("https://sensor.test:8443", result.sensorUrl());
    }

    @Test
    void anAuthorityWorksOnce() throws Exception {
        String token = issue(null);
        enrollment.enroll(token, csr("a"), HOST_A, "web-01", null, null);

        var again = assertThrows(AgentEnrollmentService.Refused.class,
                () -> enrollment.enroll(token, csr("b"), HOST_B, "web-02", null, null));
        assertEquals(403, again.httpStatus());
    }

    @Test
    void badRequestAndUnknownOrExpiredTokenAreRefused() throws Exception {
        String token = issue(null);
        assertEquals(400, assertThrows(AgentEnrollmentService.Refused.class,
                () -> enrollment.enroll(token, "not a request", HOST_A, "web-01", null, null)).httpStatus());
        assertEquals(400, assertThrows(AgentEnrollmentService.Refused.class,
                () -> enrollment.enroll(token, csr("a"), HOST_A, "bad host;name", null, null)).httpStatus());
        assertEquals(403, assertThrows(AgentEnrollmentService.Refused.class,
                () -> enrollment.enroll("unknown-token", csr("a"), HOST_A, "web-01", null, null)).httpStatus());
        pg.namedJdbc().getJdbcTemplate().update("UPDATE platform.agent_enrollment_authority "
                + "SET created_at = now() - interval '2 hours', expires_at = now() - interval '1 hour' "
                + "WHERE tenant_id = ?", tenant.tenantId());
        assertEquals(403, assertThrows(AgentEnrollmentService.Refused.class,
                () -> enrollment.enroll(token, csr("a"), HOST_A, "web-01", null, null)).httpStatus());
    }

    @Test
    void renewalReplacesTheCertificateOfTheSameAgentAndServer() throws Exception {
        var first = enrollment.enroll(issue(null), csr("a"), HOST_A, "web-01", null, null);

        var renewed = enrollment.enroll(issue(first.agentId()), csr("b"), HOST_A, "web-01", null, null);

        assertEquals(first.agentId(), renewed.agentId());
        assertEquals(first.entityId(), renewed.entityId());
        var active = agentRepository.listActiveCredentialsForAgent(tenant.tenantId(), first.agentId());
        assertEquals(1, active.size());
        assertNotEquals(fingerprint(first.certificatePem()), active.get(0).fingerprintSha256());
        assertEquals(active.get(0).fingerprintSha256(), agentRepository
                .findActiveEntityBinding(tenant.tenantId(), first.agentId()).orElseThrow().certificateIdentity());
    }

    @Test
    void registersTheHostIdAndRefusesASecondMachineThatClaimsIt() throws Exception {
        var first = enrollment.enroll(issue(null), csr("a"), HOST_A, "web-01", null, null);
        assertEquals(first.entityId().toString(), pg.namedJdbc().getJdbcTemplate().queryForObject(
                "SELECT entity_id::text FROM platform.entity_identifier WHERE namespace = 'platform.agent' "
                        + "AND identifier_type = 'HOST_ID' AND identifier_value = ?", String.class, HOST_A));

        // A cloned image reports the same machine ID: refused, never merged into the first server.
        String token = issue(null);
        assertEquals(403, assertThrows(AgentEnrollmentService.Refused.class,
                () -> enrollment.enroll(token, csr("b"), HOST_A, "web-02", null, null)).httpStatus());
        // A renewal from a machine with another ID is refused as well.
        String renewal = issue(first.agentId());
        assertEquals(403, assertThrows(AgentEnrollmentService.Refused.class,
                () -> enrollment.enroll(renewal, csr("c"), HOST_B, "web-01", null, null)).httpStatus());
    }

    @Test
    void bulkIssueGivesDistinctTokensAndStoresNone() {
        var issued = enrollment.issue(actor, tenant.tenantId(), null, null, 100, Duration.ofHours(1));

        assertEquals(100, issued.stream().map(AgentEnrollmentService.IssuedAuthority::token).distinct().count());
        String stored = String.join(",", pg.namedJdbc().getJdbcTemplate().queryForList(
                "SELECT token_sha256 FROM platform.agent_enrollment_authority", String.class));
        assertTrue(issued.stream().noneMatch(a -> stored.contains(a.token())));
    }

    private String issue(String renewAgentId) {
        return enrollment.issue(actor, tenant.tenantId(), null, renewAgentId, 1, Duration.ofHours(1))
                .get(0).token();
    }

    private String csr(String name) throws Exception {
        openssl("req", "-new", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                "-nodes", "-subj", "/",
                "-keyout", name + ".key", "-out", name + ".csr");
        return Files.readString(dir.resolve(name + ".csr"));
    }

    private void openssl(String... args) throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add("openssl");
        command.addAll(java.util.List.of(args));
        Process process = new ProcessBuilder(command).directory(dir.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
    }

    private static String fingerprint(String pem) throws Exception {
        return CertificateFingerprints.sha256DerHex((X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII))));
    }
}
