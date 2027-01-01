package com.platform.core.sensorcontrol.enrollment;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;

/**
 * Minimal DER writer and reader for the first-slice Sensor enrollment signer.
 * Not a general ASN.1 library.
 */
final class Der {

    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private Der() {
    }

    static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(2 + value.length + 4);
        out.write(tag);
        writeLength(out, value.length);
        out.writeBytes(value);
        return out.toByteArray();
    }

    static byte[] sequence(byte[]... parts) {
        return tlv(0x30, concat(parts));
    }

    static byte[] set(byte[]... parts) {
        return tlv(0x31, concat(parts));
    }

    static byte[] integer(BigInteger value) {
        return tlv(0x02, value.toByteArray());
    }

    static byte[] integer(int value) {
        return integer(BigInteger.valueOf(value));
    }

    static byte[] oid(String dotted) {
        String[] parts = dotted.split("\\.");
        if (parts.length < 2) {
            throw new IllegalArgumentException("oid");
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int first = Integer.parseInt(parts[0]);
        int second = Integer.parseInt(parts[1]);
        body.write(first * 40 + second);
        for (int i = 2; i < parts.length; i++) {
            writeBase128(body, Long.parseLong(parts[i]));
        }
        return tlv(0x06, body.toByteArray());
    }

    static byte[] utf8(String value) {
        return tlv(0x0c, value.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] octetString(byte[] value) {
        return tlv(0x04, value);
    }

    static byte[] bitString(byte[] value) {
        byte[] body = new byte[value.length + 1];
        System.arraycopy(value, 0, body, 1, value.length);
        return tlv(0x03, body);
    }

    static byte[] bool(boolean value) {
        return tlv(0x01, new byte[] {(byte) (value ? 0xff : 0x00)});
    }

    static byte[] nul() {
        return new byte[] {0x05, 0x00};
    }

    static byte[] explicit(int tagNumber, byte[] inner) {
        return tlv(0xa0 | tagNumber, inner);
    }

    static byte[] utcTime(Instant instant) {
        return tlv(0x17, UTC.format(instant).getBytes(StandardCharsets.US_ASCII));
    }

    static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] part : parts) {
            total += part.length;
        }
        byte[] out = new byte[total];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, offset, part.length);
            offset += part.length;
        }
        return out;
    }

    private static void writeLength(ByteArrayOutputStream out, int length) {
        if (length < 128) {
            out.write(length);
            return;
        }
        int size = 0;
        int remaining = length;
        while (remaining > 0) {
            size++;
            remaining >>>= 8;
        }
        out.write(0x80 | size);
        for (int shift = (size - 1) * 8; shift >= 0; shift -= 8) {
            out.write((length >>> shift) & 0xff);
        }
    }

    private static void writeBase128(ByteArrayOutputStream out, long value) {
        int bits = 0;
        long cursor = value;
        do {
            bits += 7;
            cursor >>>= 7;
        } while (cursor > 0);
        for (int shift = bits - 7; shift >= 0; shift -= 7) {
            int chunk = (int) ((value >>> shift) & 0x7f);
            if (shift > 0) {
                chunk |= 0x80;
            }
            out.write(chunk);
        }
    }

    static final class Reader {
        private final byte[] data;
        private int pos;

        Reader(byte[] data) {
            this.data = data;
        }

        boolean hasRemaining() {
            return pos < data.length;
        }

        int position() {
            return pos;
        }

        byte[] remainingBytes() {
            return Arrays.copyOfRange(data, pos, data.length);
        }

        Tlv read() {
            if (pos >= data.length) {
                throw new IllegalArgumentException("truncated");
            }
            int start = pos;
            int tag = data[pos++] & 0xff;
            if (pos >= data.length) {
                throw new IllegalArgumentException("truncated");
            }
            int first = data[pos++] & 0xff;
            int length;
            if ((first & 0x80) == 0) {
                length = first;
            } else {
                int count = first & 0x7f;
                if (count == 0 || count > 3 || pos + count > data.length) {
                    throw new IllegalArgumentException("length");
                }
                length = 0;
                for (int i = 0; i < count; i++) {
                    length = (length << 8) | (data[pos++] & 0xff);
                }
            }
            if (length < 0 || pos + length > data.length) {
                throw new IllegalArgumentException("truncated");
            }
            byte[] value = Arrays.copyOfRange(data, pos, pos + length);
            pos += length;
            byte[] encoded = Arrays.copyOfRange(data, start, pos);
            return new Tlv(tag, value, encoded);
        }

        void expectEnd() {
            if (pos != data.length) {
                throw new IllegalArgumentException("trailing");
            }
        }
    }

    record Tlv(int tag, byte[] value, byte[] encoded) {
    }
}
