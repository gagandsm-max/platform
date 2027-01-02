package com.platform.core.domain.alert;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Access tokens for SMTP XOAUTH2 without a signed-in user: Microsoft 365 application
 * credentials, and Google Workspace service accounts acting for one mailbox.
 * Token addresses are fixed here; tenant input never chooses where a secret is sent.
 */
class MailOAuthTokens {

    static final String MICROSOFT_LOGIN = "https://login.microsoftonline.com/";
    static final String GOOGLE_TOKEN = "https://oauth2.googleapis.com/token";
    static final Pattern MICROSOFT_TENANT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]{0,254}");
    static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9-]{1,128}");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The two values Platform needs from a Google service account key file. */
    record ServiceAccount(String clientEmail, String privateKeyPem) {
        @Override
        public String toString() {
            return "ServiceAccount[key omitted]";
        }
    }

    private record Cached(String token, Instant expiresAt) {
    }

    private final HttpClient http;
    private final Clock clock;
    private final String microsoftLogin;
    private final String googleToken;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    MailOAuthTokens() {
        this(Clock.systemUTC(), MICROSOFT_LOGIN, GOOGLE_TOKEN);
    }

    MailOAuthTokens(Clock clock, String microsoftLogin, String googleToken) {
        this.http = HttpClient.newBuilder()
                .connectTimeout(TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.clock = clock;
        this.microsoftLogin = microsoftLogin;
        this.googleToken = googleToken;
    }

    String microsoft(String directory, String clientId, String clientSecret) {
        if (directory == null || !MICROSOFT_TENANT.matcher(directory).matches() || clientId == null) {
            throw new NotifyDeliveryException("SMTP_CONFIG_INVALID");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        form.put("client_id", clientId);
        form.put("client_secret", clientSecret);
        form.put("scope", "https://outlook.office365.com/.default");
        return cached(key("m", directory, clientId, clientSecret),
                () -> request(microsoftLogin + directory + "/oauth2/v2.0/token", form));
    }

    String google(String clientEmail, String privateKeyPem, String mailbox) {
        if (clientEmail == null || mailbox == null) {
            throw new NotifyDeliveryException("SMTP_CONFIG_INVALID");
        }
        return cached(key("g", clientEmail, mailbox, privateKeyPem), () -> {
            Instant now = clock.instant();
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("iss", clientEmail);
            claims.put("sub", mailbox);
            claims.put("scope", "https://mail.google.com/");
            claims.put("aud", googleToken);
            claims.put("iat", now.getEpochSecond());
            claims.put("exp", now.plusSeconds(3600).getEpochSecond());
            Map<String, String> form = new LinkedHashMap<>();
            form.put("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer");
            form.put("assertion", sign(claims, privateKeyPem));
            return request(googleToken, form);
        });
    }

    static ServiceAccount parseServiceAccount(String keyFile) {
        try {
            JsonNode node = JSON.readTree(keyFile);
            String email = node == null ? "" : node.path("client_email").asText("");
            String pem = node == null ? "" : node.path("private_key").asText("");
            if (email.indexOf('@') <= 0 || email.length() > 320) {
                throw new NotifyDeliveryException("SMTP_CONFIG_INVALID");
            }
            privateKey(pem);
            return new ServiceAccount(email, pem);
        } catch (JsonProcessingException ex) {
            throw new NotifyDeliveryException("SMTP_CONFIG_INVALID");
        }
    }

    private static PrivateKey privateKey(String pem) {
        try {
            String body = pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "");
            byte[] der = Base64.getMimeDecoder().decode(body.trim());
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new NotifyDeliveryException("SMTP_CONFIG_INVALID");
        }
    }

    private static String sign(Map<String, Object> claims, String privateKeyPem) {
        try {
            Base64.Encoder url = Base64.getUrlEncoder().withoutPadding();
            String unsigned = url.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8))
                    + "." + url.encodeToString(JSON.writeValueAsBytes(claims));
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(privateKey(privateKeyPem));
            signature.update(unsigned.getBytes(StandardCharsets.US_ASCII));
            return unsigned + "." + url.encodeToString(signature.sign());
        } catch (GeneralSecurityException | JsonProcessingException ex) {
            throw new NotifyDeliveryException("SMTP_CONFIG_INVALID");
        }
    }

    private String cached(String key, java.util.function.Supplier<Cached> fetch) {
        Cached current = cache.get(key);
        if (current != null && clock.instant().isBefore(current.expiresAt())) {
            return current.token();
        }
        Cached fresh = fetch.get();
        cache.put(key, fresh);
        cache.values().removeIf(entry -> !clock.instant().isBefore(entry.expiresAt()));
        return fresh.token();
    }

    private Cached request(String url, Map<String, String> form) {
        StringBuilder body = new StringBuilder();
        form.forEach((name, value) -> body.append(body.isEmpty() ? "" : "&")
                .append(name).append('=').append(URLEncoder.encode(value, StandardCharsets.UTF_8)));
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(TIMEOUT)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build(), HttpResponse.BodyHandlers.ofString());
            JsonNode node = response.statusCode() == 200 ? JSON.readTree(response.body()) : null;
            String token = node == null ? "" : node.path("access_token").asText("");
            if (token.isEmpty() || token.chars().anyMatch(c -> c < 0x21 || c > 0x7e)) {
                throw new NotifyDeliveryException("SMTP_OAUTH_TOKEN_FAILED");
            }
            // Renew a minute early so a token never expires between this check and the server reading it.
            long lifetime = Math.max(0, Math.min(3600, node.path("expires_in").asLong(0)) - 60);
            return new Cached(token, clock.instant().plusSeconds(lifetime));
        } catch (IOException ex) {
            throw new NotifyDeliveryException("SMTP_OAUTH_TOKEN_FAILED");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new NotifyDeliveryException("SMTP_OAUTH_TOKEN_FAILED");
        }
    }

    /** The secret is part of the key, as a digest, so a rotated secret fetches a new token. */
    private static String key(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(String.join("\0", parts).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
