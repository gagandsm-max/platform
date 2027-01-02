package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every supported mail connection and sign-in mode against local stand-ins, never a real provider. */
class MailDeliveryModesTest {

    private static final String HOST = "mail.customer.test";

    @TempDir
    Path dir;

    @Test
    void implicitTlsWithAPrivateAuthorityAndPlainOnlyServer() throws Exception {
        Tls tls = tls();
        try (Relay relay = Relay.start(tls.context(), true, "250-relay\r\n250 AUTH PLAIN\r\n")) {
            send(relay, new SmtpMailSender.Target(HOST, relay.port(), SmtpMailSender.Security.TLS,
                    SmtpMailSender.Auth.PASSWORD, "mailer@example.test", "login-secret",
                    "alerts@example.test", "noc@example.test", tls.pem()), "Alert OPEN", ".first\nsecond\n");
            relay.await();
            String auth = relay.line("AUTH PLAIN ");
            assertEquals("\0mailer@example.test\0login-secret",
                    new String(Base64.getDecoder().decode(auth.substring(11)), StandardCharsets.UTF_8));
            assertTrue(relay.line("EHLO ").startsWith("EHLO ["));
            String message = relay.message();
            assertTrue(message.contains("Date: "));
            assertTrue(message.contains("Message-ID: <"));
            assertTrue(message.contains("Content-Transfer-Encoding: 7bit\r\n\r\n..first\r\nsecond\r\n"));
            assertFalse(message.replace("\r\n", "").contains("\n"), "bare line feed on the wire");
        }
    }

    @Test
    void privateAuthorityIsRefusedWhenNotConfigured() throws Exception {
        try (Relay relay = Relay.start(tls().context(), true, "250 relay\r\n")) {
            NotifyDeliveryException refused = assertThrows(NotifyDeliveryException.class, () -> send(relay,
                    new SmtpMailSender.Target(HOST, relay.port(), SmtpMailSender.Security.TLS,
                            SmtpMailSender.Auth.PASSWORD, null, null,
                            "alerts@example.test", "noc@example.test", null), "Alert", "body"));
            assertEquals("SMTP_DELIVERY_FAILED", refused.code());
        }
    }

    @Test
    void xoauth2SignInAndRejectedLoginHaveTheirOwnCode() throws Exception {
        Tls tls = tls();
        try (Relay relay = Relay.start(tls.context(), true, "250-relay\r\n250 AUTH XOAUTH2\r\n")) {
            send(relay, new SmtpMailSender.Target(HOST, relay.port(), SmtpMailSender.Security.TLS,
                    SmtpMailSender.Auth.XOAUTH2, "mailer@example.test", "access-token",
                    "alerts@example.test", "noc@example.test", tls.pem()), "Alert", "body");
            relay.await();
            assertEquals("user=mailer@example.test\u0001auth=Bearer access-token\u0001\u0001", new String(
                    Base64.getDecoder().decode(relay.line("AUTH XOAUTH2 ").substring(13)), StandardCharsets.UTF_8));
        }
        try (Relay relay = Relay.start(tls.context(), true, "250 relay\r\n")) {
            relay.rejectLogin();
            NotifyDeliveryException refused = assertThrows(NotifyDeliveryException.class, () -> send(relay,
                    new SmtpMailSender.Target(HOST, relay.port(), SmtpMailSender.Security.TLS,
                            SmtpMailSender.Auth.XOAUTH2, "mailer@example.test", "access-token",
                            "alerts@example.test", "noc@example.test", tls.pem()), "Alert", "body"));
            assertEquals("SMTP_AUTH_FAILED", refused.code());
        }
    }

    @Test
    void unauthenticatedInternalRelayNeedsNoTlsAndNonAsciiIsEncoded() throws Exception {
        try (Relay relay = Relay.start(null, false, "250 relay\r\n")) {
            send(relay, new SmtpMailSender.Target(HOST, relay.port(), false, null, null,
                    "alerts@example.test", "noc@example.test"), "Störung " + "ü".repeat(60), "Gerät down");
            relay.await();
            assertTrue(relay.commands.stream().noneMatch(line -> line.startsWith("AUTH")));
            String message = relay.message();
            assertTrue(message.contains("Subject: =?UTF-8?B?"));
            assertTrue(message.contains("Content-Transfer-Encoding: base64"));
            String body = message.substring(message.indexOf("\r\n\r\n") + 4).trim();
            assertEquals("Gerät down", new String(Base64.getMimeDecoder().decode(body), StandardCharsets.UTF_8));
        }
    }

