package com.platform.core.domain.licensing;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.platform.core.domain.DomainException;
import java.math.BigInteger;
import java.nio.*;
import java.nio.charset.*;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;
import java.time.*;
import java.util.*;

/** Customer-only verifier of the recovered S1 grant profile. No issuer key or synthetic fallback. */
public final class EffectiveGrantVerifier {
    public static final String PROFILE="amrudai.licence.wire.v0.1.0-s1-candidate";
    public static final String TYPE="application/vnd.amrudai.licence.grant.v2+jws";
    private static final BigInteger ORDER=new BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551",16);
    private static final ObjectMapper JSON=new ObjectMapper(JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16).maxStringLength(131072).build()).build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    public record Installation(UUID deploymentId,long epoch,String proofKeySha256,String productVersion,String wireProfile,long trustRevision,Instant clockVerifiedUntil) {}
    public record TrustedKey(String kid,String issuer,String purpose,ECPublicKey publicKey,long revision,boolean synthetic,boolean revoked,Instant validFrom,Instant validUntil) {}
    public record Meter(String unit,Long limit,boolean unlimited) {}
    public record Grant(UUID scopeId,UUID tenantId,UUID lineageId,long revision,Long predecessorRevision,String predecessorHash,
                        String artifactHash,Instant issuedAt,Instant validFrom,Instant expiresAt,Map<String,Boolean> modules,Map<String,Meter> meters,String payload) {
        public Grant {modules=Map.copyOf(modules);meters=Map.copyOf(meters);}
        public boolean pollingPermitted(Instant now){return !now.isBefore(validFrom)&&(expiresAt==null||now.isBefore(expiresAt.plus(Duration.ofDays(15))));}
        public boolean newActivationPermitted(Instant now){return !now.isBefore(validFrom)&&(expiresAt==null||now.isBefore(expiresAt));}
    }
    private final boolean engineering;
    public EffectiveGrantVerifier(){this(false);}
    // Package-private, tests only. Ordinary production construction always rejects synthetic roots.
    EffectiveGrantVerifier(boolean engineering){this.engineering=engineering;}
    public String keyId(String compact){try{return text(header(segments(compact)[0]),"kid");}catch(DomainException ex){throw ex;}catch(Exception ex){throw denied("LICENCE_FORMAT_INVALID");}}
    public Grant verify(String compact,Installation installation,TrustedKey key,Instant now){
        try {
            if(installation==null||!PROFILE.equals(installation.wireProfile())||!now.isBefore(installation.clockVerifiedUntil()))throw denied("LICENCE_TRUST_UNAVAILABLE");
            String[] parts=segments(compact);JsonNode h=header(parts[0]);
            if(key==null||!key.kid().equals(text(h,"kid"))||!"issuer.grant".equals(key.purpose())||key.revoked()
                ||key.revision()!=installation.trustRevision()||(!engineering&&key.synthetic())
                ||now.isBefore(key.validFrom())||!now.isBefore(key.validUntil()))throw denied("LICENCE_TRUST_INVALID");
            byte[] payload=decode(parts[1],131072),sig=decode(parts[2],64);
            if(sig.length!=64)throw denied("LICENCE_SIGNATURE_INVALID");
            AlgorithmParameters parameters=AlgorithmParameters.getInstance("EC");parameters.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec expected=parameters.getParameterSpec(ECParameterSpec.class),actual=key.publicKey().getParams();
            if(!actual.getOrder().equals(ORDER)||!actual.getCurve().equals(expected.getCurve())||!actual.getGenerator().equals(expected.getGenerator())||actual.getCofactor()!=1)throw denied("LICENCE_SIGNATURE_INVALID");
            BigInteger r=new BigInteger(1,Arrays.copyOfRange(sig,0,32)),s=new BigInteger(1,Arrays.copyOfRange(sig,32,64));
            if(r.signum()<=0||r.compareTo(ORDER)>=0||s.signum()<=0||s.compareTo(ORDER.shiftRight(1))>0)throw denied("LICENCE_SIGNATURE_INVALID");
            Signature verifier=Signature.getInstance("SHA256withECDSAinP1363Format");verifier.initVerify(key.publicKey());
            verifier.update((parts[0]+"."+parts[1]).getBytes(StandardCharsets.US_ASCII));
            if(!verifier.verify(sig))throw denied("LICENCE_SIGNATURE_INVALID");
            JsonNode p=parse(payload);strict(p,Set.of("schema_version","artifact_type","artifact_id","issuer_authority_id","issued_at","not_before","deployment_uuid","deployment_epoch","deployment_public_key_fingerprint","scope_kind","tenant_uuid","stable_scope_id","lineage_id","scope_grant_revision","predecessor_revision","predecessor_artifact_hash","order_opaque_ref","usage_right_type","expires_at","maintenance_interval","version_eligibility","module_grants","meter_grants","approved_policy_revision","request_id","request_digest"),Set.of("signed_authorization_refs"));
            if(!"licence.grant.snapshot.v2.0".equals(text(p,"schema_version"))||!"GRANT_SNAPSHOT".equals(text(p,"artifact_type"))
                ||!key.issuer().equals(text(p,"issuer_authority_id"))||!installation.deploymentId().equals(uuid(p,"deployment_uuid"))
                ||installation.epoch()!=decimal(p,"deployment_epoch",false)||!installation.proofKeySha256().equals(hash(p,"deployment_public_key_fingerprint")))throw denied("LICENCE_IDENTITY_INVALID");
            uuid(p,"artifact_id");uuid(p,"request_id");hash(p,"request_digest");text(p,"order_opaque_ref");decimal(p,"approved_policy_revision",false);
            Instant issued=time(p,"issued_at"),from=time(p,"not_before"),expiry=null;
            if(issued.isAfter(now))throw denied("LICENCE_TIME_INVALID");
            String right=text(p,"usage_right_type");
            if("SUBSCRIPTION".equals(right)){expiry=time(p,"expires_at");if(!expiry.isAfter(from))throw denied("LICENCE_TIME_INVALID");}
            else if(!"PERPETUAL".equals(right)||!p.get("expires_at").isNull())throw denied("LICENCE_RIGHT_INVALID");
            String scope=text(p,"scope_kind");UUID tenant=null;
            if("TENANT".equals(scope))tenant=uuid(p,"tenant_uuid");else if(!"DEPLOYMENT".equals(scope)||!p.get("tenant_uuid").isNull())throw denied("LICENCE_SCOPE_INVALID");
            JsonNode version=p.get("version_eligibility");strict(version,Set.of("min_inclusive","max_inclusive"),Set.of());
            if(compareVersion(installation.productVersion(),text(version,"min_inclusive"))<0||compareVersion(installation.productVersion(),text(version,"max_inclusive"))>0)throw denied("LICENCE_VERSION_INVALID");
            JsonNode maintenance=p.get("maintenance_interval");if(!maintenance.isNull()){strict(maintenance,Set.of("not_before","expires_at"),Set.of());if(!time(maintenance,"expires_at").isAfter(time(maintenance,"not_before")))throw denied("LICENCE_TIME_INVALID");}
            Map<String,Boolean> modules=new HashMap<>();for(JsonNode m:array(p,"module_grants")){strict(m,Set.of("module_id","enabled"),Set.of());if(text(m,"module_id").length()>64||!m.get("enabled").isBoolean()||modules.put(text(m,"module_id"),m.get("enabled").booleanValue())!=null)throw denied("LICENCE_CATALOGUE_INVALID");}
            Map<String,Meter> meters=new HashMap<>();for(JsonNode m:array(p,"meter_grants")){strict(m,Set.of("meter_key","unit","limit","unlimited"),Set.of());String unit=text(m,"unit");if(text(m,"meter_key").length()>64)throw denied("LICENCE_CATALOGUE_INVALID");if(!Set.of("COUNT","BYTE").contains(unit)||!m.get("unlimited").isBoolean())throw denied("LICENCE_CATALOGUE_INVALID");boolean unlimited=m.get("unlimited").booleanValue();Long limit=unlimited?null:decimal(m,"limit",false);if(unlimited&&!m.get("limit").isNull())throw denied("LICENCE_CATALOGUE_INVALID");if(meters.put(text(m,"meter_key"),new Meter(unit,limit,unlimited))!=null)throw denied("LICENCE_CATALOGUE_INVALID");}
            Long predecessor=p.get("predecessor_revision").isNull()?null:decimal(p,"predecessor_revision",true);String predecessorHash=predecessor==null?null:hash(p,"predecessor_artifact_hash");
            long revision=decimal(p,"scope_grant_revision",true);if(predecessor==null?!p.get("predecessor_artifact_hash").isNull():predecessor>=revision)throw denied("LICENCE_REVISION_INVALID");
            if(p.has("signed_authorization_refs")&&p.get("signed_authorization_refs").size()>32)throw denied("LICENCE_FORMAT_INVALID");
            if(p.has("signed_authorization_refs"))for(JsonNode a:array(p,"signed_authorization_refs")){strict(a,Set.of("authorization_id","purpose","digest"),Set.of());uuid(a,"authorization_id");text(a,"purpose");hash(a,"digest");}
            return new Grant(uuid(p,"stable_scope_id"),tenant,uuid(p,"lineage_id"),revision,predecessor,predecessorHash,sha256(compact),issued,from,expiry,modules,meters,new String(payload,StandardCharsets.UTF_8));
        }catch(DomainException ex){throw ex;}catch(Exception ex){throw denied("LICENCE_INVALID");}
    }
    static String sha256(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException ex){throw new IllegalStateException(ex);}}
    static DomainException denied(String code){return new DomainException(code,"Verified effective licence authority is required");}
    private static String[] segments(String compact){if(compact==null||compact.length()>262144||!compact.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"))throw denied("LICENCE_FORMAT_INVALID");return compact.split("\\.",-1);}
    private static byte[] decode(String part,int maximum){byte[] b=Base64.getUrlDecoder().decode(part);if(b.length==0||b.length>maximum||!Base64.getUrlEncoder().withoutPadding().encodeToString(b).equals(part))throw denied("LICENCE_FORMAT_INVALID");return b;}
    private static JsonNode header(String part){JsonNode h=parse(decode(part,1024));strict(h,Set.of("alg","kid","typ"),Set.of());if(!"ES256".equals(text(h,"alg"))||!TYPE.equals(text(h,"typ")))throw denied("LICENCE_PROFILE_UNSUPPORTED");return h;}
    private static JsonNode parse(byte[] value){try{StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(value));return JSON.readTree(value);}catch(Exception ex){throw denied("LICENCE_FORMAT_INVALID");}}
    private static void strict(JsonNode n,Set<String> required,Set<String> optional){if(n==null||!n.isObject())throw denied("LICENCE_FORMAT_INVALID");Set<String> fields=new HashSet<>();n.fieldNames().forEachRemaining(fields::add);if(!fields.containsAll(required)||fields.stream().anyMatch(f->!required.contains(f)&&!optional.contains(f)))throw denied("LICENCE_FORMAT_INVALID");}
    private static String text(JsonNode n,String field){JsonNode v=n.get(field);if(v==null||!v.isTextual()||v.textValue().isBlank()||v.textValue().length()>128||v.textValue().chars().anyMatch(c->c<32))throw denied("LICENCE_FORMAT_INVALID");return v.textValue();}
    private static long decimal(JsonNode n,String f,boolean positive){String v=text(n,f);if(!v.matches(positive?"[1-9][0-9]*":"0|[1-9][0-9]*"))throw denied("LICENCE_FORMAT_INVALID");return Long.parseLong(v);}
    private static UUID uuid(JsonNode n,String f){String v=text(n,f);if(!v.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))throw denied("LICENCE_FORMAT_INVALID");return UUID.fromString(v);}
    private static String hash(JsonNode n,String f){String v=text(n,f);if(!v.matches("[0-9a-f]{64}"))throw denied("LICENCE_FORMAT_INVALID");return v;}
    private static Instant time(JsonNode n,String f){String v=text(n,f);if(!v.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z"))throw denied("LICENCE_TIME_INVALID");return Instant.parse(v);}
    private static JsonNode array(JsonNode n,String f){JsonNode a=n.get(f);if(a==null||!a.isArray()||a.size()>256)throw denied("LICENCE_FORMAT_INVALID");return a;}
    private static int compareVersion(String a,String b){String[] x=a.split("\\.",-1),y=b.split("\\.",-1);if(x.length!=3||y.length!=3)throw denied("LICENCE_VERSION_INVALID");for(int i=0;i<3;i++)if(!x[i].matches("0|[1-9][0-9]*")||!y[i].matches("0|[1-9][0-9]*"))throw denied("LICENCE_VERSION_INVALID");for(int i=0;i<3;i++){int c=new BigInteger(x[i]).compareTo(new BigInteger(y[i]));if(c!=0)return c;}return 0;}
}
