package com.platform.core.api;
import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class CredentialProfileRevisionTest {
 @Test void revisionRequiresSingleQuotedPositiveVersion(){
  assertEquals(3,CredentialProfileController.revision("\"3\""));
  for(String value:new String[]{null,"3","\"0\"","W/\"3\"","*","\"-1\"","\"1\",\"2\""})
   assertThrows(DomainException.class,()->CredentialProfileController.revision(value));
 }
}
