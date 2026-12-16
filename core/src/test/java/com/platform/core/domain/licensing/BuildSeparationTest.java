package com.platform.core.domain.licensing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.provisioningprofile.QualifiedWorkloadModelService;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** Build-boundary controls; generated keys remain in test memory. Never lab admission evidence. */
class BuildSeparationTest {
 @Test void grantAuthorityExposesNoOptInBooleanConstructor() {
  assertThrows(NoSuchMethodException.class, () -> EffectiveGrantVerifier.class.getDeclaredConstructor(boolean.class));
 }
 @Test void workloadAuthorityExposesNoOptInBooleanConstructor() {
  assertThrows(NoSuchMethodException.class, () -> QualifiedWorkloadModelService.class.getDeclaredConstructor(NamedParameterJdbcTemplate.class,ObjectMapper.class,boolean.class));
 }
 @Test void alternateProtectedTypeCannotBeSelectedByAnArtifact() {
  var f=new LicenceFixtures(); var v=new EffectiveGrantVerifier();
  boolean engineering=EffectiveGrantVerifier.TYPE.equals("application/vnd.amrudai.licence.engineering.grant.v2+jws");
  String other=engineering ? "application/vnd.amrudai.licence.grant.v2+jws" : "application/vnd.amrudai.licence.engineering.grant.v2+jws";
  assertThrows(DomainException.class,()->v.verify(f.signRaw(f.payload(f.tenant,1).toString(),"ES256",other),f.installation(),f.trust(engineering),LicenceFixtures.NOW));
 }
 @Test void selectedDomainReallyReachesSignatureVerification() {
  var f=new LicenceFixtures(); var v=new EffectiveGrantVerifier();
  boolean engineering=EffectiveGrantVerifier.TYPE.equals("application/vnd.amrudai.licence.engineering.grant.v2+jws");
  String signed=f.sign(f.payload(f.tenant,1));
  assertDoesNotThrow(()->v.verify(signed,f.installation(),f.trust(engineering),LicenceFixtures.NOW));
  String[] s=signed.split("\\."); byte[] signature=Base64.getUrlDecoder().decode(s[2]); signature[0]^=1;
  var error=assertThrows(DomainException.class,()->v.verify(s[0]+"."+s[1]+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(signature),f.installation(),f.trust(engineering),LicenceFixtures.NOW));
  assertEquals("LICENCE_SIGNATURE_INVALID",error.getCode());
 }
 @Test void labProfileCannotBootAnUnadmittedBuild() {
  var app=new org.springframework.boot.SpringApplication(Object.class);
  app.setWebApplicationType(org.springframework.boot.WebApplicationType.NONE);
  var error=assertThrows(IllegalStateException.class,()->{try(var ignored=app.run("--spring.main.banner-mode=off","--spring.profiles.active=dev,identity,poc-engineering")) {}});
  assertTrue(error.getMessage().contains("RELEASE_BUILD_REJECTS_LAB_CONFIGURATION") || error.getMessage().contains("ENGINEERING_SPIKE_NOT_ADMITTED"));
 }
 @Test void labSwitchCannotBootAnUnadmittedBuild() {
  var app=new org.springframework.boot.SpringApplication(Object.class);
  app.setWebApplicationType(org.springframework.boot.WebApplicationType.NONE);
  var error=assertThrows(IllegalStateException.class,()->{try(var ignored=app.run("--spring.main.banner-mode=off","--platform.engineering.enabled=true")) {}});
  assertTrue(error.getMessage().contains("RELEASE_BUILD_REJECTS_LAB_CONFIGURATION") || error.getMessage().contains("ENGINEERING_SPIKE_NOT_ADMITTED"));
 }
}
