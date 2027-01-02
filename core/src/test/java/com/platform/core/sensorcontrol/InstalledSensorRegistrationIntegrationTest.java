package com.platform.core.sensorcontrol;

import com.platform.core.persistence.TenantRepository;
import com.platform.core.security.http.SecurityAuditEmitter;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PostgreSQL coverage for registering the bundled Sensors of a one-node install. */
@Tag("postgres")
class InstalledSensorRegistrationIntegrationTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-000000000001");

    private static final String NET_CERT = """
            -----BEGIN CERTIFICATE-----
            MIIDFzCCAf+gAwIBAgIUO569dCgLUXc9USNT6WcQMajZaFcwDQYJKoZIhvcNAQEL
            BQAwGjEYMBYGA1UEAwwPdGVzdC1zZW5zb3ItbmV0MCAXDTI3MDEwMjEwMTQyN1oY
            DzIxMjYxMjA5MTAxNDI3WjAaMRgwFgYDVQQDDA90ZXN0LXNlbnNvci1uZXQwggEi
            MA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQC5NkuLLMuJb1RTLazH57lkRvvz
            9/bl+TdGBV8eAhjY70KSXrKw51SvhTDA64bTOWsrEQd1HoYnq3avqiDELC+eSjje
            OhLeohSDo4iT/VDgUPDLXl6gsUgolD+MweqMf64FPYYshGohH3i6YEnsv6ORulbw
            YCa9qVqgOCNpIZAmyJ99Ot7MnTONqTnd9TYYysR93W1vLNx7nJC2YqmHDOfqTKdC
            v35VCK8akFOQGCOyl2tc5OLxQt9elzDjyLLNp9+4zanXXeWlmbRblV/Or9DHGhmi
            TC/7In/eOcHmmWeYXOzJV5Nxk5pFFbu45aJnaZdCGGGylNghN6AfU2MhZF9vAgMB
            AAGjUzBRMB0GA1UdDgQWBBTihhOAkXdrGa3WCqxegws+mGRhZDAfBgNVHSMEGDAW
            gBTihhOAkXdrGa3WCqxegws+mGRhZDAPBgNVHRMBAf8EBTADAQH/MA0GCSqGSIb3
            DQEBCwUAA4IBAQBl5wokY9IoSl2SQE0iw8BFhGJGM8GH3bqBOWpJvOd8hyzpaRF3
            Aj7EqL+HKuODVWmufHYImCm0ssdPaU5t8BxGpUCTg297qyXUk7PXDs4Qj5JqDhGd
            bbIc4PnscWzWAZ39ECYSqdzkhH/1X5wA4qUXiypD45eVFee+fhQgWU6z0n9/1d+L
            GzoEpHnTltzqG2DrS8AjYNaKmSts37fRUj+tz9Xt5TNH7awRGTzlJ6hlxMCdFQOQ
            kCdCtDtUXywpq94srfqDkuoo1tVqzd4l2uIVbaxJTUN0H1C7JUGIYMQf0hV/FcdF
            KqWMbTYV1KvsS6tQ7gKYz9MNuEUEuSi7G20o
            -----END CERTIFICATE-----
            """;
    private static final String INFRA_CERT = """
            -----BEGIN CERTIFICATE-----
            MIIDGzCCAgOgAwIBAgIUSTHVJUFpVnXEw2b5yuA5T1JoqfEwDQYJKoZIhvcNAQEL
            BQAwHDEaMBgGA1UEAwwRdGVzdC1zZW5zb3ItaW5mcmEwIBcNMjcwMTAyMTAxNDI4
            WhgPMjEyNjEyMDkxMDE0MjhaMBwxGjAYBgNVBAMMEXRlc3Qtc2Vuc29yLWluZnJh
            MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAuusBlEbd/w/JSmnBLRkv
            pDkbYO9085E0MsAKNquk8kra58XKMCGK+NyG1TOAOWLy8j6wPZYOqnxkPSW5Ra1v
            mFN2iUPO5m8zJ6j2Nb8Uiih8R7yJqIN62XDJMxH3yXc6EOTMfbVsq0s/aoILlOKm
            YoBq94/NtYz9IdOFD6k+qBwaTshH6Xxy6+U+FPAFZXooqYQg/4OSPKs8ZinVnJBK
            nNwVGa8YL1rOT80tLV+ygb0qzRNUisO6bNduOovlrolEtP91k70oBYlVr9lrbzmS
            iPKzBBTLCeo+zzmTD4gzLMo+2QWVmKelmcfUskgY6YStClt3/rr98y+A5GmgVzEM
            0wIDAQABo1MwUTAdBgNVHQ4EFgQUr5ijqMjyPpVQ39qk2er8S4SzndkwHwYDVR0j
            BBgwFoAUr5ijqMjyPpVQ39qk2er8S4SzndkwDwYDVR0TAQH/BAUwAwEB/zANBgkq
            hkiG9w0BAQsFAAOCAQEAEd9LyA+i75oFbf4fpf0JmCZuBn5di+AgH221ZidOr8Yz
            kZ/0s8Q3ZfMBmREqBTPwu4ZUbaM5NseyhsyREX8K8t+GHjdBghf9ih5kpAoKQJE3
            6H7u+UmvqDMa6xxLQueQo1RMkMzyid0t8txHt3QLfsXIfVbr7xW5LRDpeXsLyqoW
            v9EvYIH2970KddCXmMm1b/Bt1ZoDckScKFFW8LeJ0uKH98fP/9OvJke9gXjE4skc
            0tyJ5QpTYe+USH27V9JjUqCG6bsZSdc0WIo0J7bxDCWzoGxL+jsjg0I20APNlJ3z
            Ok84br6OEYGbjVUDG1SYqYqZi0NZNPPg9FSdRbcaRA==
            -----END CERTIFICATE-----
            """;

    @TempDir
    Path certDir;

    private PostgresTestSupport pg;
    private SensorControlRepository repository;
    private SensorControlService service;

    @BeforeEach
    void setUp() throws Exception {
        pg = new PostgresTestSupport();
        pg.start();
        pg.migrate();
        repository = new SensorControlRepository(pg.namedJdbc());
        service = new SensorControlService(repository, new SecurityAuditEmitter());
        if (new TenantRepository(pg.namedJdbc()).findById(TENANT).isEmpty()) {
            pg.namedJdbc().getJdbcTemplate().update(
                    "INSERT INTO platform.tenant (tenant_id, name, mode, status, timezone, created_at, updated_at) "
                            + "VALUES (?, 'Default', 'SINGLE', 'ACTIVE', 'UTC', now(), now())", TENANT);
        }
        // The external-compose database is shared between cases: remove only this class's rows.
        for (String table : List.of("sensor_certificate_credential", "sensor")) {
            pg.namedJdbc().getJdbcTemplate().update(
                    "DELETE FROM platform." + table + " WHERE sensor_id IN ('net-01', 'infra-01')");
        }
        writeCertificate("sensor-net.crt", NET_CERT);
        writeCertificate("sensor-infra.crt", INFRA_CERT);
    }

    @AfterEach
    void tearDown() {
        if (pg != null) {
            pg.stop();
        }
    }

    @Test
    void registersBothBundledSensorsOnceWithNoEntityScope() {
        start();
        start();

        assertSensor("net-01", SensorRole.NETWORK);
        assertSensor("infra-01", SensorRole.INFRASTRUCTURE);
    }

    @Test
    void leavesARevokedSensorRevoked() {
        start();
        service.revokeSensor("net-01");

        start();

        assertEquals(SensorLifecycleStatus.REVOKED, repository.findPrincipalById("net-01").orElseThrow().status());
        assertTrue(repository.listActiveCredentialsForSensor(TENANT, "net-01").isEmpty());
    }

    @Test
    void doesNotRebindAnExistingSensorToADifferentMountedCertificate() throws Exception {
        start();
        List<SensorCertificateCredential> before = repository.listActiveCredentialsForSensor(TENANT, "net-01");
        writeCertificate("sensor-net.crt", INFRA_CERT);

        start();

        assertEquals(before, repository.listActiveCredentialsForSensor(TENANT, "net-01"));
    }

    @Test
    void missingOrDuplicateCertificateLeavesNoHalfRegisteredSensor() throws Exception {
        Files.delete(certDir.resolve("sensor-net.crt"));
        start();
        assertFalse(repository.findPrincipalById("net-01").isPresent());
        assertSensor("infra-01", SensorRole.INFRASTRUCTURE);

        // The certificate is already bound to infra-01, so binding fails and enrollment rolls back.
        writeCertificate("sensor-net.crt", INFRA_CERT);
        start();
        assertFalse(repository.findPrincipalById("net-01").isPresent());
    }

    /** Runs the startup step with Spring-managed transactions, as Core does. */
    private void start() {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.registerBean(javax.sql.DataSource.class, pg::dataSource, d -> d.setDestroyMethodName(""));
            context.registerBean(org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate.class,
                    pg::namedJdbc);
            context.register(com.platform.core.config.PersistenceConfig.class);
            context.registerBean(SensorControlRepository.class, () -> repository);
            context.registerBean(SecurityAuditEmitter.class, SecurityAuditEmitter::new);
            context.register(SensorControlService.class);
            context.refresh();
            new InstalledSensorRegistration(context.getBean(SensorControlService.class), repository,
                    certDir.toString(), "net-01", "infra-01").run(new DefaultApplicationArguments());
        }
    }

    private void assertSensor(String sensorId, SensorRole role) {
        SensorPrincipal principal = repository.findPrincipalById(sensorId).orElseThrow();
        assertEquals(role, principal.role());
        assertEquals(TENANT, principal.tenantId());
        assertEquals(SensorLifecycleStatus.ACTIVE, principal.status());
        assertTrue(repository.listAllowedEntityIds(TENANT, sensorId).isEmpty());
        assertEquals(1, repository.listActiveCredentialsForSensor(TENANT, sensorId).size());
    }

    private void writeCertificate(String file, String pem) throws Exception {
        Files.writeString(certDir.resolve(file), pem);
    }
}
