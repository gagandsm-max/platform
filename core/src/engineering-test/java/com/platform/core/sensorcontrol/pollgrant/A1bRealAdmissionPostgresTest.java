package com.platform.core.sensorcontrol.pollgrant;

import com.platform.core.domain.licensing.EntitlementAdmissionService;
import com.platform.core.domain.licensing.RealLicensingSupport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Claim and renewal with the product's real admission service instead of the stand-in, on real licence
 * rows signed by the product's test fixture with in-memory keys.
 *
 * <p>TEST_ONLY. Nothing here is a licence, an issuer or an approval.
 */
@Tag("postgres")
class A1bRealAdmissionPostgresTest extends A1bPostgresFixture {

    @Override
    EntitlementAdmissionService admission() {
        return new EntitlementAdmissionService(jdbc);
    }

    @Test
    void claimAndRenewRunOnTheRealAdmissionService() throws Exception {
        licensed();

        SensorPollLease lease = claim(desired);
        var renewed = execution.renew(authority(), lease.leaseId(),
                new SensorPollExecutionService.Proof(lease.ownerId(), lease.token()));

        assertEquals(lease.leaseId(), renewed.leaseId());
        assertFalse(renewed.expiresAt().isBefore(lease.expiresAt()));
    }

    @Test
    void withoutLicenceRowsTheRealServiceRefusesTheClaim() throws Exception {
        install(1L, null, desired, null);

        var refused = assertThrows(com.platform.core.domain.DomainException.class, () -> claim(desired));
        assertTrue(refused.getCode().startsWith("LICENCE_"), refused.getCode());
        assertNoGrantOrLease();
    }

    @Test
    void claimAndRealReservationBothWaitForTheDeploymentBeforeTheTenant() throws Exception {
        RealLicensingSupport real = licensed();
        UUID other = UUID.randomUUID();
        seedEntity(other, "192.0.2.77");
        Runnable claim = () -> claim(desired);
        Runnable reserve = () -> real.reserveAndRelease(tenant, other, "probe");
        for (Runnable entrypoint : new Runnable[] {claim, reserve}) {
            var pool = Executors.newSingleThreadExecutor();
            try (var holder = pg.dataSource().getConnection()) {
                holder.setAutoCommit(false);
                lockRow(holder, "SELECT 1 FROM platform.licence_deployment WHERE deployment_id=? FOR UPDATE", deployment);
                Future<?> waiting = pool.submit(entrypoint);
                awaitLockWaiter();
                assertTrue(free("SELECT 1 FROM platform.tenant WHERE tenant_id=? FOR UPDATE NOWAIT", tenant));
                holder.commit();
                waiting.get(20, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void concurrentRenewalsAndRealReservationsDoNotDeadlock() throws Exception {
        RealLicensingSupport real = licensed();
        SensorPollLease lease = claim(desired);
        UUID other = UUID.randomUUID();
        seedEntity(other, "192.0.2.78");
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> renewals = pool.submit(() -> {
                for (int i = 0; i < 40; i++) {
                    execution.renew(authority(), lease.leaseId(),
                            new SensorPollExecutionService.Proof(lease.ownerId(), lease.token()));
                }
            });
            Future<?> reservations = pool.submit(() -> {
                for (int i = 0; i < 40; i++) {
                    real.reserveAndRelease(tenant, other, "stress-" + i);
                }
            });
            renewals.get(60, TimeUnit.SECONDS);
            reservations.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private RealLicensingSupport licensed() throws Exception {
        install(1L, null, desired, null);
        var real = new RealLicensingSupport(jdbc, tx, spring.getBean(EntitlementAdmissionService.class));
        real.licence(deployment, tenant, entity);
        return real;
    }
}
