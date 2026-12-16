package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.EffectiveGrantVerifier;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit controls for R3 + R3 Erratum ContextHandle, deadline clamp rules,
 * closed ApprovedPlanSetExport wire codec, and golden SHA-256 verification.
 * Variant-safe under both {@code -Prelease} and {@code -Pengineering}.
 */
class ContextHandleUnitTest {
    private static final String PREFIX = "com.platform.core.domain.licensing.engineering.";
    private static final String GOLDEN_SHA256 = "49523230317887ed1ab6e8e8a6ad32432f401b6169b51e52e431def10960a3e0";

    private static boolean isEngineeringBuild() {
        return EffectiveGrantVerifier.TYPE.equals("application/vnd.amrudai.licence.engineering.grant.v2+jws");
    }

    private static DomainException expectDomain(ThrowingCall call) throws Exception {
        InvocationTargetException ex = assertThrows(InvocationTargetException.class, call::run);
        assertInstanceOf(DomainException.class, ex.getCause());
        return (DomainException) ex.getCause();
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void run() throws Exception;
    }

    @Test
    void newR3ClassesAreAbsentInReleaseAndPresentInEngineering() throws Exception {
        List<String> classes = List.of(
                "ContextClockBounds",
                "PlanBindingSpec",
                "AlternativeGroupSpec",
                "ContextHandle",
                "ContextInstallResult",
                "ContextRevocationReceipt",
                "ContextInstallMetadata",
                "AssignmentKey",
                "SnmpLimitsExport",
                "SnmpParamsExport",
                "IcmpParamsExport",
                "ExportedBinding",
                "ExportedAlternativeGroup",
                "ApprovedPlanSetExport",
                "ApprovedPlanSetCanonicalCodec",
                "EngineeringContextSchema",
                "EngineeringContextService",
                "PostgresEngineeringContextService"
        );
        if (!isEngineeringBuild()) {
            for (String c : classes) {
                assertThrows(ClassNotFoundException.class, () -> Class.forName(PREFIX + c),
                        "Release build must exclude " + c);
            }
            return;
        }
        for (String c : classes) {
            assertNotNull(Class.forName(PREFIX + c));
        }
    }

    @Test
    void clampDeadlineEnforcesZeroGraceEqualityRejectionAndNonExtension() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Class<?> boundsCls = Class.forName(PREFIX + "ContextClockBounds");
        Class<?> specCls = Class.forName(PREFIX + "PlanBindingSpec");
        Class<?> handleCls = Class.forName(PREFIX + "ContextHandle");

        Instant issued = Instant.parse("2026-12-16T00:00:00Z");
        Instant exp = Instant.parse("2026-12-25T00:00:00Z");
        Instant clk = Instant.parse("2026-12-22T00:00:00Z");
        Instant tk = Instant.parse("2026-12-24T00:00:00Z");
        Instant c4 = Instant.parse("2026-12-20T12:34:56.789120Z");
        Object bounds = boundsCls.getMethod("of",
                        Instant.class, Instant.class, Instant.class, Instant.class, Instant.class, Instant.class)
                .invoke(null, issued, exp, clk, tk, c4, null);
        assertNull(boundsCls.getMethod("resourceObservationValidUntil").invoke(bounds));
        assertEquals(c4, boundsCls.getMethod("effectiveValidUntil").invoke(bounds));

        UUID cid = UUID.fromString("00000000-0000-0000-0000-000000000c01");
        UUID dep = UUID.fromString("00000000-0000-0000-0000-0000000000d1");
        UUID ten = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
        UUID eid = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID pid = UUID.fromString("00000000-0000-0000-0000-000000000101");
        String h64 = "1".repeat(64);
        Object binding = specCls.getConstructors()[0].newInstance(
                "bind-1", eid, "sensor-lab-01", pid, 1L, h64, h64, h64, h64, 1, "NONE", "NONE", "", null
        );
        Object handle = handleCls.getConstructors()[0].newInstance(
                cid, dep, ten, 1L, "ACTIVE", h64, "app-1", "sensor-lab-01",
                0L, h64, bounds, List.of(eid), List.of(binding), List.of(), true
        );
        Method clamp = handleCls.getMethod("clampDeadline", Instant.class, Instant.class);

