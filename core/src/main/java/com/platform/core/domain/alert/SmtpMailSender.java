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
        try (DeliveryDeadline deadline = new DeliveryDeadline(totalDeadline, "SMTP_DELIVERY_FAILED")) {
            Socket socket = connectPinned(pinned.address(), pinned.port(), deadline);
            socket.setSoTimeout(deadline.remainingMillis());
            InputStream in = socket.getInputStream();
            BufferedWriter writer = writer(socket);
            expect(socket, in, deadline, 220);
            ehlo(socket, in, writer, deadline);
            if (target.startTls()) {
                command(socket, writer, deadline, "STARTTLS");
                expect(socket, in, deadline, 220);
                SSLSocket ssl = (SSLSocket) sslSocketFactory.createSocket(
                        socket, pinned.host(), pinned.port(), true);
                deadline.trackTls(ssl);
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.setSoTimeout(deadline.remainingMillis());
                ssl.startHandshake();
                socket = ssl;
                in = socket.getInputStream();
                writer = writer(socket);
                ehlo(socket, in, writer, deadline);
            }
            if (!blank(target.username())) {
                command(socket, writer, deadline, "AUTH LOGIN");
                expect(socket, in, deadline, 334);
                command(socket, writer, deadline,
                        Base64.getEncoder().encodeToString(target.username().getBytes(StandardCharsets.UTF_8)));
                expect(socket, in, deadline, 334);
                String secret = target.password() == null ? "" : target.password();
                command(socket, writer, deadline,
                        Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8)));
                expect(socket, in, deadline, 235);
            }
            command(socket, writer, deadline, "MAIL FROM:<" + target.mailFrom() + ">");
            expect(socket, in, deadline, 250);
            command(socket, writer, deadline, "RCPT TO:<" + target.mailTo() + ">");
            expect(socket, in, deadline, 250);
            command(socket, writer, deadline, "DATA");
            expect(socket, in, deadline, 354);
            socket.setSoTimeout(deadline.remainingMillis());
            writer.write("From: " + target.mailFrom() + "\r\n");
            writer.write("To: " + target.mailTo() + "\r\n");
            writer.write("Subject: " + (subject == null ? "" : subject) + "\r\n");
            writer.write("\r\n");
            writer.write((body == null ? "" : body).replace("\n.", "\n.."));
            writer.write("\r\n.\r\n");
            writer.flush();
            expect(socket, in, deadline, 250);
            command(socket, writer, deadline, "QUIT");
        } catch (NotifyDeliveryException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
        }
    }

    private Socket connectPinned(InetAddress address, int port, DeliveryDeadline deadline) throws IOException {
        if (connector == DEFAULT_CONNECTOR) {
            Socket socket = deadline.trackRaw(new Socket());
            socket.connect(new InetSocketAddress(address, port), deadline.remainingMillis());
            return socket;
        }
        return deadline.trackRaw(connector.connect(address, port, deadline.remainingMillis()));
    }

    private static final SocketConnector DEFAULT_CONNECTOR = (address, port, timeoutMs) -> {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(address, port), timeoutMs);
        return socket;
    };

    private static SocketConnector defaultConnector() {
        return DEFAULT_CONNECTOR;
    }

    private static void ehlo(Socket socket, InputStream in, BufferedWriter writer, DeliveryDeadline deadline)
            throws IOException {
        command(socket, writer, deadline, "EHLO platform-core");
        expect(socket, in, deadline, 250);
    }

    private static void command(Socket socket, BufferedWriter writer, DeliveryDeadline deadline, String command)
            throws IOException {
        socket.setSoTimeout(deadline.remainingMillis());
        writer.write(command);
        writer.write("\r\n");
        writer.flush();
    }

    private static void expect(Socket socket, InputStream in, DeliveryDeadline deadline, int code) throws IOException {
        String prefix = Integer.toString(code);
        for (int lines = 0; lines < MAX_REPLY_LINES; lines++) {
            String line = readLineBounded(socket, in, deadline);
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

    private static String readLineBounded(Socket socket, InputStream in, DeliveryDeadline deadline) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        while (true) {
            socket.setSoTimeout(deadline.remainingMillis());
            int ch = in.read();
            if (ch < 0 || deadline.isExpired()) {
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
