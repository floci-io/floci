package io.floci.aws.services.glue;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;

/** Bounded RE2 expression compiler and full-name matcher for Glue GetTables Expression. */
final class GlueTableExpression {

    static final int MAX_LENGTH = 2048;
    private static final long MAX_COMPILED_COST = 10_000L;
    private static final long UNICODE_CLASS_COST = 128L;

    private final Pattern pattern;
    private final String tokenScope;

    private GlueTableExpression(Pattern pattern, String tokenScope) {
        this.pattern = pattern;
        this.tokenScope = tokenScope;
    }

    static GlueTableExpression compile(String expression) {
        if (expression == null || expression.isEmpty()) {
            return null;
        }
        if (expression.length() > MAX_LENGTH) {
            throw new AwsException("InvalidInputException",
                    "Invalid table expression: expression is too long", 400);
        }
        checkComplexity(expression);
        try {
            return new GlueTableExpression(Pattern.compile(expression), sha256Base64Url(expression));
        } catch (PatternSyntaxException e) {
            throw new AwsException("InvalidInputException",
                    "Invalid table expression: " + e.getDescription(), 400);
        }
    }

    boolean matches(String tableName) {
        return tableName != null && pattern.matcher(tableName).matches();
    }

    String tokenScope() {
        return tokenScope;
    }

    private static void checkComplexity(String expression) {
        // Estimate RE2J program cost before compiling to reject nested counted repeats.
        Deque<long[]> frames = new ArrayDeque<>();
        frames.push(new long[2]);
        int i = 0;
        while (i < expression.length()) {
            char c = expression.charAt(i);
            long[] frame = frames.peek();
            switch (c) {
                case '\\' -> {
                    if (expression.startsWith("\\Q", i)) {
                        int endQuote = expression.indexOf("\\E", i + 2);
                        int next = endQuote >= 0 ? endQuote + 2 : expression.length();
                        long literalLen = Math.max(0, (endQuote >= 0 ? endQuote : expression.length()) - (i + 2));
                        addAtom(frame, Math.max(1L, literalLen));
                        i = next;
                    } else {
                        long atomCost = isUnicodeClass(expression, i) ? UNICODE_CLASS_COST : 1L;
                        addAtom(frame, atomCost);
                        i = skipEscape(expression, i);
                    }
                }
                case '[' -> {
                    int end = skipCharClass(expression, i);
                    long classCost = Math.max(1L, end - i);
                    addAtom(frame, classCost);
                    i = end;
                }
                case '(' -> {
                    frames.push(new long[2]);
                    i++;
                }
                case ')' -> {
                    if (frames.size() > 1) {
                        long[] inner = frames.pop();
                        long[] outer = frames.peek();
                        addAtom(outer, Math.max(1L, inner[0]));
                    } else {
                        addAtom(frame, 1L);
                    }
                    i++;
                }
                case '{' -> {
                    int[] parsed = parseRepeat(expression, i);
                    if (parsed != null) {
                        long factor = Math.max(1L, parsed[1]);
                        long extra = saturatingMultiply(Math.max(1L, frame[1]), factor - 1L);
                        frame[0] = saturatingAdd(frame[0], extra);
                        frame[1] = saturatingMultiply(Math.max(1L, frame[1]), factor);
                        i = parsed[0];
                    } else {
                        addAtom(frame, 1L);
                        i++;
                    }
                }
                default -> {
                    addAtom(frame, 1L);
                    i++;
                }
            }
            if (frames.peek()[0] > MAX_COMPILED_COST) {
                throw new AwsException("InvalidInputException",
                        "Invalid table expression: expression is too complex", 400);
            }
        }
        long total = 0L;
        for (long[] frame : frames) {
            total = saturatingAdd(total, frame[0]);
            if (total > MAX_COMPILED_COST) {
                throw new AwsException("InvalidInputException",
                        "Invalid table expression: expression is too complex", 400);
            }
        }
    }

    private static void addAtom(long[] frame, long cost) {
        frame[0] = saturatingAdd(frame[0], cost);
        frame[1] = cost;
    }

    private static int skipEscape(String expression, int backslashIndex) {
        int len = expression.length();
        if (backslashIndex + 1 >= len) {
            return len;
        }
        char code = expression.charAt(backslashIndex + 1);
        if (code == 'p' || code == 'P') {
            if (backslashIndex + 2 < len && expression.charAt(backslashIndex + 2) == '{') {
                int close = expression.indexOf('}', backslashIndex + 3);
                return close >= 0 ? close + 1 : len;
            }
            return Math.min(len, backslashIndex + 3);
        }
        if (code == 'x') {
            if (backslashIndex + 2 < len && expression.charAt(backslashIndex + 2) == '{') {
                int close = expression.indexOf('}', backslashIndex + 3);
                return close >= 0 ? close + 1 : len;
            }
            return Math.min(len, backslashIndex + 4);
        }
        return Math.min(len, backslashIndex + 2);
    }

    private static String sha256Base64Url(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static boolean isUnicodeClass(String expression, int backslashIndex) {
        if (backslashIndex + 1 >= expression.length()) {
            return false;
        }
        char next = expression.charAt(backslashIndex + 1);
        return next == 'p' || next == 'P';
    }

    private static int skipCharClass(String expression, int start) {
        int i = start + 1;
        if (i < expression.length() && expression.charAt(i) == '^') {
            i++;
        }
        if (i < expression.length() && expression.charAt(i) == ']') {
            i++;
        }
        while (i < expression.length()) {
            char c = expression.charAt(i);
            if (c == '\\' && i + 1 < expression.length()) {
                i += 2;
                continue;
            }
            if (c == ']') {
                return i + 1;
            }
            i++;
        }
        return expression.length();
    }

    private static int[] parseRepeat(String expression, int openBrace) {
        int i = openBrace + 1;
        int len = expression.length();
        int minStart = i;
        while (i < len && expression.charAt(i) >= '0' && expression.charAt(i) <= '9') {
            i++;
        }
        if (i == minStart || i >= len) {
            return null;
        }
        int minVal = parseBoundedInt(expression, minStart, i);
        char sep = expression.charAt(i);
        if (sep == '}') {
            return new int[]{i + 1, minVal};
        }
        if (sep != ',') {
            return null;
        }
        i++;
        int maxStart = i;
        while (i < len && expression.charAt(i) >= '0' && expression.charAt(i) <= '9') {
            i++;
        }
        if (i >= len || expression.charAt(i) != '}') {
            return null;
        }
        int maxVal = i == maxStart ? minVal : parseBoundedInt(expression, maxStart, i);
        return new int[]{i + 1, Math.max(minVal, maxVal)};
    }

    private static int parseBoundedInt(String s, int start, int end) {
        long val = 0L;
        for (int i = start; i < end; i++) {
            val = val * 10L + (s.charAt(i) - '0');
            if (val > MAX_COMPILED_COST + 1L) {
                return (int) (MAX_COMPILED_COST + 1L);
            }
        }
        return (int) val;
    }

    private static long saturatingAdd(long a, long b) {
        long sum = a + b;
        return Math.min(MAX_COMPILED_COST + 1L, sum < 0 ? MAX_COMPILED_COST + 1L : sum);
    }

    private static long saturatingMultiply(long a, long b) {
        if (a == 0L || b == 0L) {
            return 0L;
        }
        if (a > (MAX_COMPILED_COST + 1L) / b) {
            return MAX_COMPILED_COST + 1L;
        }
        return a * b;
    }
}
