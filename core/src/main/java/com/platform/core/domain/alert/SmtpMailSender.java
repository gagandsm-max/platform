package com.platform.core.domain.alert;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Minimal SMTP sender using the JDK only.
 * Plain, STARTTLS or implicit TLS with hostname verification, optional private CA,
 * password or XOAUTH2 sign-in. Refuses cleartext logins,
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

    /** How the connection is protected: plain, upgraded with STARTTLS, or TLS from the first byte. */
    public enum Security { NONE, STARTTLS, TLS }

    /** How the login secret is presented. XOAUTH2 carries an access token instead of a password. */
    public enum Auth { PASSWORD, XOAUTH2 }

    public record Target(
            String host,
            int port,
            Security security,
            Auth auth,
            String username,
            String password,
            String mailFrom,
            String mailTo,
            String caPem
    ) {
        public Target(String host, int port, boolean startTls, String username, String password,
                      String mailFrom, String mailTo) {
            this(host, port, startTls ? Security.STARTTLS : Security.NONE, Auth.PASSWORD,
                    username, password, mailFrom, mailTo, null);
        }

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
        if (!blank(target.username()) && target.security() == Security.NONE) {
            throw new NotifyDeliveryException("SMTP_TLS_REQUIRED");
        }
        WebhookTargetGuard.PinnedSmtp pinned = guard.resolveAndCheckSmtp(target.host(), target.port());
        try (DeliveryDeadline deadline = new DeliveryDeadline(totalDeadline, "SMTP_DELIVERY_FAILED")) {
            Socket socket = connectPinned(pinned.address(), pinned.port(), deadline);
            socket.setSoTimeout(deadline.remainingMillis());
            if (target.security() == Security.TLS) {
                socket = startTls(socket, pinned, target.caPem(), deadline);
            }
            InputStream in = socket.getInputStream();
            BufferedWriter writer = writer(socket);
            expect(socket, in, deadline, 220);
            List<String> capabilities = ehlo(socket, in, writer, deadline);
            if (target.security() == Security.STARTTLS) {
                command(socket, writer, deadline, "STARTTLS");
                expect(socket, in, deadline, 220);
                socket = startTls(socket, pinned, target.caPem(), deadline);
                in = socket.getInputStream();
                writer = writer(socket);
                capabilities = ehlo(socket, in, writer, deadline);
            }
            if (!blank(target.username())) {
                authenticate(socket, in, writer, deadline, target, capabilities);
            }
            command(socket, writer, deadline, "MAIL FROM:<" + target.mailFrom() + ">");
            expect(socket, in, deadline, 250);
            command(socket, writer, deadline, "RCPT TO:<" + target.mailTo() + ">");
            expect(socket, in, deadline, 250, 251);
            command(socket, writer, deadline, "DATA");
            expect(socket, in, deadline, 354);
            socket.setSoTimeout(deadline.remainingMillis());
            writer.write(MailMessage.render(target.mailFrom(), target.mailTo(), subject, body));
            writer.write(".\r\n");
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

    private Socket startTls(Socket socket, WebhookTargetGuard.PinnedSmtp pinned, String caPem,
                            DeliveryDeadline deadline) throws IOException {
        SSLSocketFactory factory = blank(caPem) ? sslSocketFactory : MailTrust.socketFactory(caPem);
        SSLSocket ssl = (SSLSocket) factory.createSocket(socket, pinned.host(), pinned.port(), true);
        deadline.trackTls(ssl);
        SSLParameters params = ssl.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        ssl.setSSLParameters(params);
        ssl.setSoTimeout(deadline.remainingMillis());
        ssl.startHandshake();
        return ssl;
    }

    private static List<String> ehlo(Socket socket, InputStream in, BufferedWriter writer, DeliveryDeadline deadline)
            throws IOException {
        // An address literal is a valid EHLO name; servers may refuse an unqualified host name.
        InetAddress local = socket.getLocalAddress();
        String literal = local instanceof Inet6Address
                ? "[IPv6:" + local.getHostAddress().replaceAll("%.*", "") + "]"
                : "[" + local.getHostAddress() + "]";
        command(socket, writer, deadline, "EHLO " + literal);
        return expect(socket, in, deadline, 250);
    }

    private static void authenticate(Socket socket, InputStream in, BufferedWriter writer, DeliveryDeadline deadline,
                                     Target target, List<String> capabilities) throws IOException {
        String secret = target.password() == null ? "" : target.password();
        try {
            if (target.auth() == Auth.XOAUTH2) {
                String response = "user=" + target.username() + "\u0001auth=Bearer " + secret + "\u0001\u0001";
                command(socket, writer, deadline, "AUTH XOAUTH2 " + base64(response));
                expect(socket, in, deadline, 235);
            } else if (offersOnlyPlain(capabilities)) {
                command(socket, writer, deadline, "AUTH PLAIN " + base64("\0" + target.username() + "\0" + secret));
                expect(socket, in, deadline, 235);
            } else {
                command(socket, writer, deadline, "AUTH LOGIN");
                expect(socket, in, deadline, 334);
                command(socket, writer, deadline, base64(target.username()));
                expect(socket, in, deadline, 334);
                command(socket, writer, deadline, base64(secret));
                expect(socket, in, deadline, 235);
            }
        } catch (NotifyDeliveryException ex) {
            throw new NotifyDeliveryException("SMTP_AUTH_FAILED");
        }
    }

    private static boolean offersOnlyPlain(List<String> capabilities) {
        boolean plain = false;
        for (String line : capabilities) {
            String text = line.length() > 4 ? line.substring(4).toUpperCase(Locale.ROOT).replace('=', ' ') : "";
            if (text.startsWith("AUTH ")) {
                List<String> mechanisms = Arrays.asList(text.substring(5).trim().split("\\s+"));
                if (mechanisms.contains("LOGIN")) {
                    return false;
                }
                plain = plain || mechanisms.contains("PLAIN");
            }
        }
        return plain;
    }

    private static String base64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void command(Socket socket, BufferedWriter writer, DeliveryDeadline deadline, String command)
            throws IOException {
        socket.setSoTimeout(deadline.remainingMillis());
        writer.write(command);
        writer.write("\r\n");
        writer.flush();
    }

    private static List<String> expect(Socket socket, InputStream in, DeliveryDeadline deadline, int... codes)
            throws IOException {
        List<String> reply = new ArrayList<>();
        String prefix = null;
        for (int lines = 0; lines < MAX_REPLY_LINES; lines++) {
            String line = readLineBounded(socket, in, deadline);
            if (prefix == null) {
                for (int code : codes) {
                    if (line.startsWith(Integer.toString(code))) {
                        prefix = Integer.toString(code);
                    }
                }
            }
            if (prefix == null || !line.startsWith(prefix)) {
                throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
            }
            reply.add(line);
            if (line.length() == 3 || line.charAt(3) == ' ') {
                return reply;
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
