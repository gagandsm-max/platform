package com.platform.core.domain.alert;

import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/** One plain-text message with CRLF line endings, ready to follow the SMTP DATA command. */
final class MailMessage {

    private static final int MAX_LINE = 998;
    private static final int ENCODED_WORD_BYTES = 45;

    private MailMessage() {
    }

    static String render(String from, String to, String subject, String body) {
        String text = (body == null ? "" : body).replace("\r\n", "\n").replace('\r', '\n');
        if (text.endsWith("\n")) {
            text = text.substring(0, text.length() - 1);
        }
        String[] lines = text.split("\n", -1);
        boolean plain = isAscii(text);
        for (String line : lines) {
            plain = plain && line.length() < MAX_LINE;
        }
        StringBuilder out = new StringBuilder(512 + text.length());
        header(out, "Date", DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC)));
        header(out, "Message-ID", "<" + UUID.randomUUID() + from.substring(from.lastIndexOf('@')) + ">");
        header(out, "From", from);
        header(out, "To", to);
        header(out, "Subject", encodeSubject(subject == null ? "" : subject));
        header(out, "MIME-Version", "1.0");
        header(out, "Content-Type", "text/plain; charset=utf-8");
        header(out, "Content-Transfer-Encoding", plain ? "7bit" : "base64");
        out.append("\r\n");
        if (plain) {
            for (String line : lines) {
                // A leading dot is doubled so the server does not read it as the end of the message.
                if (line.startsWith(".")) {
                    out.append('.');
                }
                out.append(line).append("\r\n");
            }
        } else {
            byte[] bytes = String.join("\r\n", lines).getBytes(StandardCharsets.UTF_8);
            out.append(Base64.getMimeEncoder().encodeToString(bytes)).append("\r\n");
        }
        return out.toString();
    }

    private static void header(StringBuilder out, String name, String value) {
        out.append(name).append(": ").append(value).append("\r\n");
    }

    private static String encodeSubject(String subject) {
        if (isAscii(subject) && subject.length() < MAX_LINE - 16) {
            return subject;
        }
        List<String> words = new ArrayList<>();
        StringBuilder chunk = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < subject.length(); ) {
            int codePoint = subject.codePointAt(i);
            String next = new String(Character.toChars(codePoint));
            int size = next.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + size > ENCODED_WORD_BYTES) {
                words.add(encodedWord(chunk.toString()));
                chunk.setLength(0);
                bytes = 0;
            }
            chunk.append(next);
            bytes += size;
            i += Character.charCount(codePoint);
        }
        words.add(encodedWord(chunk.toString()));
        return String.join("\r\n ", words);
    }

    private static String encodedWord(String value) {
        return "=?UTF-8?B?" + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)) + "?=";
    }

    private static boolean isAscii(String value) {
        return value.chars().allMatch(c -> c == '\n' || c == '\t' || (c >= 0x20 && c < 0x7f));
    }
}
