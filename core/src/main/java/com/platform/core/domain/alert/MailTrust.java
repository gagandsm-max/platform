package com.platform.core.domain.alert;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;

/**
 * Adds a customer's own certificate authority for their mail server, on top of the
 * standard public authorities. Certificate and hostname checks stay on.
 */
final class MailTrust {

    static final int MAX_PEM_BYTES = 32 * 1024;

    private MailTrust() {
    }

    static Collection<? extends Certificate> parse(String pem) {
        try {
            if (pem == null || pem.length() > MAX_PEM_BYTES) {
                throw new NotifyDeliveryException("SMTP_CA_INVALID");
            }
            Collection<? extends Certificate> certificates = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
            if (certificates.isEmpty()) {
                throw new NotifyDeliveryException("SMTP_CA_INVALID");
            }
            return certificates;
        } catch (GeneralSecurityException ex) {
            throw new NotifyDeliveryException("SMTP_CA_INVALID");
        }
    }

    static SSLSocketFactory socketFactory(String pem) {
        Collection<? extends Certificate> extra = parse(pem);
        try {
            TrustManagerFactory standard = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            standard.init((KeyStore) null);
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int index = 0;
            for (TrustManager manager : standard.getTrustManagers()) {
                if (manager instanceof X509TrustManager x509) {
                    for (X509Certificate issuer : x509.getAcceptedIssuers()) {
                        store.setCertificateEntry("public-" + index++, issuer);
                    }
                }
            }
            for (Certificate certificate : extra) {
                store.setCertificateEntry("customer-" + index++, certificate);
            }
            TrustManagerFactory combined = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            combined.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, combined.getTrustManagers(), null);
            return context.getSocketFactory();
        } catch (GeneralSecurityException | IOException ex) {
            throw new NotifyDeliveryException("SMTP_CA_INVALID");
        }
    }
}
