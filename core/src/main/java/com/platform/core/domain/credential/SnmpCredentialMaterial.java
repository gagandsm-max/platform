package com.platform.core.domain.credential;
import com.platform.core.domain.DomainException;
import java.util.*;
/** Write-only reusable material. Ordinary profile responses use publicParameters only. */
public record SnmpCredentialMaterial(String version,String community,String username,String securityLevel,
        String authProtocol,String authSecret,String privacyProtocol,String privacySecret,String contextName,
        boolean legacyAcknowledged) {
    @Override public String toString(){return "SnmpCredentialMaterial[REDACTED]";}
    public void validate() {
        if (!Set.of("1","2c","3").contains(version==null ? "" : version)) invalid();
        for (String s:Arrays.asList(community,username,authSecret,privacySecret,contextName))
            if (s!=null && (s.length()>1024 || s.chars().anyMatch(c->c==0 || c=='\r' || c=='\n'))) invalid();
        if (!"3".equals(version)) {
            if (community==null || community.isEmpty() || !legacyAcknowledged || username!=null || authSecret!=null || privacySecret!=null || securityLevel!=null || authProtocol!=null || privacyProtocol!=null || contextName!=null) invalid();
            return;
        }
        if (contextName!=null && contextName.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>255) invalid();
        if (community!=null || username==null || username.isBlank() || username.length()>64
                || !Set.of("NO_AUTH_NO_PRIV","AUTH_NO_PRIV","AUTH_PRIV").contains(securityLevel==null?"":securityLevel)) invalid();
        boolean auth=!"NO_AUTH_NO_PRIV".equals(securityLevel), privacy="AUTH_PRIV".equals(securityLevel);
        if (auth && (!Set.of("MD5","SHA1","SHA224","SHA256","SHA384","SHA512").contains(authProtocol==null?"":authProtocol)
                || authSecret==null || authSecret.length()<8)) invalid();
        if (!auth && (authSecret!=null || authProtocol!=null && !"NONE".equals(authProtocol))) invalid();
        if (privacy && (!Set.of("DES","AES","AES192","AES256","AES192C","AES256C").contains(privacyProtocol==null?"":privacyProtocol)
                || privacySecret==null || privacySecret.length()<8)) invalid();
        if (!privacy && (privacySecret!=null || privacyProtocol!=null && !"NONE".equals(privacyProtocol))) invalid();
        if ((!privacy || "MD5".equals(authProtocol) || "SHA1".equals(authProtocol) || "DES".equals(privacyProtocol)) && !legacyAcknowledged) invalid();
    }
    public Map<String,Object> publicParameters() {
        var m=new LinkedHashMap<String,Object>();m.put("version",version);m.put("legacyAcknowledged",legacyAcknowledged);
        if ("3".equals(version)) {m.put("username",username);m.put("securityLevel",securityLevel);m.put("authProtocol",authProtocol==null?"NONE":authProtocol);m.put("privacyProtocol",privacyProtocol==null?"NONE":privacyProtocol);m.put("contextName",contextName==null?"":contextName);}
        return Map.copyOf(m);
    }
    private static void invalid(){throw new DomainException("VALIDATION_FAILED","SNMP credential configuration is invalid; legacy modes require explicit acknowledgment");}
}
