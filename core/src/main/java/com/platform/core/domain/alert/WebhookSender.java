package com.platform.core.domain.alert;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

/**
 * Posts one JSON webhook over a socket pinned to the address checked by the guard.
 * Redirects are refused and the full request/response exchange is bounded by a deadline and byte limits.
 */
public class WebhookSender {

    static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(10);
    static final int MAX_HEADER_LINE_BYTES = 4096;
    static final int MAX_HEADER_LINES = 64;
    static final int MAX_BODY_BYTES = 64 * 1024;

    @FunctionalInterface
    interface SocketConnector {
        Socket connect(InetAddress address, int port, int timeoutMs) throws IOException;
    }

    private final WebhookTargetGuard guard;
    private final SSLSocketFactory sslSocketFactory;
    private final SocketConnector connector;
    private final Duration totalDeadline;

    public WebhookSender(WebhookTargetGuard guard) {
        this(guard, (SSLSocketFactory) SSLSocketFactory.getDefault(), defaultConnector(), DEFAULT_DEADLINE);
    }

    WebhookSender(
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

    public void send(String url, String jsonBody) {
        WebhookTargetGuard.PinnedWebhook pinned = guard.resolveAndCheckWebhook(url);
        URI target = pinned.uri();
        long deadlineNanos = System.nanoTime() + Math.max(1L, totalDeadline.toNanos());
        byte[] payload = (jsonBody == null ? "" : jsonBody).getBytes(StandardCharsets.UTF_8);
        Socket socket = null;
        try {
            socket = connector.connect(pinned.address(), pinned.port(), remainingMillis(deadlineNanos));
            socket.setSoTimeout(remainingMillis(deadlineNanos));
            if ("https".equalsIgnoreCase(target.getScheme())) {
                SSLSocket ssl = (SSLSocket) sslSocketFactory.createSocket(
                        socket, target.getHost(), pinned.port(), true);
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.setSoTimeout(remainingMillis(deadlineNanos));
                ssl.startHandshake();
                socket = ssl;
            }
            OutputStream out = socket.getOutputStream();
            String requestHead = buildRequestHead(target, payload.length);
            out.write(requestHead.getBytes(StandardCharsets.US_ASCII));
            out.write(payload);
            out.flush();

            InputStream in = socket.getInputStream();
            String statusLine = readLineBounded(socket, in, deadlineNanos, MAX_HEADER_LINE_BYTES);
            int status = parseStatus(statusLine);
            if (status < 200 || status > 299) {
                throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
            }
            long contentLength = -1;
            int headerCount = 0;
            while (true) {
                if (headerCount >= MAX_HEADER_LINES) {
                    throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
                }
                String header = readLineBounded(socket, in, deadlineNanos, MAX_HEADER_LINE_BYTES);
                if (header.isEmpty()) {
                    break;
                }
                headerCount++;
                int colon = header.indexOf(':');
                if (colon > 0) {
                    String name = header.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    if ("content-length".equals(name)) {
                        try {
                            contentLength = Long.parseLong(header.substring(colon + 1).trim());
                        } catch (NumberFormatException ex) {
                            throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
                        }
                        if (contentLength > MAX_BODY_BYTES) {
                            throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
                        }
                    }
                }
            }
            if (status != 204 && status != 205 && status != 304 && contentLength != 0) {
                drainBoundedBody(socket, in, deadlineNanos, contentLength);
            }
        } catch (NotifyDeliveryException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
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

    private static String buildRequestHead(URI target, int contentLength) {
        String path = target.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        if (target.getRawQuery() != null) {
            path = path + "?" + target.getRawQuery();
        }
        String authority = target.getRawAuthority();
        return "POST " + path + " HTTP/1.1\r\n"
                + "Host: " + authority + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + contentLength + "\r\n"
                + "Connection: close\r\n"
                + "\r\n";
    }

    private static int parseStatus(String statusLine) {
        if (statusLine == null || !statusLine.startsWith("HTTP/1.")) {
            throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
        }
        int space = statusLine.indexOf(' ');
        if (space < 0 || space + 4 > statusLine.length()) {
            throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
        }
        try {
            return Integer.parseInt(statusLine.substring(space + 1, space + 4));
        } catch (NumberFormatException ex) {
            throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
        }
    }

    private static void drainBoundedBody(Socket socket, InputStream in, long deadlineNanos, long contentLength)
            throws IOException {
        byte[] discard = new byte[1024];
        long totalRead = 0;
        long targetLimit = contentLength > 0 ? Math.min(contentLength, MAX_BODY_BYTES) : MAX_BODY_BYTES;
        while (true) {
            socket.setSoTimeout(remainingMillis(deadlineNanos));
            int toRead = (int) Math.min(discard.length, (MAX_BODY_BYTES + 1L) - totalRead);
            int read = in.read(discard, 0, toRead);
            if (read < 0) {
                if (contentLength > 0 && totalRead < contentLength) {
                    throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
                }
                return;
            }
            totalRead += read;
            if (totalRead > MAX_BODY_BYTES) {
                throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
            }
            if (contentLength > 0 && totalRead >= targetLimit) {
                return;
            }
        }
    }

    private static String readLineBounded(Socket socket, InputStream in, long deadlineNanos, int maxBytes)
            throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        while (true) {
            socket.setSoTimeout(remainingMillis(deadlineNanos));
            int ch = in.read();
            if (ch < 0) {
                throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
            }
            if (ch == '\n') {
                byte[] bytes = buffer.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') {
                    len--;
                }
                return new String(bytes, 0, len, StandardCharsets.US_ASCII);
            }
            if (buffer.size() >= maxBytes) {
                throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
            }
            buffer.write(ch);
        }
    }

    private static int remainingMillis(long deadlineNanos) {
        long remainingNs = deadlineNanos - System.nanoTime();
        if (remainingNs <= 0L) {
            throw new NotifyDeliveryException("WEBHOOK_DELIVERY_FAILED");
        }
        long millis = (remainingNs + 999_999L) / 1_000_000L;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, millis));
    }
}
