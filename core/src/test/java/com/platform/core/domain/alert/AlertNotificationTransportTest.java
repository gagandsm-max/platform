package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlertNotificationTransportTest {

    @Test
    void webhookGuardBlocksTargetsThatReachThisServer() throws Exception {
        WebhookTargetGuard guard = new WebhookTargetGuard();
        assertEquals("WEBHOOK_TARGET_BLOCKED", blocked(guard, "http://127.0.0.1/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blocked(guard, "http://localhost/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blocked(guard, "http://[::1]/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blocked(guard, "file:///etc/passwd"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blocked(guard, "http://user:secret@example.test/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blocked(guard, "http://169.254.169.254/latest"));

        InetAddress remote = InetAddress.getByAddress(new byte[] { (byte) 203, 0, 113, 10 });
        WebhookTargetGuard allowing = new WebhookTargetGuard(host -> new InetAddress[] { remote }, Set.of());
        assertEquals("hooks.example.test", allowing.requireAllowed("https://hooks.example.test/alert").getHost());
    }

    @Test
    void smtpSenderDeliversWithoutPuttingTheLoginInErrors() throws Exception {
        String password = "mail-login-secret-value";
        try (SmtpStub stub = SmtpStub.start(false)) {
            SmtpMailSender sender = new SmtpMailSender();
            sender.send(new SmtpMailSender.Target(
                    "127.0.0.1", stub.port(), false, "mailer", password,
                    "alerts@example.test", "noc@example.test"
            ), "Alert OPEN: ping", "event=OPEN\n");
            assertTrue(stub.commands().stream().anyMatch(line -> line.startsWith("MAIL FROM:")));
            assertFalse(stub.commands().toString().contains(password));
            assertFalse(new SmtpMailSender.Target(
                    "127.0.0.1", stub.port(), false, "mailer", password,
                    "alerts@example.test", "noc@example.test"
            ).toString().contains(password));
        }

        try (SmtpStub stub = SmtpStub.start(true)) {
            NotifyDeliveryException failed = assertThrows(NotifyDeliveryException.class, () ->
                    new SmtpMailSender().send(new SmtpMailSender.Target(
                            "127.0.0.1", stub.port(), false, "mailer", password,
                            "alerts@example.test", "noc@example.test"
                    ), "Alert OPEN: ping", "event=OPEN\n"));
            assertEquals("SMTP_DELIVERY_FAILED", failed.code());
            assertFalse(String.valueOf(failed.getMessage()).contains(password));
            assertFalse(String.valueOf(failed).contains(password));
        }
    }

    @Test
    void webhookSenderRefusesLoopbackAndAcceptsAnAllowedTarget() throws Exception {
        WebhookSender blocked = new WebhookSender(new WebhookTargetGuard());
        DomainException denied = assertThrows(DomainException.class, () ->
                blocked.send("http://127.0.0.1:9/hook", "{\"event\":\"OPEN\"}"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", denied.getCode());

        try (WebhookStub stub = WebhookStub.start()) {
            InetAddress remote = InetAddress.getByAddress(new byte[] { (byte) 203, 0, 113, 10 });
            WebhookTargetGuard guard = new WebhookTargetGuard(host -> new InetAddress[] { remote }, Set.of());
            new WebhookSender(guard).send("http://127.0.0.1:" + stub.port() + "/hook", "{\"event\":\"OPEN\"}");
            assertEquals("{\"event\":\"OPEN\"}", stub.body());
        }
    }

    private static String blocked(WebhookTargetGuard guard, String url) {
        DomainException ex = assertThrows(DomainException.class, () -> guard.requireAllowed(url));
        return ex.getCode();
    }

    private static final class SmtpStub implements AutoCloseable {
        private final ServerSocket server;
        private final Thread thread;
        private final List<String> commands;
        private final AtomicReference<Exception> failure;

        private SmtpStub(ServerSocket server, Thread thread, List<String> commands, AtomicReference<Exception> failure) {
            this.server = server;
            this.thread = thread;
            this.commands = commands;
            this.failure = failure;
        }

        static SmtpStub start(boolean rejectAuth) throws Exception {
            ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            List<String> commands = new ArrayList<>();
            AtomicReference<Exception> failure = new AtomicReference<>();
            Thread thread = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII));
                    write(writer, "220 stub");
                    String line;
                    boolean data = false;
                    while ((line = reader.readLine()) != null) {
                        commands.add(line);
                        if (data) {
                            if (".".equals(line)) {
                                data = false;
                                write(writer, "250 queued");
                            }
                            continue;
                        }
                        if (line.startsWith("EHLO")) {
                            write(writer, "250-stub");
                            write(writer, "250 AUTH LOGIN");
                        } else if (line.equals("AUTH LOGIN")) {
                            write(writer, "334 VXNlcm5hbWU6");
                        } else if (commands.size() >= 2 && commands.get(commands.size() - 2).equals("AUTH LOGIN")) {
                            write(writer, "334 UGFzc3dvcmQ6");
                        } else if (rejectAuth && looksLikeSecret(commands)) {
                            write(writer, "535 rejected");
                            return;
                        } else if (line.startsWith("MAIL FROM:") || line.startsWith("RCPT TO:")) {
                            write(writer, "250 ok");
                        } else if (line.equals("DATA")) {
                            data = true;
                            write(writer, "354 go");
                        } else if (line.equals("QUIT")) {
                            write(writer, "221 bye");
                            return;
                        } else {
                            write(writer, "235 ok");
                        }
                    }
                } catch (Exception ex) {
                    failure.set(ex);
                }
            }, "smtp-stub");
            thread.setDaemon(true);
            thread.start();
            return new SmtpStub(server, thread, commands, failure);
        }

        private static boolean looksLikeSecret(List<String> commands) {
            return commands.stream().filter(line -> !line.startsWith("EHLO") && !line.equals("AUTH LOGIN")).count() >= 2;
        }

        int port() {
            return server.getLocalPort();
        }

        List<String> commands() throws Exception {
            thread.join(5_000L);
            if (failure.get() != null) {
                throw failure.get();
            }
            return List.copyOf(commands);
        }

        @Override
        public void close() throws Exception {
            server.close();
            thread.join(2_000L);
        }

        private static void write(BufferedWriter writer, String line) throws Exception {
            writer.write(line);
            writer.write("\r\n");
            writer.flush();
        }
    }

    private static final class WebhookStub implements AutoCloseable {
        private final com.sun.net.httpserver.HttpServer server;
        private final AtomicReference<String> body = new AtomicReference<>("");

        private WebhookStub(com.sun.net.httpserver.HttpServer server) {
            this.server = server;
        }

        static WebhookStub start() throws Exception {
            com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                    new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            WebhookStub stub = new WebhookStub(server);
            server.createContext("/hook", exchange -> {
                stub.body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            });
            server.start();
            return stub;
        }

        int port() {
            return server.getAddress().getPort();
        }

        String body() {
            return body.get();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
