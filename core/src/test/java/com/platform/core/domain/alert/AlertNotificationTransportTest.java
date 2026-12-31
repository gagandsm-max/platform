package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.ncm.SecretSealer;
import com.platform.core.persistence.AlertNotifyRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlertNotificationTransportTest {

    @TempDir
    Path tempDir;

    @Test
    void unifiedGuardBlocksLoopbackLinkLocalGatewayServiceNetAndAllowsInstallerCidrsOnly() throws Exception {
        InetAddress selfIp = InetAddress.getByAddress(new byte[] { (byte) 172, 18, 0, 2 });
        InetAddress gatewayIp = InetAddress.getByAddress(new byte[] { (byte) 172, 18, 0, 1 });
        InetAddress siblingContainer = InetAddress.getByAddress(new byte[] { (byte) 172, 18, 0, 5 });
        InetAddress unallowlistedPrivate = InetAddress.getByAddress(new byte[] { (byte) 192, (byte) 168, 50, 10 });
        InetAddress allowlistedPrivate = InetAddress.getByAddress(new byte[] { 10, 40, 0, 25 });
        InetAddress ulaPrivate = InetAddress.getByName("fd00::25");
        InetAddress publicRemote = InetAddress.getByAddress(new byte[] { (byte) 203, 0, 113, 10 });

        WebhookTargetGuard guard = new WebhookTargetGuard(
                host -> switch (host) {
                    case "mail.corp.test", "hook.corp.test" -> new InetAddress[] { allowlistedPrivate };
                    case "private.unlisted.test" -> new InetAddress[] { unallowlistedPrivate };
                    case "ula.test" -> new InetAddress[] { ulaPrivate };
                    case "gateway.test" -> new InetAddress[] { gatewayIp };
                    case "db.sneaky.test" -> new InetAddress[] { siblingContainer };
                    case "dual.sneaky.test" -> new InetAddress[] { publicRemote, siblingContainer };
                    default -> new InetAddress[] { publicRemote };
                },
                Set.of(selfIp),
                List.of(WebhookTargetGuard.CidrBlock.parse("172.18.0.0/16")),
                Set.of(gatewayIp),
                // Even if an installer mistakenly listed 172.16.0.0/12, own service subnet and gateway remain blocked.
                WebhookTargetGuard.parseCidrs("10.40.0.0/24,172.16.0.0/12")
        );

        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://127.0.0.1/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://localhost/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://[::1]/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "file:///etc/passwd"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://user:secret@example.test/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://169.254.169.254/latest"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://clickhouse:8123/?query=select+1"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://postgres:5432/"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://host.docker.internal/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://gateway.test/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://172.18.0.5/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://db.sneaky.test/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://dual.sneaky.test/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://private.unlisted.test/hook"));
        assertEquals("WEBHOOK_TARGET_BLOCKED", blockedWebhook(guard, "http://ula.test/hook"));

        assertEquals("SMTP_TARGET_BLOCKED", blockedSmtp(guard, "127.0.0.1", 587));
        assertEquals("SMTP_TARGET_BLOCKED", blockedSmtp(guard, "169.254.169.254", 587));
        assertEquals("SMTP_TARGET_BLOCKED", blockedSmtp(guard, "postgres", 587));
        assertEquals("SMTP_TARGET_BLOCKED", blockedSmtp(guard, "172.18.0.1", 587));
        assertEquals("SMTP_TARGET_BLOCKED", blockedSmtp(guard, "172.18.0.5", 587));
        assertEquals("SMTP_TARGET_BLOCKED", blockedSmtp(guard, "private.unlisted.test", 587));

        assertEquals(allowlistedPrivate, guard.resolveAndCheckWebhook("https://hook.corp.test/alert").address());
        assertEquals(allowlistedPrivate, guard.resolveAndCheckSmtp("mail.corp.test", 587).address());
        assertEquals(publicRemote, guard.resolveAndCheckWebhook("https://hooks.example.test/alert").address());

        // Linux /proc/net/route default gateway parser extracts 172.18.0.1 from little-endian 010012AC.
        InetAddress parsedGw = WebhookTargetGuard.parseProcRouteGateway(
                "eth0\t00000000\t010012AC\t0003\t0\t0\t0\t00000000\t0\t0\t0",
                ByteOrder.LITTLE_ENDIAN
        );
        assertEquals(gatewayIp, parsedGw);
    }

    @Test
    void smtpSenderRefusesCleartextAuthWithoutStartTls() {
        SmtpMailSender sender = new SmtpMailSender();
        NotifyDeliveryException ex = assertThrows(NotifyDeliveryException.class, () ->
                sender.send(new SmtpMailSender.Target(
                        "smtp.example.test", 587, false, "mailer", "secret-pass",
                        "alerts@example.test", "noc@example.test"
                ), "Alert OPEN", "event=OPEN\n"));
        assertEquals("SMTP_TLS_REQUIRED", ex.code());
    }

    @Test
    void smtpSenderVerifiesStartTlsCertificateAndHostnameAndProtectsSecret() throws Exception {
        String password = "mail-login-secret-value";
        InetAddress checkedIp = InetAddress.getByAddress(new byte[] { (byte) 198, 51, 100, 40 });
        WebhookTargetGuard guard = new WebhookTargetGuard(host -> new InetAddress[] { checkedIp }, Set.of());

        TlsFixture matchingTls = buildTlsFixture("mail.customer.test");
        try (SmtpStub stub = SmtpStub.start(true, false, matchingTls.sslContext())) {
            SmtpMailSender sender = new SmtpMailSender(
                    guard,
                    matchingTls.sslContext().getSocketFactory(),
                    pinnedBridge(checkedIp, stub.port()),
                    Duration.ofSeconds(5)
            );
            SmtpMailSender.Target target = new SmtpMailSender.Target(
                    "mail.customer.test", stub.port(), true, "mailer", password,
                    "alerts@example.test", "noc@example.test"
            );
            sender.send(target, "Alert OPEN: ping", "event=OPEN\n");
            assertTrue(stub.commands().stream().anyMatch(line -> line.startsWith("MAIL FROM:")));
            assertFalse(stub.commands().toString().contains(password));
            assertFalse(target.toString().contains(password));
        }

        // Cert from same trusted CA but for a different hostname must fail endpoint identification.
        TlsFixture wrongNameTls = buildTlsFixture("other.attacker.test");
        try (SmtpStub stub = SmtpStub.start(true, false, wrongNameTls.sslContext())) {
            SmtpMailSender sender = new SmtpMailSender(
                    guard,
                    wrongNameTls.sslContext().getSocketFactory(),
                    pinnedBridge(checkedIp, stub.port()),
                    Duration.ofSeconds(5)
            );
            NotifyDeliveryException mismatch = assertThrows(NotifyDeliveryException.class, () ->
                    sender.send(new SmtpMailSender.Target(
                            "mail.customer.test", stub.port(), true, "mailer", password,
                            "alerts@example.test", "noc@example.test"
                    ), "Alert OPEN: ping", "event=OPEN\n"));
            assertEquals("SMTP_DELIVERY_FAILED", mismatch.code());
            assertFalse(String.valueOf(mismatch).contains(password));
        }
    }

    @Test
    void webhookAndSmtpConnectOnlyToGuardCheckedPinnedIpAndRejectRedirects() throws Exception {
        InetAddress checkedIp = InetAddress.getByAddress(new byte[] { (byte) 198, 51, 100, 77 });
        InetAddress rebindLoopback = InetAddress.getLoopbackAddress();
        AtomicInteger dnsCalls = new AtomicInteger();
        WebhookTargetGuard rebindingGuard = new WebhookTargetGuard(
                host -> dnsCalls.getAndIncrement() == 0
                        ? new InetAddress[] { checkedIp }
                        : new InetAddress[] { rebindLoopback },
                Set.of()
        );

        try (WebhookStub stub = WebhookStub.start(204)) {
            AtomicReference<InetAddress> connectedIp = new AtomicReference<>();
            WebhookSender sender = new WebhookSender(
                    rebindingGuard,
                    (SSLSocketFactory) SSLSocketFactory.getDefault(),
                    (address, port, timeoutMs) -> {
                        connectedIp.set(address);
                        Socket socket = new Socket();
                        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), stub.port()), timeoutMs);
                        return socket;
                    },
                    Duration.ofSeconds(5)
            );
            sender.send("https://hooks.example.test/hook".replace("https://", "http://"), "{\"event\":\"OPEN\"}");
            assertEquals(1, dnsCalls.get());
            assertEquals(checkedIp, connectedIp.get());
            assertEquals("{\"event\":\"OPEN\"}", stub.body());
        }

        // Redirect status (302) must be rejected without following Location.
        try (WebhookStub redirectStub = WebhookStub.start(302)) {
            WebhookTargetGuard staticGuard = new WebhookTargetGuard(host -> new InetAddress[] { checkedIp }, Set.of());
            WebhookSender sender = new WebhookSender(
                    staticGuard,
                    (SSLSocketFactory) SSLSocketFactory.getDefault(),
                    pinnedWebhookBridge(checkedIp, redirectStub.port()),
                    Duration.ofSeconds(5)
            );
            assertEquals("WEBHOOK_DELIVERY_FAILED", assertThrows(NotifyDeliveryException.class, () ->
                    sender.send("http://hooks.example.test/hook", "{\"event\":\"OPEN\"}")).code());
        }

        // SMTP pinning check: resolves once and passes checked IP to socket connector.
        AtomicInteger smtpDnsCalls = new AtomicInteger();
        WebhookTargetGuard smtpRebindingGuard = new WebhookTargetGuard(
                host -> smtpDnsCalls.getAndIncrement() == 0
                        ? new InetAddress[] { checkedIp }
                        : new InetAddress[] { rebindLoopback },
                Set.of()
        );
        try (SmtpStub stub = SmtpStub.start(false, false, null)) {
            AtomicReference<InetAddress> smtpConnected = new AtomicReference<>();
            SmtpMailSender smtpSender = new SmtpMailSender(
                    smtpRebindingGuard,
                    (SSLSocketFactory) SSLSocketFactory.getDefault(),
                    (address, port, timeoutMs) -> {
                        smtpConnected.set(address);
                        Socket socket = new Socket();
                        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), stub.port()), timeoutMs);
                        return socket;
                    },
                    Duration.ofSeconds(5)
            );
            smtpSender.send(new SmtpMailSender.Target(
                    "smtp.example.test", stub.port(), false, null, null,
                    "alerts@example.test", "noc@example.test"
            ), "Alert OPEN", "event=OPEN\n");
            assertEquals(1, smtpDnsCalls.get());
            assertEquals(checkedIp, smtpConnected.get());
        }
    }

    @Test
    void smtpSenderEnforcesOverallDeadlineAndBoundedLineAndContinuationCount() throws Exception {
        InetAddress checkedIp = InetAddress.getByAddress(new byte[] { (byte) 198, 51, 100, 88 });
        WebhookTargetGuard guard = new WebhookTargetGuard(host -> new InetAddress[] { checkedIp }, Set.of());

        // Trickled 220 banner slower than overall 200ms deadline fails cleanly within 800ms.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread slowPeer = new Thread(() -> {
                try (Socket client = server.accept()) {
                    OutputStream out = client.getOutputStream();
                    byte[] partial = "220 ".getBytes(StandardCharsets.US_ASCII);
                    for (byte b : partial) {
                        out.write(b);
                        out.flush();
                        Thread.sleep(60);
                    }
                    Thread.sleep(1_000);
                } catch (Exception ignored) {
                }
            }, "smtp-trickle");
            slowPeer.setDaemon(true);
            slowPeer.start();
            SmtpMailSender sender = new SmtpMailSender(
                    guard,
                    (SSLSocketFactory) SSLSocketFactory.getDefault(),
                    pinnedBridge(checkedIp, server.getLocalPort()),
                    Duration.ofMillis(180)
            );
            long startedNs = System.nanoTime();
            assertEquals("SMTP_DELIVERY_FAILED", assertThrows(NotifyDeliveryException.class, () ->
                    sender.send(new SmtpMailSender.Target(
                            "smtp.example.test", server.getLocalPort(), false, null, null,
                            "alerts@example.test", "noc@example.test"
                    ), "Alert", "body\n")).code());
            assertTrue(Duration.ofNanos(System.nanoTime() - startedNs).toMillis() < 900);
        }

        // Unbounded SMTP banner line (> 1024 bytes without newline) is aborted immediately.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread hugeLinePeer = new Thread(() -> {
                try (Socket client = server.accept()) {
                    OutputStream out = client.getOutputStream();
                    out.write("220 ".getBytes(StandardCharsets.US_ASCII));
                    out.write("A".repeat(2048).getBytes(StandardCharsets.US_ASCII));
                    out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                } catch (Exception ignored) {
                }
            }, "smtp-huge-line");
            hugeLinePeer.setDaemon(true);
            hugeLinePeer.start();
            SmtpMailSender sender = new SmtpMailSender(
                    guard,
                    (SSLSocketFactory) SSLSocketFactory.getDefault(),
                    pinnedBridge(checkedIp, server.getLocalPort()),
                    Duration.ofSeconds(2)
            );
            assertEquals("SMTP_DELIVERY_FAILED", assertThrows(NotifyDeliveryException.class, () ->
                    sender.send(new SmtpMailSender.Target(
                            "smtp.example.test", server.getLocalPort(), false, null, null,
                            "alerts@example.test", "noc@example.test"
                    ), "Alert", "body\n")).code());
        }
    }

    @Test
    void webhookSenderEnforcesOverallDeadlineOnTrickledResponseBody() throws Exception {
        InetAddress checkedIp = InetAddress.getByAddress(new byte[] { (byte) 198, 51, 100, 99 });
        WebhookTargetGuard guard = new WebhookTargetGuard(host -> new InetAddress[] { checkedIp }, Set.of());

        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread trickler = new Thread(() -> {
                try (Socket client = server.accept()) {
                    BufferedReader req = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                    String line;
                    while ((line = req.readLine()) != null && !line.isEmpty()) {
                        // consume headers
                    }
                    OutputStream out = client.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 4000\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    for (int i = 0; i < 20; i++) {
                        out.write('x');
                        out.flush();
                        Thread.sleep(50);
                    }
                } catch (Exception ignored) {
                }
            }, "webhook-trickle");
            trickler.setDaemon(true);
            trickler.start();

            WebhookSender sender = new WebhookSender(
                    guard,
                    (SSLSocketFactory) SSLSocketFactory.getDefault(),
                    pinnedWebhookBridge(checkedIp, server.getLocalPort()),
                    Duration.ofMillis(200)
            );
            long startedNs = System.nanoTime();
            assertEquals("WEBHOOK_DELIVERY_FAILED", assertThrows(NotifyDeliveryException.class, () ->
                    sender.send("http://hooks.example.test/hook", "{\"event\":\"OPEN\"}")).code());
            assertTrue(Duration.ofNanos(System.nanoTime() - startedNs).toMillis() < 900);
        }
    }

    @Test
    void multiWorkerDrainDoesNotHoldUpFastTenantOnSlowTenant() throws Exception {
        Path keyFile = tempDir.resolve("worker.key");
        Files.write(keyFile, "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        SecretSealer sealer = new SecretSealer(keyFile.toString());
        InetAddress checkedIp = InetAddress.getByAddress(new byte[] { (byte) 198, 51, 100, 55 });
        WebhookTargetGuard guard = new WebhookTargetGuard(host -> new InetAddress[] { checkedIp }, Set.of());

        UUID slowTenant = UUID.fromString("018f0e0a-0000-7000-8000-0000000000c1");
        UUID fastTenant = UUID.fromString("018f0e0a-0000-7000-8000-0000000000c2");
        UUID slowAlert = UUID.fromString("018f0e0a-0000-7000-8000-0000000000d1");
        UUID fastAlert = UUID.fromString("018f0e0a-0000-7000-8000-0000000000d2");

        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch slowRelease = new CountDownLatch(1);
        CountDownLatch fastDelivered = new CountDownLatch(1);
        CopyOnWriteArrayList<UUID> deliveredIds = new CopyOnWriteArrayList<>();

        AlertNotifyRepository memoryRepo = new AlertNotifyRepository(null) {
            private int claimedOnce = 0;

            @Override
            public void failExhausted(Instant now, int maxAttempts) {
            }

            @Override
            public synchronized List<Delivery> claimDue(Instant now, int limit, int maxAttempts) {
                if (claimedOnce++ > 0) {
                    return List.of();
                }
                return List.of(
                        new Delivery(UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1"),
                                slowTenant, slowAlert, "OPEN", "WEBHOOK", "SENDING", 1),
                        new Delivery(UUID.fromString("018f0e0a-0000-7000-8000-0000000000e2"),
                                fastTenant, fastAlert, "OPEN", "WEBHOOK", "SENDING", 1)
                );
            }

            @Override
            public Optional<Config> findConfig(UUID tenantId) {
                return Optional.of(new Config(tenantId, false, null, null, true, null, null, null, null,
                        null, null, true,
                        tenantId.equals(slowTenant) ? "https://slow.example.test/hook" : "https://fast.example.test/hook"));
            }

            @Override
            public Optional<AlertNotice> findAlert(UUID tenantId, UUID alertId) {
                return Optional.of(new AlertNotice(alertId, tenantId, UUID.randomUUID(),
                        "Link down", "HIGH", "OPEN"));
            }

            @Override
            public void markDelivered(UUID deliveryId, Instant now) {
                deliveredIds.add(deliveryId);
                if (deliveryId.equals(UUID.fromString("018f0e0a-0000-7000-8000-0000000000e2"))) {
                    fastDelivered.countDown();
                }
            }
        };

        AlertNotificationService service = new AlertNotificationService(
                memoryRepo,
                sealer,
                guard,
                Clock.systemUTC(),
                (target, subject, body) -> { },
                (url, body) -> {
                    if (url.contains("slow.example.test")) {
                        slowEntered.countDown();
                        try {
                            slowRelease.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                },
                2
        );

        AlertNotifyWorker worker = new AlertNotifyWorker(service, true, 2, Duration.ofMillis(20));
        worker.run(null);
        try {
            assertTrue(slowEntered.await(3, TimeUnit.SECONDS));
            assertTrue(fastDelivered.await(3, TimeUnit.SECONDS), "fast tenant waited on slow tenant");
            slowRelease.countDown();
        } finally {
            worker.stop();
            service.shutdown();
        }
        assertTrue(deliveredIds.contains(UUID.fromString("018f0e0a-0000-7000-8000-0000000000e2")));
    }

    @Test
    void tlsTrickledHandshakeAndResponseEnforceOverallDeadlineAcrossBothSenders() throws Exception {
        InetAddress checkedIp = InetAddress.getByAddress(new byte[] { (byte) 198, 51, 100, 66 });
        WebhookTargetGuard guard = new WebhookTargetGuard(host -> new InetAddress[] { checkedIp }, Set.of());

        // 1. HTTPS webhook trickled TLS handshake: 1 byte every 80ms < 250ms socket timeout -> timer cuts it off.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread trickler = new Thread(() -> {
                try (Socket client = server.accept()) {
                    byte[] clientHello = new byte[256];
                    client.getInputStream().read(clientHello);
                    OutputStream out = client.getOutputStream();
                    // Minimal incomplete TLS ServerHello header trickled slowly so each read sees bytes within soTimeout.
                    byte[] record = { 0x16, 0x03, 0x03, 0x00, 0x40, 0x02, 0x00, 0x00, 0x3c };
                    for (byte b : record) {
                        out.write(b);
                        out.flush();
                        Thread.sleep(70);
                    }
                    Thread.sleep(2_000);
                } catch (Exception ignored) {
                }
            }, "https-handshake-trickle");
            trickler.setDaemon(true);
            trickler.start();

            WebhookSender sender = new WebhookSender(
                    guard,
                    (SSLSocketFactory) SSLSocketFactory.getDefault(),
                    pinnedWebhookBridge(checkedIp, server.getLocalPort()),
                    Duration.ofMillis(220)
            );
            long startedNs = System.nanoTime();
            assertEquals("WEBHOOK_DELIVERY_FAILED", assertThrows(NotifyDeliveryException.class, () ->
                    sender.send("https://hooks.example.test/hook", "{\"event\":\"OPEN\"}")).code());
            assertTrue(Duration.ofNanos(System.nanoTime() - startedNs).toMillis() < 1_000);
        }

        // 2. SMTP STARTTLS trickled TLS handshake: timer cuts off handshake within deadline.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread trickler = new Thread(() -> {
                try (Socket client = server.accept()) {
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                    OutputStream out = client.getOutputStream();
                    out.write("220 stub\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    reader.readLine(); // EHLO
                    out.write("250-stub\r\n250 STARTTLS\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    reader.readLine(); // STARTTLS
                    out.write("220 ready\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    client.getInputStream().read(new byte[256]);
                    byte[] record = { 0x16, 0x03, 0x03, 0x00, 0x40, 0x02, 0x00, 0x00, 0x3c };
                    for (byte b : record) {
                        out.write(b);
                        out.flush();
                        Thread.sleep(70);
                    }
                    Thread.sleep(2_000);
                } catch (Exception ignored) {
                }
            }, "smtp-handshake-trickle");
            trickler.setDaemon(true);
            trickler.start();

            SmtpMailSender sender = new SmtpMailSender(
                    guard,
                    (SSLSocketFactory) SSLSocketFactory.getDefault(),
                    pinnedBridge(checkedIp, server.getLocalPort()),
                    Duration.ofMillis(220)
            );
            long startedNs = System.nanoTime();
            assertEquals("SMTP_DELIVERY_FAILED", assertThrows(NotifyDeliveryException.class, () ->
                    sender.send(new SmtpMailSender.Target(
                            "mail.customer.test", server.getLocalPort(), true, "mailer", "secret",
                            "alerts@example.test", "noc@example.test"
                    ), "Alert OPEN", "event=OPEN\n")).code());
            assertTrue(Duration.ofNanos(System.nanoTime() - startedNs).toMillis() < 1_000);
        }

        // 3. HTTPS webhook trickled TLS response body after valid TLS handshake.
        TlsFixture webhookTls = buildTlsFixture("hooks.example.test");
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread responder = new Thread(() -> {
                try (Socket raw = server.accept();
                     SSLSocket tls = (SSLSocket) webhookTls.sslContext().getSocketFactory()
                             .createSocket(raw, null, raw.getPort(), true)) {
                    tls.setUseClientMode(false);
                    tls.startHandshake();
                    BufferedReader req = new BufferedReader(
                            new InputStreamReader(tls.getInputStream(), StandardCharsets.US_ASCII));
                    String line;
                    while ((line = req.readLine()) != null && !line.isEmpty()) {
                        // consume headers
                    }
                    OutputStream out = tls.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 4000\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    for (int i = 0; i < 30; i++) {
                        out.write('a');
                        out.flush();
                        Thread.sleep(60);
                    }
                } catch (Exception ignored) {
                }
            }, "https-body-trickle");
            responder.setDaemon(true);
            responder.start();

            WebhookSender sender = new WebhookSender(
                    guard,
                    webhookTls.sslContext().getSocketFactory(),
                    pinnedWebhookBridge(checkedIp, server.getLocalPort()),
                    Duration.ofMillis(250)
            );
            long startedNs = System.nanoTime();
            assertEquals("WEBHOOK_DELIVERY_FAILED", assertThrows(NotifyDeliveryException.class, () ->
                    sender.send("https://hooks.example.test/hook", "{\"event\":\"OPEN\"}")).code());
            assertTrue(Duration.ofNanos(System.nanoTime() - startedNs).toMillis() < 1_000);
        }

        // 4. SMTP STARTTLS trickled response inside TLS session.
        TlsFixture smtpTls = buildTlsFixture("mail.customer.test");
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread responder = new Thread(() -> {
                try (Socket raw = server.accept()) {
                    BufferedReader plainIn = new BufferedReader(
                            new InputStreamReader(raw.getInputStream(), StandardCharsets.US_ASCII));
                    OutputStream plainOut = raw.getOutputStream();
                    plainOut.write("220 stub\r\n".getBytes(StandardCharsets.US_ASCII));
                    plainOut.flush();
                    plainIn.readLine(); // EHLO
                    plainOut.write("250-stub\r\n250 STARTTLS\r\n".getBytes(StandardCharsets.US_ASCII));
                    plainOut.flush();
                    plainIn.readLine(); // STARTTLS
                    plainOut.write("220 ready\r\n".getBytes(StandardCharsets.US_ASCII));
                    plainOut.flush();
                    try (SSLSocket tls = (SSLSocket) smtpTls.sslContext().getSocketFactory()
                            .createSocket(raw, null, raw.getPort(), true)) {
                        tls.setUseClientMode(false);
                        tls.startHandshake();
                        BufferedReader tlsIn = new BufferedReader(
                                new InputStreamReader(tls.getInputStream(), StandardCharsets.US_ASCII));
                        OutputStream tlsOut = tls.getOutputStream();
                        tlsIn.readLine(); // EHLO inside TLS
                        for (int i = 0; i < 30; i++) {
                            tlsOut.write(("250-slow-" + i + "\r\n").getBytes(StandardCharsets.US_ASCII));
                            tlsOut.flush();
                            Thread.sleep(60);
                        }
                    }
                } catch (Exception ignored) {
                }
            }, "smtp-tls-body-trickle");
            responder.setDaemon(true);
            responder.start();

            SmtpMailSender sender = new SmtpMailSender(
                    guard,
                    smtpTls.sslContext().getSocketFactory(),
                    pinnedBridge(checkedIp, server.getLocalPort()),
                    Duration.ofMillis(250)
            );
            long startedNs = System.nanoTime();
            assertEquals("SMTP_DELIVERY_FAILED", assertThrows(NotifyDeliveryException.class, () ->
                    sender.send(new SmtpMailSender.Target(
                            "mail.customer.test", server.getLocalPort(), true, "mailer", "secret",
                            "alerts@example.test", "noc@example.test"
                    ), "Alert OPEN", "event=OPEN\n")).code());
            assertTrue(Duration.ofNanos(System.nanoTime() - startedNs).toMillis() < 1_000);
        }
    }

    @Test
    void drainDueTimesOutBoundedWaitAndDoesNotReclaimRunningDelivery() throws Exception {
        Path keyFile = tempDir.resolve("in-flight.key");
        Files.write(keyFile, "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        SecretSealer sealer = new SecretSealer(keyFile.toString());
        InetAddress checkedIp = InetAddress.getByAddress(new byte[] { (byte) 198, 51, 100, 67 });
        WebhookTargetGuard guard = new WebhookTargetGuard(host -> new InetAddress[] { checkedIp }, Set.of());

        UUID tenant = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1");
        UUID alertId = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f2");
        UUID deliveryId = UUID.fromString("018f0e0a-0000-7000-8000-0000000000f3");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        List<Collection<UUID>> observedExcludes = new ArrayList<>();

        AlertNotifyRepository repo = new AlertNotifyRepository(null) {
            @Override
            public void failExhausted(Instant now, int maxAttempts, Collection<UUID> excludeIds) {
            }

            @Override
            public synchronized List<Delivery> claimDue(
                    Instant now, int limit, int maxAttempts, Collection<UUID> excludeIds
            ) {
                observedExcludes.add(List.copyOf(excludeIds));
                if (excludeIds.contains(deliveryId)) {
                    return List.of();
                }
                return List.of(new Delivery(deliveryId, tenant, alertId, "OPEN", "WEBHOOK", "SENDING", 1));
            }

            @Override
            public Optional<Config> findConfig(UUID tenantId) {
                return Optional.of(new Config(tenantId, false, null, null, true, null, null, null, null,
                        null, null, true, "https://hooks.example.test/hook"));
            }

            @Override
            public Optional<AlertNotice> findAlert(UUID tenantId, UUID id) {
                return Optional.of(new AlertNotice(id, tenantId, UUID.randomUUID(), "Link down", "HIGH", "OPEN"));
            }
        };

        AlertNotificationService service = new AlertNotificationService(
                repo,
                sealer,
                guard,
                Clock.systemUTC(),
                (target, subject, body) -> { },
                (url, body) -> {
                    calls.incrementAndGet();
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                },
                2,
                Duration.ofMillis(120)
        );
        try {
            long startedNs = System.nanoTime();
            service.drainDue();
            assertTrue(Duration.ofNanos(System.nanoTime() - startedNs).toMillis() < 800, "drainDue waited too long");
            assertTrue(entered.await(2, TimeUnit.SECONDS));

            // Second poll while delivery is still running must exclude deliveryId and never re-run it.
            service.drainDue();
            assertEquals(1, calls.get());
            assertTrue(observedExcludes.size() >= 2 && observedExcludes.get(1).contains(deliveryId));
        } finally {
            release.countDown();
            service.shutdown();
        }
    }

    private static SmtpMailSender.SocketConnector pinnedBridge(InetAddress expectedIp, int actualLoopbackPort) {
        return (address, port, timeoutMs) -> connectPinnedLoopback(expectedIp, address, actualLoopbackPort, timeoutMs);
    }

    private static WebhookSender.SocketConnector pinnedWebhookBridge(InetAddress expectedIp, int actualLoopbackPort) {
        return (address, port, timeoutMs) -> connectPinnedLoopback(expectedIp, address, actualLoopbackPort, timeoutMs);
    }

    private static Socket connectPinnedLoopback(
            InetAddress expectedIp, InetAddress actualIp, int actualLoopbackPort, int timeoutMs
    ) throws java.io.IOException {
        assertEquals(expectedIp, actualIp);
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), actualLoopbackPort), timeoutMs);
        return socket;
    }

    private TlsFixture buildTlsFixture(String dnsSan) throws Exception {
        Path p12 = Files.createTempFile(tempDir, "smtp-", ".p12");
        Files.deleteIfExists(p12);
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process proc = new ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias", "smtp",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-sigalg", "SHA256withRSA",
                "-dname", "CN=" + dnsSan,
                "-ext", "SAN=dns:" + dnsSan,
                "-validity", "2",
                "-storetype", "PKCS12",
                "-keystore", p12.toString(),
                "-storepass", "changeit",
                "-keypass", "changeit"
        ).redirectErrorStream(true).start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, proc.waitFor(), "keytool failed: " + output);

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(p12)) {
            ks.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return new TlsFixture(sslContext);
    }

    private record TlsFixture(SSLContext sslContext) {
    }

    private static String blockedWebhook(WebhookTargetGuard guard, String url) {
        DomainException ex = assertThrows(DomainException.class, () -> guard.requireAllowed(url));
        return ex.getCode();
    }

    private static String blockedSmtp(WebhookTargetGuard guard, String host, int port) {
        DomainException ex = assertThrows(DomainException.class, () -> guard.requireAllowedSmtp(host, port));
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

        static SmtpStub start(boolean startTls, boolean rejectAuth, SSLContext tlsContext) throws Exception {
            ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            List<String> commands = new ArrayList<>();
            AtomicReference<Exception> failure = new AtomicReference<>();
            Thread thread = new Thread(() -> {
                try (Socket raw = server.accept()) {
                    Socket socket = raw;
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
                        if (line.equals("STARTTLS") && startTls) {
                            write(writer, "220 ready");
                            SSLSocket ssl = (SSLSocket) tlsContext.getSocketFactory()
                                    .createSocket(socket, null, socket.getPort(), true);
                            ssl.setUseClientMode(false);
                            ssl.startHandshake();
                            socket = ssl;
                            reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                            writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII));
                        } else if (line.startsWith("EHLO")) {
                            write(writer, "250-stub");
                            if (startTls) {
                                write(writer, "250-STARTTLS");
                            }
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

        static WebhookStub start(int statusCode) throws Exception {
            com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            WebhookStub stub = new WebhookStub(server);
            server.createContext("/hook", exchange -> {
                stub.body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (statusCode == 302) {
                    exchange.getResponseHeaders().add("Location", "http://127.0.0.1/internal");
                }
                exchange.sendResponseHeaders(statusCode, -1);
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
