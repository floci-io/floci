package io.floci.aws.core.common.dns;

import io.floci.core.dns.DnsRecord;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Route 53 TXT values use DNS presentation syntax, including multiple quoted strings. */
public record TxtRecord(String value) implements DnsRecord {
    @Override
    public int type() {
        return 16;
    }

    @Override
    public byte[] data() {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        int index = 0;
        while (index < value.length()) {
            if (Character.isWhitespace(value.charAt(index))) {
                index++;
                continue;
            }
            if (value.charAt(index++) != '"') {
                throw new IllegalArgumentException("TXT strings must be quoted");
            }
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            boolean closed = false;
            while (index < value.length()) {
                char character = value.charAt(index++);
                if (character == '"') {
                    closed = true;
                    break;
                }
                if (character == '\\') {
                    if (index == value.length()) {
                        throw new IllegalArgumentException("Incomplete TXT escape");
                    }
                    character = value.charAt(index++);
                    if (character >= '0' && character <= '9') {
                        if (character > '7' || index + 1 >= value.length()
                                || value.charAt(index) < '0' || value.charAt(index) > '7'
                                || value.charAt(index + 1) < '0' || value.charAt(index + 1) > '7') {
                            throw new IllegalArgumentException("TXT octal escapes require three octal digits");
                        }
                        int octet = (character - '0') * 64 + (value.charAt(index) - '0') * 8
                                + value.charAt(index + 1) - '0';
                        if (octet > 255) {
                            throw new IllegalArgumentException("TXT escape exceeds one byte");
                        }
                        text.write(octet);
                        index += 2;
                        continue;
                    }
                }
                int codePoint = character;
                if (Character.isHighSurrogate(character) && index < value.length()
                        && Character.isLowSurrogate(value.charAt(index))) {
                    codePoint = Character.toCodePoint(character, value.charAt(index++));
                }
                text.writeBytes(new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8));
            }
            if (!closed || text.size() > 255) {
                throw new IllegalArgumentException("TXT character strings must close and contain at most 255 bytes");
            }
            result.write(text.size());
            result.writeBytes(text.toByteArray());
        }
        if (result.size() == 0) {
            throw new IllegalArgumentException("TXT requires at least one character string");
        }
        return result.toByteArray();
    }
}
