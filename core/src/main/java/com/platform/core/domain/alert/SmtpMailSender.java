package com.platform.core.domain.alert;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;

/**
 * Minimal SMTP sender using the JDK only.
 * Enforces STARTTLS hostname verification, refuses cleartext logins,
 * checks and pins destination IP addresses through the unified guard,
 * and bounds reply line length/count plus overall delivery time.
 */
public class SmtpMailSender {

    static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(10);
    static final int MAX_LINE_BYTES = 1024;
    static final int MAX_REPLY_LINES = 64;

    @FunctionalInterface
    interface SocketConnector {
        Socket connect(InetAddress address, int port, int timeoutMs) throws IOException;
    }

    public record Target(
            String host,
            int port,
            boolean startTls,
            String username,
            String password,
            String mailFrom,
            String mailTo
    ) {
        @Override
        public String toString() {
            return "SmtpTarget[host omitted, login omitted]";
        }
    }

    private final WebhookTargetGuard guard;
    private final SSLSocketFactory sslSocketFactory;
    private final SocketConnector connector;
    private final Duration totalDeadline;

    public SmtpMailSender() {
        this(new WebhookTargetGuard());
    }

    public SmtpMailSender(WebhookTargetGuard guard) {
        this(guard, (SSLSocketFactory) SSLSocketFactory.getDefault(), defaultConnector(), DEFAULT_DEADLINE);
    }

    SmtpMailSender(
            WebhookTargetGuard guard,
            SSLSocketFactory sslSocketFactory,
            SocketConnector connector,
            Duration totalDeadline
    ) {
        this.guard = Objects.requireNonNull(guard);
        this.sslSocketFactory = Objects.requireNonNull(sslSocketFactory);
        this.connector = Objects.requireNonNull(connector);
        this.totalDeadline = Objects.requireNonNull(totalDeadline);
    }

    public void send(Target target, String subject, String body) {
        if (target == null || blank(target.host()) || target.port() < 1 || target.port() > 65535
                || !safeAddress(target.mailFrom()) || !safeAddress(target.mailTo())
                || hasBreak(subject) || hasBreak(target.host())) {
            throw new NotifyDeliveryException("SMTP_CONFIG_INVALID");
        }
        if (!blank(target.username()) && !target.startTls()) {
            throw new NotifyDeliveryException("SMTP_TLS_REQUIRED");
        }
        WebhookTargetGuard.PinnedSmtp pinned = guard.resolveAndCheckSmtp(target.host(), target.port());
        long deadlineNanos = System.nanoTime() + Math.max(1L, totalDeadline.toNanos());
        Socket socket = null;
        try {
            socket = connector.connect(pinned.address(), pinned.port(), remainingMillis(deadlineNanos));
            socket.setSoTimeout(remainingMillis(deadlineNanos));
            InputStream in = socket.getInputStream();
            BufferedWriter writer = writer(socket);
            expect(socket, in, deadlineNanos, 220);
            ehlo(socket, in, writer, deadlineNanos);
            if (target.startTls()) {
                command(socket, writer, deadlineNanos, "STARTTLS");
                expect(socket, in, deadlineNanos, 220);
                SSLSocket ssl = (SSLSocket) sslSocketFactory.createSocket(
                        socket, pinned.host(), pinned.port(), true);
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.setSoTimeout(remainingMillis(deadlineNanos));
                ssl.startHandshake();
                socket = ssl;
                in = socket.getInputStream();
                writer = writer(socket);
                ehlo(socket, in, writer, deadlineNanos);
            }
            if (!blank(target.username())) {
                command(socket, writer, deadlineNanos, "AUTH LOGIN");
                expect(socket, in, deadlineNanos, 334);
                command(socket, writer, deadlineNanos,
                        Base64.getEncoder().encodeToString(target.username().getBytes(StandardCharsets.UTF_8)));
                expect(socket, in, deadlineNanos, 334);
                String secret = target.password() == null ? "" : target.password();
                command(socket, writer, deadlineNanos,
                        Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8)));
                expect(socket, in, deadlineNanos, 235);
            }
            command(socket, writer, deadlineNanos, "MAIL FROM:<" + target.mailFrom() + ">");
            expect(socket, in, deadlineNanos, 250);
            command(socket, writer, deadlineNanos, "RCPT TO:<" + target.mailTo() + ">");
            expect(socket, in, deadlineNanos, 250);
            command(socket, writer, deadlineNanos, "DATA");
            expect(socket, in, deadlineNanos, 354);
            socket.setSoTimeout(remainingMillis(deadlineNanos));
            writer.write("From: " + target.mailFrom() + "\r\n");
            writer.write("To: " + target.mailTo() + "\r\n");
            writer.write("Subject: " + (subject == null ? "" : subject) + "\r\n");
            writer.write("\r\n");
            writer.write((body == null ? "" : body).replace("\n.", "\n.."));
            writer.write("\r\n.\r\n");
            writer.flush();
            expect(socket, in, deadlineNanos, 250);
            command(socket, writer, deadlineNanos, "QUIT");
        } catch (NotifyDeliveryException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // Delivery status is recorded by the caller.
                }
            }
        }
    }

    private static SocketConnector defaultConnector() {
        return (address, port, timeoutMs) -> {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(address, port), timeoutMs);
                return socket;
            } catch (IOException ex) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // Primary connect failure takes precedence.
                }
                throw ex;
            }
        };
    }

    private static void ehlo(Socket socket, InputStream in, BufferedWriter writer, long deadlineNanos)
            throws IOException {
        command(socket, writer, deadlineNanos, "EHLO platform-core");
        expect(socket, in, deadlineNanos, 250);
    }

    private static void command(Socket socket, BufferedWriter writer, long deadlineNanos, String command)
            throws IOException {
        socket.setSoTimeout(remainingMillis(deadlineNanos));
        writer.write(command);
        writer.write("\r\n");
        writer.flush();
    }

    private static void expect(Socket socket, InputStream in, long deadlineNanos, int code) throws IOException {
        String prefix = Integer.toString(code);
        for (int lines = 0; lines < MAX_REPLY_LINES; lines++) {
            String line = readLineBounded(socket, in, deadlineNanos);
            if (!line.startsWith(prefix)) {
                throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
            }
            if (line.length() == 3 || line.charAt(3) == ' ') {
                return;
            }
            if (line.charAt(3) != '-') {
                throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
            }
        }
        throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
    }

    private static String readLineBounded(Socket socket, InputStream in, long deadlineNanos) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        while (true) {
            socket.setSoTimeout(remainingMillis(deadlineNanos));
            int ch = in.read();
            if (ch < 0) {
                throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
            }
            if (ch == '\n') {
                byte[] bytes = buffer.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') {
                    len--;
                }
                return new String(bytes, 0, len, StandardCharsets.US_ASCII);
            }
            if (buffer.size() >= MAX_LINE_BYTES) {
                throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
            }
            buffer.write(ch);
        }
    }

    private static int remainingMillis(long deadlineNanos) {
        long remainingNs = deadlineNanos - System.nanoTime();
        if (remainingNs <= 0L) {
            throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
        }
        long millis = (remainingNs + 999_999L) / 1_000_000L;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, millis));
    }

    private static BufferedWriter writer(Socket socket) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII));
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean safeAddress(String value) {
        return !blank(value) && value.indexOf('@') > 0 && !hasBreak(value)
                && value.indexOf('<') < 0 && value.indexOf('>') < 0 && value.length() <= 320;
    }

    private static boolean hasBreak(String value) {
        return value != null && (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0);
    }
}
