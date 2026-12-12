package com.platform.core.domain.credential;
import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class CredentialCipherTest {
    @TempDir Path dir;
    Path key() throws Exception { Path key=dir.resolve("synthetic-key"); Files.write(key,new byte[32]);Files.setPosixFilePermissions(key,PosixFilePermissions.fromString("rw-------"));return key; }
    @Test void ciphertextIsAuthenticatedAndBoundToTenantProfileAndVersion() throws Exception {
        var cipher=new CredentialCipher(key().toString());var tenant=UUID.randomUUID();var profile=UUID.randomUUID();
        byte[] plain="synthetic-test-secret-not-for-product".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var sealed=cipher.encrypt(tenant,profile,1,plain);
        assertFalse(Arrays.equals(plain,sealed.ciphertext()));assertArrayEquals(plain,cipher.decrypt(tenant,profile,1,sealed));
        assertThrows(DomainException.class,()->cipher.decrypt(UUID.randomUUID(),profile,1,sealed));
        assertThrows(DomainException.class,()->cipher.decrypt(tenant,UUID.randomUUID(),1,sealed));
        assertThrows(DomainException.class,()->cipher.decrypt(tenant,profile,2,sealed));
        byte[] modified=sealed.ciphertext().clone();modified[0]^=1;
        assertThrows(DomainException.class,()->cipher.decrypt(tenant,profile,1,new CredentialCipher.Sealed(sealed.keyId(),sealed.nonce(),modified)));
    }
    @Test void encryptionUsesFreshNonceAndRejectsMissingOrPermissiveKey() throws Exception {
        var path=key();var cipher=new CredentialCipher(path.toString());var tenant=UUID.randomUUID();var profile=UUID.randomUUID();
        var first=cipher.encrypt(tenant,profile,1,new byte[]{1});var second=cipher.encrypt(tenant,profile,1,new byte[]{1});
        assertFalse(Arrays.equals(first.nonce(),second.nonce()));
        assertThrows(DomainException.class,()->new CredentialCipher("").encrypt(tenant,profile,1,new byte[]{1}));
        Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(DomainException.class,()->cipher.encrypt(tenant,profile,1,new byte[]{1}));
    }
    @Test void keyChangeSymlinkAndMalformedEnvelopeFailClosed() throws Exception {
        var path=key();var cipher=new CredentialCipher(path.toString());var tenant=UUID.randomUUID();var profile=UUID.randomUUID();
        var sealed=cipher.encrypt(tenant,profile,1,new byte[]{1});Files.write(path,new byte[31]);
        assertThrows(DomainException.class,()->cipher.decrypt(tenant,profile,1,sealed));
        Files.write(path,new byte[32]);var link=dir.resolve("link");Files.createSymbolicLink(link,path);
        assertThrows(DomainException.class,()->new CredentialCipher(link.toString()).encrypt(tenant,profile,1,new byte[]{1}));
    }
}
