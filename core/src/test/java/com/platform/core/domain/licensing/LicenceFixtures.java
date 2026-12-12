package com.platform.core.domain.licensing;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
/** Generated engineering-only keys; never loaded by a production configuration. */
final class LicenceFixtures {
 static final ObjectMapper JSON=new ObjectMapper();
 static final Instant NOW=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
 static final String MODULE="synthetic.fixture.module",METER="synthetic.fixture.entities";
 static final BigInteger N=new BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551",16);
 final UUID deployment=UUID.randomUUID(),tenant=UUID.randomUUID();final KeyPair keys;
 LicenceFixtures(){try{var g=KeyPairGenerator.getInstance("EC");g.initialize(new ECGenParameterSpec("secp256r1"));keys=g.generateKeyPair();}catch(Exception e){throw new IllegalStateException(e);}}
 EffectiveGrantVerifier.Installation installation(){return new EffectiveGrantVerifier.Installation(deployment,1,"a".repeat(64),"1.0.0",EffectiveGrantVerifier.PROFILE,1,NOW.plusSeconds(3600));}
 EffectiveGrantVerifier.TrustedKey trust(boolean synthetic){return new EffectiveGrantVerifier.TrustedKey("fixture-only","fixture-issuer","issuer.grant",(ECPublicKey)keys.getPublic(),1,synthetic,false,NOW.minusSeconds(3600),NOW.plusSeconds(7200));}
 ObjectNode payload(UUID tenant,long limit){var p=JSON.createObjectNode();p.put("schema_version","licence.grant.snapshot.v2.0");p.put("artifact_type","GRANT_SNAPSHOT");p.put("artifact_id",UUID.randomUUID().toString());p.put("issuer_authority_id","fixture-issuer");p.put("issued_at",NOW.minusSeconds(60).toString());p.put("not_before",NOW.minusSeconds(60).toString());p.put("deployment_uuid",deployment.toString());p.put("deployment_epoch","1");p.put("deployment_public_key_fingerprint","a".repeat(64));p.put("scope_kind",tenant==null?"DEPLOYMENT":"TENANT");if(tenant==null)p.putNull("tenant_uuid");else p.put("tenant_uuid",tenant.toString());p.put("stable_scope_id",UUID.randomUUID().toString());p.put("lineage_id",UUID.randomUUID().toString());p.put("scope_grant_revision","1");p.putNull("predecessor_revision");p.putNull("predecessor_artifact_hash");p.put("order_opaque_ref","fixture-order");p.put("usage_right_type","SUBSCRIPTION");p.put("expires_at",NOW.plusSeconds(1800).toString());p.putNull("maintenance_interval");var v=p.putObject("version_eligibility");v.put("min_inclusive","1.0.0");v.put("max_inclusive","1.0.0");p.putArray("module_grants").addObject().put("module_id",MODULE).put("enabled",true);p.putArray("meter_grants").addObject().put("meter_key",METER).put("unit","COUNT").put("limit",Long.toString(limit)).put("unlimited",false);p.put("approved_policy_revision","1");p.put("request_id",UUID.randomUUID().toString());p.put("request_digest","b".repeat(64));return p;}
 String sign(ObjectNode p){return signRaw(p.toString(),"ES256",EffectiveGrantVerifier.TYPE);}
 String signRaw(String payload,String alg,String type){try{String h=JSON.createObjectNode().put("alg",alg).put("kid","fixture-only").put("typ",type).toString();var b=Base64.getUrlEncoder().withoutPadding();String input=b.encodeToString(h.getBytes(StandardCharsets.UTF_8))+"."+b.encodeToString(payload.getBytes(StandardCharsets.UTF_8));var s=Signature.getInstance("SHA256withECDSAinP1363Format");s.initSign(keys.getPrivate());s.update(input.getBytes(StandardCharsets.US_ASCII));byte[] sig=s.sign();BigInteger low=new BigInteger(1,Arrays.copyOfRange(sig,32,64));if(low.compareTo(N.shiftRight(1))>0){byte[] value=N.subtract(low).toByteArray();Arrays.fill(sig,32,64,(byte)0);int length=Math.min(value.length,32);System.arraycopy(value,value.length-length,sig,64-length,length);}return input+"."+b.encodeToString(sig);}catch(Exception e){throw new IllegalStateException(e);}}
}
