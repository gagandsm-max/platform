package com.platform.core.domain.credential;

import com.platform.core.domain.DomainException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.security.*;
import java.util.*;

/** Existing Core secret-store implementation seam; no bundled KMS or generated production key. */
@Component
public class CredentialCipher {
    private final String keyFile;
    private final SecureRandom random = new SecureRandom();
    public CredentialCipher(@Value("${platform.credentials.key-file:}") String keyFile) { this.keyFile=keyFile; }
    public record Sealed(String keyId, byte[] nonce, byte[] ciphertext) {
        public Sealed { nonce=nonce.clone();ciphertext=ciphertext.clone(); }
        @Override public byte[] nonce(){return nonce.clone();}
        @Override public byte[] ciphertext(){return ciphertext.clone();}
        @Override public String toString(){return "Sealed[REDACTED]";}
    }
    public Sealed encrypt(UUID tenant,UUID profile,long revision,byte[] plain) {
        if (plain==null || plain.length==0 || plain.length>16384) throw unavailable();
        byte[] key=loadKey();
        try {
            byte[] nonce=new byte[12];random.nextBytes(nonce);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,nonce));
            cipher.updateAAD(aad(tenant,profile,revision));
            return new Sealed(keyId(key),nonce,cipher.doFinal(plain));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {throw unavailable();}
        finally {Arrays.fill(key,(byte)0);}
    }
    public byte[] decrypt(UUID tenant,UUID profile,long revision,Sealed sealed) {
        byte[] key=loadKey();
        try {
            if (sealed==null || !MessageDigest.isEqual(keyId(key).getBytes(StandardCharsets.US_ASCII),sealed.keyId().getBytes(StandardCharsets.US_ASCII))
                    || sealed.nonce().length!=12 || sealed.ciphertext().length<17 || sealed.ciphertext().length>16400) throw unavailable();
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,sealed.nonce()));
            cipher.updateAAD(aad(tenant,profile,revision));return cipher.doFinal(sealed.ciphertext());
        } catch (GeneralSecurityException | IllegalArgumentException ex) {throw unavailable();}
        finally {Arrays.fill(key,(byte)0);}
    }
    private byte[] loadKey() {
        try {
            if (keyFile==null || keyFile.isBlank()) throw unavailable();
            Path path=Path.of(keyFile);
            if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw unavailable();
            var permissions=Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS);
            if (!permissions.contains(PosixFilePermission.OWNER_READ) || permissions.stream().anyMatch(p->p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"))) throw unavailable();
            try (var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
                byte[] key=input.readNBytes(33);
                if (key.length!=32) {Arrays.fill(key,(byte)0);throw unavailable();}
                return key;
            }
        } catch (java.io.IOException | UnsupportedOperationException | SecurityException | java.nio.file.InvalidPathException ex) {throw unavailable();}
    }
    private static byte[] aad(UUID tenant,UUID profile,long revision) {
        if (tenant==null || profile==null || revision<1) throw unavailable();
        return ("PlatformCredential/v1|"+tenant+"|"+profile+"|"+revision).getBytes(StandardCharsets.US_ASCII);
    }
    private static String keyId(byte[] key) throws GeneralSecurityException {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key));}
    private static DomainException unavailable(){return new DomainException("CREDENTIAL_STORE_UNAVAILABLE","Credential store is unavailable or integrity verification failed");}
}
