package com.platform.core.domain.licensing;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.UUID;

/**
 * TEST_ONLY bridge to the product's own licence test fixture ({@link LicenceFixtures}, keys generated in
 * memory). It binds that fixture's throwaway key to the deployment the engineering installer created and
 * drives the real admission service. It contains no signing or issuer code of its own.
 */
public final class RealLicensingSupport {
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EntitlementAdmissionService service;

    public RealLicensingSupport(NamedParameterJdbcTemplate jdbc, TransactionTemplate tx,
                                EntitlementAdmissionService service) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.service = service;
    }

    /** Trust row, catalogue row and the two signed scopes, then ACTIVE usage for the entity. */
    public void licence(UUID deployment, UUID tenant, UUID entity) {
        var fixture = new LicenceFixtures();
        var installation = jdbc.queryForMap("SELECT epoch, proof_key_sha256, product_version, trust_revision "
                + "FROM platform.licence_deployment WHERE deployment_id=:d AND active", Map.of("d", deployment));
        jdbc.update("INSERT INTO platform.licence_trust_key SELECT :d,'fixture-only','fixture-issuer','issuer.grant',"
                        + ":k,:r,synthetic,now()-interval '1 hour',now()+interval '1 day',false,'a1b-test' "
                        + "FROM platform.licence_trust_key WHERE deployment_id=:d LIMIT 1",
                Map.of("d", deployment, "k", fixture.keys.getPublic().getEncoded(),
                        "r", installation.get("trust_revision")));
        jdbc.update("INSERT INTO platform.licence_catalogue VALUES (:m,:u,'COUNT','CANONICAL_ENTITY_COUNT',1,true,"
                + "'a1b-test') ON CONFLICT DO NOTHING", Map.of("m", LicenceFixtures.MODULE, "u", LicenceFixtures.METER));
        tx.executeWithoutResult(status -> {
            service.importEffective(sign(fixture, installation, deployment, null), "a1b-test");
            service.importEffective(sign(fixture, installation, deployment, tenant), "a1b-test");
            var reserved = service.reserve(service.inspect(tenant, entity, LicenceFixtures.MODULE,
                    LicenceFixtures.METER), "a1b-" + entity, "a1b-test");
            service.activate(reserved, "a1b-test");
        });
    }

    /** A real growth-and-disposal cycle on another entity, taking the admission service's own locks. */
    public void reserveAndRelease(UUID tenant, UUID entity, String key) {
        tx.executeWithoutResult(status -> {
            var reserved = service.reserve(service.inspect(tenant, entity, LicenceFixtures.MODULE,
                    LicenceFixtures.METER), key, "a1b-test");
            service.release(reserved, "a1b-test");
        });
    }

    private static String sign(LicenceFixtures fixture, Map<String, Object> installation, UUID deployment, UUID tenant) {
        ObjectNode payload = fixture.payload(tenant, 10);
        payload.put("deployment_uuid", deployment.toString());
        payload.put("deployment_epoch", String.valueOf(installation.get("epoch")));
        payload.put("deployment_public_key_fingerprint", String.valueOf(installation.get("proof_key_sha256")).trim());
        return fixture.sign(payload);
    }
}