        Instant now = Instant.parse("2026-12-18T00:00:00Z");
        Instant shorter = Instant.parse("2026-12-19T00:00:00Z");
        Instant longer = Instant.parse("2026-12-30T00:00:00Z");
        assertEquals(shorter, clamp.invoke(handle, shorter, now));
        assertEquals(c4, clamp.invoke(handle, longer, now));

        assertEquals("ENG_CONTEXT_EXPIRED", expectDomain(() -> clamp.invoke(handle, longer, c4)).getCode());
        assertEquals("ENG_CONTEXT_EXPIRED", expectDomain(() -> clamp.invoke(handle, longer, c4.plusSeconds(1))).getCode());
        assertEquals("ENG_CONTEXT_EXPIRED", expectDomain(() -> clamp.invoke(handle, now, now)).getCode());
        assertEquals("ENG_CONTEXT_EXPIRED", expectDomain(() -> clamp.invoke(handle, now.minusSeconds(1), now)).getCode());
    }

    @Test
    void approvedPlanSetExportMatchesR3ErratumGoldenSha256AndRefusesInvalidJson() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Class<?> exportCls = Class.forName(PREFIX + "ApprovedPlanSetExport");
        Class<?> codecCls = Class.forName(PREFIX + "ApprovedPlanSetCanonicalCodec");
        Class<?> bindingCls = Class.forName(PREFIX + "ExportedBinding");
        Class<?> keyCls = Class.forName(PREFIX + "AssignmentKey");
        Class<?> snmpCls = Class.forName(PREFIX + "SnmpParamsExport");
        Class<?> limitsCls = Class.forName(PREFIX + "SnmpLimitsExport");
        Class<?> groupCls = Class.forName(PREFIX + "ExportedAlternativeGroup");

        UUID dep = UUID.fromString("00000000-0000-0000-0000-0000000000d1");
        UUID ten = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
        UUID eid = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID pid1 = UUID.fromString("00000000-0000-0000-0000-000000000101");
        UUID pid2 = UUID.fromString("00000000-0000-0000-0000-000000000102");
        String cred = "00000000-0000-0000-0000-000000000201";
        String desiredCtrl = "6b381bc1ee0a5a9a8bf01ef7a675129281bddf3a64a92f9c9681d79efa55cfd7";
        String desiredRec = "e27890ea266f4b347558da16416838bee0e05da177cbe267dee15a9a1a6da5c8";

        Constructor<?> limCtor = limitsCls.getConstructors()[0];
        Constructor<?> snmpCtor = snmpCls.getConstructors()[0];
        Constructor<?> keyCtor = keyCls.getConstructors()[0];
        Constructor<?> bindCtor = bindingCls.getConstructors()[0];
        Constructor<?> grpCtor = groupCls.getConstructors()[0];

        Object b1 = bindCtor.newInstance(
                "bind-d01-ifinoctets-30s",
                null,
                keyCtor.newInstance(eid, "mon-snmp-if-in-octets", "SNMP"),
                pid1, 1L,
                "2b735032b4b951779fc94e812008f4a50514751c1eeea026f472f975ec22d0c4",
                "b88661159c1c63f35e4d70b5c92b55ef3bd2998f236c5eeeb02e222f61401d7c",
                desiredCtrl, desiredRec,
                "OPERATIONAL_CRITICAL", "NETWORK_POLL",
                30000L, 60000L, 1, 5000L, cred,
                snmpCtor.newInstance("10.0.0.1", 161, "2c", "BULKWALK",
                        List.of(".1.3.6.1.2.1.2.2.1.10"), 3000L,
                        limCtor.newInstance(1, 48, 10L, 48, 65536)),
                null, 1, "NONE", "co-d01-monitors"
        );
        Object b2 = bindCtor.newInstance(
                "bind-d01-scalars-30s",
                "d01-scalars-get-01",
                keyCtor.newInstance(eid, "mon-snmp-sysuptime-ifnumber", "SNMP"),
                pid2, 1L,
                "0f526c445fca9b7f3e79d3fe744c33e0f7385e293ce87c891a32925fd4577a73",
                "093981a49901d17cafdd4bf5c6b97cb62c72a76695fb200834034d9567cb74f9",
                desiredCtrl, desiredRec,
                "OPERATIONAL_CRITICAL", "NETWORK_POLL",
                30000L, 60000L, 1, 5000L, cred,
                snmpCtor.newInstance("10.0.0.1", 161, "2c", "GET",
                        List.of(".1.3.6.1.2.1.1.3.0", ".1.3.6.1.2.1.2.1.0"), 3000L,
                        limCtor.newInstance(2, 1, 1L, 2, 65536)),
                null, 1, "NONE", "co-d01-monitors"
        );
        Object coGroup = grpCtor.newInstance("co-d01-monitors", List.of("bind-d01-ifinoctets-30s", "bind-d01-scalars-30s"));

        Object export = exportCls.getConstructors()[0].newInstance(
                "POC_APPROVED_PLAN_SET_V1",
                "poc-lab-approval-20261216-r1",
                dep, 1L,
                "972210684be05a20c14e0ed1b50105f2965b4de98f275d48ad81cbb648da5a8b",
                Instant.parse("2026-12-20T12:34:56.789120Z"),
                ten, "sensor-lab-01", 0L,
                "cbbdbe91aa84dddf582bfe0219f269e38f441275e9194767dd5d352c6e8c9288",
                List.of(b1, b2),
                List.of(),
                List.of(coGroup)
        );

        byte[] canonical = (byte[]) exportCls.getMethod("canonicalBytes").invoke(export);
        String sha = (String) exportCls.getMethod("canonicalSha256").invoke(export);
        assertEquals(3061, canonical.length);
        assertEquals(GOLDEN_SHA256, sha);

        // Round-trip parse matches
        Method fromBytes = codecCls.getMethod("fromCanonicalUtf8Bytes", byte[].class);
        Object parsed = fromBytes.invoke(null, (Object) canonical);
        assertEquals(export, parsed);

        // Negative parser controls: duplicate key, trailing token, bad BULKWALK 2 OIDs
        String json = new String(canonical, StandardCharsets.UTF_8);
        assertEquals("ENG_EXPORT_INVALID", expectDomain(() ->
                fromBytes.invoke(null, (Object) (json + " {}").getBytes(StandardCharsets.UTF_8))).getCode());
        assertEquals("ENG_EXPORT_INVALID", expectDomain(() ->
                fromBytes.invoke(null, (Object) json.replace("\"schema\":\"POC_APPROVED_PLAN_SET_V1\"",
                        "\"schema\":\"POC_APPROVED_PLAN_SET_V1\",\"schema\":\"POC_APPROVED_PLAN_SET_V1\"")
                        .getBytes(StandardCharsets.UTF_8))).getCode());
        assertEquals("ENG_EXPORT_INVALID", expectDomain(() ->
                snmpCtor.newInstance("10.0.0.1", 161, "2c", "BULKWALK",
                        List.of(".1.3.6.1.2.1.2.2.1.10", ".1.3.6.1.2.1.1.3.0"), 3000L,
                        limCtor.newInstance(1, 48, 10L, 48, 65536))).getCode());
    }

    @Test
    void unitServiceControlsRejectReadOnlyHandlesAndAbsentProducerFreshnessBeforeJdbc() throws Exception {
        if (!isEngineeringBuild()) {
            return;
        }
        Class<?> boundsCls = Class.forName(PREFIX + "ContextClockBounds");
        Class<?> specCls = Class.forName(PREFIX + "PlanBindingSpec");
        Class<?> handleCls = Class.forName(PREFIX + "ContextHandle");
        Class<?> svcCls = Class.forName(PREFIX + "PostgresEngineeringContextService");
        Class<?> metaCls = Class.forName(PREFIX + "ContextInstallMetadata");

        Instant issued = Instant.parse("2026-12-16T00:00:00Z");
        Instant exp = Instant.parse("2026-12-25T00:00:00Z");
        Instant clk = Instant.parse("2026-12-22T00:00:00Z");
        Instant tk = Instant.parse("2026-12-24T00:00:00Z");
        Instant c4 = Instant.parse("2026-12-20T12:34:56.789120Z");
        Object bounds = boundsCls.getMethod("of",
                Instant.class, Instant.class, Instant.class, Instant.class, Instant.class, Instant.class)
                .invoke(null, issued, exp, clk, tk, c4, null);

        UUID cid = UUID.randomUUID();
        UUID dep = UUID.randomUUID();
        UUID ten = UUID.randomUUID();
        UUID eid = UUID.randomUUID();
        UUID pid = UUID.randomUUID();
        String h64 = "1".repeat(64);
        Object binding = specCls.getConstructors()[0].newInstance(
                "bind-1", eid, "sensor-lab-01", pid, 1L, h64, h64, h64, h64, 1, "NONE", "NONE", "", null
        );
        Object roHandle = handleCls.getConstructors()[0].newInstance(
                cid, dep, ten, 1L, "ACTIVE", h64, "app-1", "sensor-lab-01",
                0L, h64, bounds, List.of(eid), List.of(binding), List.of(), false
        );

        NamedParameterJdbcTemplate mockJdbc = mock(NamedParameterJdbcTemplate.class);
        Object svc = svcCls.getConstructor(NamedParameterJdbcTemplate.class).newInstance(mockJdbc);
        Method recGrant = svcCls.getMethod("recordIssuedGrantContext",
                handleCls, UUID.class, String.class, UUID.class, String.class, String.class, long.class, String.class);
        Method recBound = svcCls.getMethod("recordBoundGrantContext",
                handleCls, UUID.class, String.class, String.class, long.class, String.class);
        Method recLease = svcCls.getMethod("recordLeaseContextAssociation", handleCls, UUID.class, UUID.class);
        Method extractC4 = svcCls.getDeclaredMethod("extractC4ValidityBounds", byte[].class, metaCls);
        extractC4.setAccessible(true);

        Object metaWithOverrides = metaCls.getConstructors()[0].newInstance(
                cid, null, 0L, h64, c4, Instant.parse("2026-12-20T00:00:00Z"), Map.of());
        Object metaNoOverrides = metaCls.getConstructors()[0].newInstance(
                cid, null, 0L, h64, null, null, Map.of());

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertEquals("ENG_CONTEXT_READONLY_HANDLE", expectDomain(() ->
                    recGrant.invoke(svc, roHandle, UUID.randomUUID(), "bind-1", eid, "SNMP", "m1", 1L, h64)).getCode());
            assertEquals("ENG_CONTEXT_READONLY_HANDLE", expectDomain(() ->
                    recBound.invoke(svc, roHandle, UUID.randomUUID(), "bind-1", "a1", 1L, h64)).getCode());
            assertEquals("ENG_CONTEXT_READONLY_HANDLE", expectDomain(() ->
                    recLease.invoke(svc, roHandle, UUID.randomUUID(), UUID.randomUUID())).getCode());
            verifyNoInteractions(mockJdbc);

            assertEquals("ENG_CONTEXT_INVALID", expectDomain(() ->
                    extractC4.invoke(svc, "{}".getBytes(StandardCharsets.UTF_8), metaWithOverrides)).getCode());
            assertEquals("ENG_CONTEXT_INVALID", expectDomain(() ->
                    extractC4.invoke(svc, ("{\"validUntil\":\"" + c4 + "\"}").getBytes(StandardCharsets.UTF_8), metaWithOverrides)).getCode());
            assertEquals("ENG_CONTEXT_INVALID", expectDomain(() ->
                    extractC4.invoke(svc, ("{\"valid_until\":\"" + c4 + "\",\"validUntil\":\"" + c4 + "\"}").getBytes(StandardCharsets.UTF_8), metaNoOverrides)).getCode());

            Object okBounds = extractC4.invoke(svc, ("{\"validUntil\":\"" + c4 + "\"}").getBytes(StandardCharsets.UTF_8), metaNoOverrides);
            assertNull(okBounds.getClass().getMethod("resourceObservationValidUntil").invoke(okBounds));
        } finally {
            TransactionSynchronizationManager.clear();
        }
    }
}