    @Test
    void microsoftAndGoogleTokensAreRequestedOnceAndSigned() throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        AtomicInteger issued = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().getPath() + "?"
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = ("{\"access_token\":\"token-" + issued.incrementAndGet() + "\",\"expires_in\":3600}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            MailOAuthTokens tokens = new MailOAuthTokens(Clock.systemUTC(), base + "/ms/", base + "/google");

            assertEquals("token-1", tokens.microsoft("contoso.example", "app-id", "client secret&x"));
            assertEquals("token-1", tokens.microsoft("contoso.example", "app-id", "client secret&x"));
            assertEquals("token-2", tokens.microsoft("contoso.example", "app-id", "rotated"));
            assertTrue(requests.get(0).startsWith("/ms/contoso.example/oauth2/v2.0/token?grant_type=client_credentials"));
            assertTrue(requests.get(0).contains("client_secret=client+secret%26x"));

            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            String pem = "-----BEGIN PRIVATE KEY-----\n"
                    + Base64.getMimeEncoder().encodeToString(pair.getPrivate().getEncoded())
                    + "\n-----END PRIVATE KEY-----\n";
            String keyFile = new ObjectMapper().writeValueAsString(java.util.Map.of(
                    "client_email", "robot@project.example", "private_key", pem));
            MailOAuthTokens.ServiceAccount account = MailOAuthTokens.parseServiceAccount(keyFile);
            assertFalse(account.toString().contains("PRIVATE"));

            assertEquals("token-3", tokens.google(account.clientEmail(), account.privateKeyPem(), "mailer@example.test"));
            String assertion = URLDecoder.decode(requests.get(2).split("assertion=")[1], StandardCharsets.UTF_8);
            String[] parts = assertion.split("\\.");
            Signature verify = Signature.getInstance("SHA256withRSA");
            verify.initVerify(pair.getPublic());
            verify.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            assertTrue(verify.verify(Base64.getUrlDecoder().decode(parts[2])));
            JsonNode claims = new ObjectMapper().readTree(Base64.getUrlDecoder().decode(parts[1]));
            assertEquals("robot@project.example", claims.get("iss").asText());
            assertEquals("mailer@example.test", claims.get("sub").asText());
            assertEquals(base + "/google", claims.get("aud").asText());

            assertThrows(NotifyDeliveryException.class, () ->
                    tokens.microsoft("evil.example/path?", "app-id", "secret"));
            assertEquals(3, requests.size());
        } finally {
            server.stop(0);
        }
    }

    private static void send(Relay relay, SmtpMailSender.Target target, String subject, String body) throws Exception {
        InetAddress checked = InetAddress.getByAddress(new byte[] { (byte) 198, 51, 100, 7 });
        new SmtpMailSender(
                new WebhookTargetGuard(host -> new InetAddress[] { checked }, Set.of()),
                (SSLSocketFactory) SSLSocketFactory.getDefault(),
                (address, port, timeout) -> {
                    Socket socket = new Socket();
                    socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port()), timeout);
                    return socket;
                },
                Duration.ofSeconds(5)
        ).send(target, subject, body);
    }

    private record Tls(SSLContext context, String pem) {
    }

    private Tls tls() throws Exception {
        Path store = Files.createTempFile(dir, "relay", ".p12");
        Files.delete(store);
        Process keytool = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "relay", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=" + HOST, "-ext", "SAN=dns:" + HOST,
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", "changeit")
                .redirectErrorStream(true).start();
        keytool.getInputStream().readAllBytes();
        assertTrue(keytool.waitFor(30, TimeUnit.SECONDS) && keytool.exitValue() == 0, "keytool failed");
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        manager.init(keys, "changeit".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(manager.getKeyManagers(), null, null);
        String pem = "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder().encodeToString(keys.getCertificate("relay").getEncoded())
                + "\n-----END CERTIFICATE-----\n";
        return new Tls(context, pem);
    }

    /** A one-connection mail server that records what it was sent. */
    private static final class Relay implements AutoCloseable {
        private final ServerSocket server;
        private final Thread thread;
        private final List<String> commands = new CopyOnWriteArrayList<>();
        private final List<String> data = new CopyOnWriteArrayList<>();
        private volatile boolean rejectLogin;

        private Relay(ServerSocket server, SSLContext tls, boolean implicit, String ehloReply) {
            this.server = server;
            this.thread = new Thread(() -> serve(tls, implicit, ehloReply), "test-relay");
            thread.setDaemon(true);
            thread.start();
        }

        static Relay start(SSLContext tls, boolean implicit, String ehloReply) throws IOException {
            return new Relay(new ServerSocket(0, 1, InetAddress.getLoopbackAddress()), tls, implicit, ehloReply);
        }

        int port() {
            return server.getLocalPort();
        }

        void rejectLogin() {
            rejectLogin = true;
        }

        void await() throws InterruptedException {
            thread.join(5_000);
        }

        String line(String prefix) {
            return commands.stream().filter(line -> line.startsWith(prefix)).findFirst().orElseThrow();
        }

        String message() {
            return String.join("\n", new ArrayList<>(data));
        }

        private void serve(SSLContext tls, boolean implicit, String ehloReply) {
            try (Socket accepted = server.accept()) {
                Socket socket = accepted;
                if (implicit) {
                    SSLSocket secured = (SSLSocket) tls.getSocketFactory()
                            .createSocket(accepted, HOST, accepted.getPort(), true);
                    secured.setUseClientMode(false);
                    secured.startHandshake();
                    socket = secured;
                }
                OutputStream out = socket.getOutputStream();
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                reply(out, "220 relay\r\n");
                String line;
                while ((line = in.readLine()) != null) {
                    commands.add(line);
                    if (line.startsWith("EHLO")) {
                        reply(out, ehloReply);
                    } else if (line.startsWith("AUTH")) {
                        reply(out, rejectLogin ? "535 no\r\n" : "235 ok\r\n");
                    } else if (line.equals("DATA")) {
                        reply(out, "354 go\r\n");
                        readData(socket);
                        reply(out, "250 stored\r\n");
                    } else if (line.equals("QUIT")) {
                        reply(out, "221 bye\r\n");
                        return;
                    } else {
                        reply(out, "250 ok\r\n");
                    }
                    if (line.equals("DATA")) {
                        in = new BufferedReader(
                                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    }
                }
            } catch (IOException ignored) {
                // The client closing early is part of the refusal cases.
            }
        }

        /** Reads the message byte for byte so line endings can be checked. */
        private void readData(Socket socket) throws IOException {
            StringBuilder raw = new StringBuilder();
            InputStream in = socket.getInputStream();
            int next;
            while (!raw.toString().endsWith("\r\n.\r\n") && (next = in.read()) >= 0) {
                raw.append((char) next);
            }
            data.add(raw.substring(0, Math.max(0, raw.length() - 3)));
        }

        private static void reply(OutputStream out, String text) throws IOException {
            out.write(text.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}
