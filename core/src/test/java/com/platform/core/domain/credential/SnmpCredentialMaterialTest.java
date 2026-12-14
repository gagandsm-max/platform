package com.platform.core.domain.credential;
import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class SnmpCredentialMaterialTest {
 SnmpCredentialMaterial material(String context){return new SnmpCredentialMaterial("3",null,"operator","AUTH_PRIV","SHA256","synthetic-auth-secret","AES","synthetic-privacy-secret",context,false);}
 @Test void contextNameUsesSensorUtf8ByteLimit(){
  material("a".repeat(255)).validate();material("é".repeat(127)).validate();
  assertThrows(DomainException.class,()->material("a".repeat(256)).validate());
  assertThrows(DomainException.class,()->material("é".repeat(128)).validate());
 }
}
