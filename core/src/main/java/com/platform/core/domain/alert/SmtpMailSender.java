package com.platform.core.domain.alert;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Minimal SMTP sender using the JDK only. Login material is never placed in exception text.
 */
public class SmtpMailSender {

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

    public void send(Target target, String subject, String body) {
        if (target == null || blank(target.host()) || target.port() < 1 || target.port() > 65535
                || !safeAddress(target.mailFrom()) || !safeAddress(target.mailTo())
                || hasBreak(subject) || hasBreak(target.host())) {
            throw new NotifyDeliveryException("SMTP_CONFIG_INVALID");
        }
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(target.host(), target.port()), 5_000);
            socket.setSoTimeout(5_000);
            BufferedReader reader = reader(socket);
            BufferedWriter writer = writer(socket);
            expect(reader, 220);
            ehlo(reader, writer);
            if (target.startTls()) {
                command(writer, "STARTTLS");
                expect(reader, 220);
                SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(socket, target.host(), target.port(), true);
                ssl.setSoTimeout(5_000);
                ssl.startHandshake();
                socket = ssl;
                reader = reader(socket);
                writer = writer(socket);
                ehlo(reader, writer);
            }
            if (!blank(target.username())) {
                command(writer, "AUTH LOGIN");
                expect(reader, 334);
                command(writer, Base64.getEncoder().encodeToString(target.username().getBytes(StandardCharsets.UTF_8)));
                expect(reader, 334);
                String secret = target.password() == null ? "" : target.password();
                command(writer, Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8)));
                expect(reader, 235);
            }
            command(writer, "MAIL FROM:<" + target.mailFrom() + ">");
            expect(reader, 250);
            command(writer, "RCPT TO:<" + target.mailTo() + ">");
            expect(reader, 250);
            command(writer, "DATA");
            expect(reader, 354);
            writer.write("From: " + target.mailFrom() + "\r\n");
            writer.write("To: " + target.mailTo() + "\r\n");
            writer.write("Subject: " + subject + "\r\n");
            writer.write("\r\n");
            writer.write(body.replace("\n.", "\n.."));
            writer.write("\r\n.\r\n");
            writer.flush();
            expect(reader, 250);
            command(writer, "QUIT");
        } catch (NotifyDeliveryException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Delivery status is recorded by the caller.
            }
        }
    }

    private static void ehlo(BufferedReader reader, BufferedWriter writer) throws IOException {
        command(writer, "EHLO platform-core");
        String line = reader.readLine();
        if (line == null || !line.startsWith("250")) {
            throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
        }
        while (line.startsWith("250-")) {
            line = reader.readLine();
            if (line == null) {
                throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
            }
        }
    }

    private static void command(BufferedWriter writer, String command) throws IOException {
        writer.write(command);
        writer.write("\r\n");
        writer.flush();
    }

    private static void expect(BufferedReader reader, int code) throws IOException {
        String line = reader.readLine();
        if (line == null || !line.startsWith(Integer.toString(code))) {
            throw new NotifyDeliveryException("SMTP_DELIVERY_FAILED");
        }
    }

    private static BufferedReader reader(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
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
