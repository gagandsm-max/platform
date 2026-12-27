package com.platform.core.security.http;
import com.platform.core.security.authorization.*;
import com.platform.core.security.identity.ResolvedAuthenticatedIdentity;
import org.junit.jupiter.api.Test;
import java.util.Set;
import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.*;
class PlatformAuthenticationActorTest {
 @Test void authenticatedAuditNameIsCanonicalSubjectRatherThanContextObjectIdentity() {
  var principal=new PrincipalContext("canonical-subject-123",AuthenticationState.AUTHENTICATED,Set.of(),Set.of());
  var token=new PlatformAuthenticationToken(mock(ResolvedAuthenticatedIdentity.class),principal);
  assertEquals(principal.subjectId(),token.getName());
 }
}
