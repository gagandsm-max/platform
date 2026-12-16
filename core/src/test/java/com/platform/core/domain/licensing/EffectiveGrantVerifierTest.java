package com.platform.core.domain.licensing;
import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class EffectiveGrantVerifierTest {
 LicenceFixtures f;EffectiveGrantVerifier v;
 private boolean engineeringBuild(){return EffectiveGrantVerifier.TYPE.equals("application/vnd.amrudai.licence.engineering.grant.v2+jws");}
 private EffectiveGrantVerifier.TrustedKey acceptedKey(){return f.trust(engineeringBuild());}
 @BeforeEach void setup(){f=new LicenceFixtures();v=new EffectiveGrantVerifier();}
 @Test void actualEs256SignedSnapshotVerifies(){var g=v.verify(f.sign(f.payload(f.tenant,1)),f.installation(),acceptedKey(),LicenceFixtures.NOW);assertEquals(f.tenant,g.tenantId());assertEquals(1L,g.meters().get(LicenceFixtures.METER).limit().longValue());}
 @Test void selectedBuildRejectsCrossDomainTrust(){assertThrows(DomainException.class,()->v.verify(f.sign(f.payload(f.tenant,1)),f.installation(),f.trust(!engineeringBuild()),LicenceFixtures.NOW));}
 @Test void missingTrustDenies(){assertThrows(DomainException.class,()->v.verify(f.sign(f.payload(f.tenant,1)),f.installation(),null,LicenceFixtures.NOW));}
 @Test void missingLicenceDenies(){assertThrows(DomainException.class,()->v.verify(null,f.installation(),acceptedKey(),LicenceFixtures.NOW));}
 @Test void tamperedSignatureDenies(){String j=f.sign(f.payload(f.tenant,1));String[] parts=j.split("\\.");byte[] s=Base64.getUrlDecoder().decode(parts[2]);s[0]^=1;assertThrows(DomainException.class,()->v.verify(parts[0]+"."+parts[1]+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(s),f.installation(),acceptedKey(),LicenceFixtures.NOW));}
 @Test void wrongDeploymentDenies(){var p=f.payload(f.tenant,1);p.put("deployment_uuid",UUID.randomUUID().toString());assertThrows(DomainException.class,()->v.verify(f.sign(p),f.installation(),acceptedKey(),LicenceFixtures.NOW));}
 @Test void wrongEpochDenies(){var p=f.payload(f.tenant,1);p.put("deployment_epoch","2");assertThrows(DomainException.class,()->v.verify(f.sign(p),f.installation(),acceptedKey(),LicenceFixtures.NOW));}
 @Test void wrongIssuerDenies(){var p=f.payload(f.tenant,1);p.put("issuer_authority_id","other");assertThrows(DomainException.class,()->v.verify(f.sign(p),f.installation(),acceptedKey(),LicenceFixtures.NOW));}
 @Test void wrongProofKeyDenies(){var p=f.payload(f.tenant,1);p.put("deployment_public_key_fingerprint","b".repeat(64));assertThrows(DomainException.class,()->v.verify(f.sign(p),f.installation(),acceptedKey(),LicenceFixtures.NOW));}
 @Test void wrongKeyPurposeDenies(){var t=acceptedKey();var bad=new EffectiveGrantVerifier.TrustedKey(t.kid(),t.issuer(),"deployment.request",t.publicKey(),t.revision(),engineeringBuild(),false,t.validFrom(),t.validUntil());assertThrows(DomainException.class,()->v.verify(f.sign(f.payload(f.tenant,1)),f.installation(),bad,LicenceFixtures.NOW));}
 @Test void staleTrustRevisionDenies(){var i=f.installation();var stale=new EffectiveGrantVerifier.Installation(i.deploymentId(),i.epoch(),i.proofKeySha256(),i.productVersion(),i.wireProfile(),2,i.clockVerifiedUntil());assertThrows(DomainException.class,()->v.verify(f.sign(f.payload(f.tenant,1)),stale,acceptedKey(),LicenceFixtures.NOW));}
 @Test void unsupportedWireProfileDenies(){var i=f.installation();var bad=new EffectiveGrantVerifier.Installation(i.deploymentId(),i.epoch(),i.proofKeySha256(),i.productVersion(),"unknown",1,i.clockVerifiedUntil());assertThrows(DomainException.class,()->v.verify(f.sign(f.payload(f.tenant,1)),bad,acceptedKey(),LicenceFixtures.NOW));}
 @Test void duplicateJsonKeysDenies(){String p=f.payload(f.tenant,1).toString().replace("\"deployment_epoch\":\"1\"","\"deployment_epoch\":\"1\",\"deployment_epoch\":\"1\"");assertThrows(DomainException.class,()->v.verify(f.signRaw(p,"ES256",EffectiveGrantVerifier.TYPE),f.installation(),acceptedKey(),LicenceFixtures.NOW));}
 @Test void wrongAlgorithmDenies(){assertThrows(DomainException.class,()->v.verify(f.signRaw(f.payload(f.tenant,1).toString(),"none",EffectiveGrantVerifier.TYPE),f.installation(),acceptedKey(),LicenceFixtures.NOW));}
 @Test void negativeCountDenies(){var p=f.payload(f.tenant,1);((com.fasterxml.jackson.databind.node.ObjectNode)p.get("meter_grants").get(0)).put("limit","-1");assertThrows(DomainException.class,()->v.verify(f.sign(p),f.installation(),acceptedKey(),LicenceFixtures.NOW));}
 @Test void countOverflowDenies(){var p=f.payload(f.tenant,1);((com.fasterxml.jackson.databind.node.ObjectNode)p.get("meter_grants").get(0)).put("limit","9223372036854775808");assertThrows(DomainException.class,()->v.verify(f.sign(p),f.installation(),acceptedKey(),LicenceFixtures.NOW));}
 @Test void gracePermitsExistingPollingButDeniesNewActivation(){var g=v.verify(f.sign(f.payload(f.tenant,1)),f.installation(),acceptedKey(),LicenceFixtures.NOW);Instant expiry=g.expiresAt();assertTrue(g.pollingPermitted(expiry));assertFalse(g.newActivationPermitted(expiry));assertTrue(g.pollingPermitted(expiry.plus(Duration.ofDays(15)).minusSeconds(1)));assertFalse(g.pollingPermitted(expiry.plus(Duration.ofDays(15))));}
 @Test void zeroDeltaDoesNotConsumeAnotherEntitySlot(){var m=new EffectiveGrantVerifier.Meter("COUNT",1L,false);assertDoesNotThrow(()->EntitlementAdmissionService.checkLimit(m,1,true));assertThrows(DomainException.class,()->EntitlementAdmissionService.checkLimit(m,1,false));}
 @Test void unknownModuleAndMeterNeverGrantRights(){var g=v.verify(f.sign(f.payload(f.tenant,1)),f.installation(),acceptedKey(),LicenceFixtures.NOW);assertThrows(DomainException.class,()->EntitlementAdmissionService.requireRights(g,"unknown",LicenceFixtures.METER,LicenceFixtures.NOW,true));assertThrows(DomainException.class,()->EntitlementAdmissionService.requireRights(g,LicenceFixtures.MODULE,"unknown",LicenceFixtures.NOW,true));}
 @Test void malformedLaterVersionComponentCannotHideBehindAnEarlierComparison(){var p=f.payload(f.tenant,1);((com.fasterxml.jackson.databind.node.ObjectNode)p.get("version_eligibility")).put("max_inclusive","9.invalid.invalid");assertThrows(DomainException.class,()->v.verify(f.sign(p),f.installation(),acceptedKey(),LicenceFixtures.NOW));}

}
