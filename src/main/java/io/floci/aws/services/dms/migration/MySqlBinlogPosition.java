package io.floci.aws.services.dms.migration;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

/**
 * A position in a MySQL or MariaDB binary log, formatted as {@code <file>:<offset>}, such as
 * {@code mysql-bin.000003:154}. Also parses the three {@code CdcStartPosition} forms AWS DMS accepts for a
 * MySQL-compatible source: a binlog file and offset, a UTC timestamp, or a DMS checkpoint string.
 */
record MySqlBinlogPosition(String file, long position) {

    private static final String CHECKPOINT_PREFIX = "checkpoint:";

    /**
     * A parsed {@code CdcStartPosition}: either a binlog position or a UTC timestamp.
     *
     * @param position  the binlog file and offset, or {@code null} when {@code startTime} is set
     * @param startTime the UTC start time, or {@code null} when {@code position} is set
     */
    record StartPoint(MySqlBinlogPosition position, Instant startTime) {
    }

    MySqlBinlogPosition {
        if (file == null || file.isBlank() || file.indexOf(':') >= 0 || file.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("Invalid MySQL binary log filename: " + file);
        }
        if (position < 0) {
            throw new IllegalArgumentException("Invalid MySQL binary log position: " + position);
        }
    }

    String format() {
        return file + ":" + position;
    }

    /** Parses {@code <file>:<position>}. */
    static MySqlBinlogPosition parse(String text) {
        if (text == null || text.isBlank()) {
            throw invalid(text, null);
        }
        int colon = text.indexOf(':');
        if (colon <= 0 || colon != text.lastIndexOf(':') || colon == text.length() - 1) {
            throw invalid(text, null);
        }
        String file = text.substring(0, colon);
        String offsetText = text.substring(colon + 1);
        try {
            long offset = Long.parseLong(offsetText);
            return new MySqlBinlogPosition(file, offset);
        } catch (IllegalArgumentException e) {
            throw invalid(text, e);
        }
    }

    /**
     * Parses a MySQL {@code CdcStartPosition} in any of the three forms AWS DMS accepts:
     * {@code <file>:<position>}, {@code checkpoint:V1#...#<file>:<position>:...}, or an ISO-8601 UTC timestamp such
     * as {@code 2018-03-08T12:12:12}.
     */
    static StartPoint parseStartPosition(String text) {
        if (text == null || text.isBlank()) {
            throw invalidStartPosition(text, null);
        }
        String trimmed = text.trim();
        if (trimmed.startsWith(CHECKPOINT_PREFIX)) {
            String[] hashParts = trimmed.split("#");
            if (hashParts.length < 3) {
                throw invalidStartPosition(text, null);
            }
            String[] colonParts = hashParts[2].split(":");
            if (colonParts.length < 2) {
                throw invalidStartPosition(text, null);
            }
            return new StartPoint(parse(colonParts[0] + ":" + colonParts[1]), null);
        }
        if (trimmed.indexOf('T') > 0 && trimmed.indexOf('-') > 0) {
            try {
                Instant timestamp = trimmed.endsWith("Z")
                        ? Instant.parse(trimmed)
                        : LocalDateTime.parse(trimmed).toInstant(ZoneOffset.UTC);
                return new StartPoint(null, timestamp);
            } catch (DateTimeParseException e) {
                throw invalidStartPosition(text, e);
            }
        }
        try {
            return new StartPoint(parse(trimmed), null);
        } catch (IllegalArgumentException e) {
            throw invalidStartPosition(text, e);
        }
    }

    /**
     * Whether position {@code a} precedes {@code b}. Files sharing a prefix with numeric suffixes (such as
     * {@code mysql-bin.000009} and {@code mysql-bin.000010}, or across a 6-digit rollover) are ordered numerically.
     */
    static boolean isBefore(String a, String b) {
        MySqlBinlogPosition first = parse(a);
        MySqlBinlogPosition second = parse(b);
        int fileOrder = compareFiles(first.file(), second.file());
        if (fileOrder != 0) {
            return fileOrder < 0;
        }
        return Long.compare(first.position(), second.position()) < 0;
    }

    private static int compareFiles(String first, String second) {
        if (first.equals(second)) {
            return 0;
        }
        int firstDot = first.lastIndexOf('.');
        int secondDot = second.lastIndexOf('.');
        if (firstDot > 0 && firstDot == secondDot
                && first.substring(0, firstDot).equals(second.substring(0, secondDot))) {
            Long firstNumber = parseDigits(first.substring(firstDot + 1));
            Long secondNumber = parseDigits(second.substring(secondDot + 1));
            if (firstNumber != null && secondNumber != null) {
                return Long.compare(firstNumber, secondNumber);
            }
        }
        return first.compareTo(second);
    }

    private static Long parseDigits(String text) {
        if (text.isEmpty()) {
            return null;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return null;
            }
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            // A numeric suffix larger than Long falls back to lexicographical ordering.
            return null;
        }
    }

    private static IllegalArgumentException invalid(String text, Exception cause) {
        return new IllegalArgumentException("MySQL binary log position " + text
                + " is not <file>:<position>, as in mysql-bin.000003:154.", cause);
    }

    private static IllegalArgumentException invalidStartPosition(String text, Exception cause) {
        return new IllegalArgumentException("CdcStartPosition " + text
                + " is not <file>:<position>, checkpoint:V1#...#<file>:<position>:..., or an ISO-8601 UTC timestamp"
                + " such as 2018-03-08T12:12:12.", cause);
    }
}
