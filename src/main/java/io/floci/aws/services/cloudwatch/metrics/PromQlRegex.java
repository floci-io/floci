package io.floci.aws.services.cloudwatch.metrics;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * RE2 regular expressions as Prometheus compiles them with Go's {@code regexp}, which refuses one whose compiled
 * program would be larger than 128 MiB of instructions ("expression too large") or whose groups nest more than 1,000
 * deep ("expression nests too deeply"). re2j sets no such bound, and a counted repeat inside another
 * ({@code ((a{1000}){1000}){1000}}) multiplies what it builds, so a pattern's size is estimated as Go's parser
 * counts it ({@link #size}), every counted repeat copying what it repeats, and a pattern over the bound refused before
 * it is compiled.
 *
 * <p>re2j builds about 110 bytes of Java objects for each instruction Go would compile (a million took 111 MB), far
 * more than Go's 40, and copies the ranges of a Unicode class into each class naming it, so the regular expressions
 * one request compiles, its selectors' and {@code label_replace}'s, share a {@link Budget} of 100,000 instructions,
 * about 11 MB, which a pattern Go would accept can still exceed.
 */
final class PromQlRegex {

    /** Go's {@code maxSize}: 128 MiB of 40-byte instructions. */
    static final long MAX_SIZE = (128L << 20) / 40;
    /** Go's {@code maxHeight}. */
    static final int MAX_HEIGHT = 1000;
    /** The instructions the regular expressions of one request may compile to between them. */
    static final long REQUEST_SIZE = 100_000;
    /**
     * What a Unicode class counts: about the 6 kB of ranges re2j copies into a class for the largest categories, folded
     * cases included, in 110-byte instructions.
     */
    static final long UNICODE_CLASS_SIZE = 128;

    /** What is left of a request's {@link #REQUEST_SIZE} for its regular expressions. */
    static final class Budget {

        private long remaining = REQUEST_SIZE;

        void spend(long size) {
            remaining -= size;
            if (remaining < 0) {
                throw new IllegalArgumentException("the regular expressions of one request may compile to at most "
                        + REQUEST_SIZE + " instructions");
            }
        }
    }

    private PromQlRegex() {
    }

    /**
     * {@code regex} anchored to match a whole value, with {@code .} matching a newline, as Prometheus anchors a
     * matcher's or {@code label_replace}'s; a pattern RE2 or Go's bounds refuse throws {@link PatternSyntaxException}'s
     * description in an {@link IllegalArgumentException}.
     */
    static Pattern anchored(String regex, Budget budget) {
        budget.spend(size(regex));
        try {
            return Pattern.compile("^(?:" + regex + ")$", Pattern.DOTALL);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException(e.getDescription(), e);
        }
    }

    /**
     * The instructions a pattern compiles to, refused past Go's bounds, counted as Go's parser counts them
     * ({@code calcSize}): a literal or class is one, a capturing group two more than what it holds, each alternative
     * after the first one more, {@code *} two and {@code +} or {@code ?} one, {@code x{n,m}} m copies of {@code x} and
     * {@code m - n} more, and anything at least one, so that an empty group repeated still counts. re2j copies a
     * Unicode class's ranges into each class that names it and a bracket class's ranges into it, so a {@code \p} or
     * {@code \P} class counts as {@link #UNICODE_CLASS_SIZE} and a bracket class grows with its length, which Go's
     * bound does not need but a request's {@link Budget} does.
     */
    static long size(String regex) {
        Deque<long[]> frames = new ArrayDeque<>();
        // Each frame: its size so far, the size of its last atom, what it adds as a group (2 when capturing), and its
        // size when its current alternative started.
        frames.push(new long[4]);
        boolean quantified = false;
        int i = 0;
        while (i < regex.length()) {
            char c = regex.charAt(i);
            long[] frame = frames.peek();
            boolean quantifier = false;
            switch (c) {
                case '\\' -> {
                    int end = escape(regex, i);
                    if (regex.startsWith("\\Q", i)) {
                        // A quoted block is a literal per character, a repeat after it applying to its last.
                        long quoted = Math.max(0, (regex.startsWith("\\E", end - 2) ? end - 2 : end) - (i + 2));
                        frame[0] = add(frame[0], quoted);
                        frame[1] = Math.min(quoted, 1);
                    } else {
                        atom(frame, isUnicodeClass(regex, i) ? UNICODE_CLASS_SIZE : 1);
                    }
                    i = end;
                    checkSize(frame);
                    quantified = false;
                    continue;
                }
                case '[' -> {
                    int end = characterClass(regex, i);
                    atom(frame, classSize(regex, i, end));
                    i = end;
                    checkSize(frame);
                    quantified = false;
                    continue;
                }
                case '(' -> {
                    int[] group = groupStart(regex, i);
                    if (group[1] >= 0) {
                        long[] opened = new long[4];
                        opened[2] = group[1];
                        frames.push(opened);
                        if (frames.size() > MAX_HEIGHT) {
                            throw new IllegalArgumentException("expression nests too deeply");
                        }
                    }
                    i = group[0];
                    quantified = false;
                    continue;
                }
                case ')' -> {
                    if (frames.size() > 1) {
                        long[] group = frames.pop();
                        endAlternative(group);
                        atom(frames.peek(), add(Math.max(1, group[0]), group[2]));
                    }
                }
                case '|' -> {
                    endAlternative(frame);
                    frame[0] = add(frame[0], 1);
                    frame[3] = frame[0];
                    frame[1] = 0;
                }
                case '*', '+', '?' -> {
                    // A lazy quantifier's ? is not a quantifier of its own.
                    if (c != '?' || !quantified) {
                        quantify(frame, c == '*' ? 2 : 1);
                        quantifier = true;
                    }
                }
                case '{' -> {
                    int end = repeat(regex, i);
                    if (end > i) {
                        repeated(frame, regex.substring(i + 1, end - 1));
                        i = end;
                        checkSize(frame);
                        quantified = true;
                        continue;
                    }
                    atom(frame, 1);
                }
                default -> atom(frame, 1);
            }
            checkSize(frame);
            quantified = quantifier;
            i++;
        }
        long total = 0;
        while (!frames.isEmpty()) {
            long[] frame = frames.pop();
            endAlternative(frame);
            total = add(total, frame[0]);
        }
        if (total > MAX_SIZE) {
            throw new IllegalArgumentException("expression too large");
        }
        return total;
    }

    private static void checkSize(long[] frame) {
        if (frame[0] > MAX_SIZE) {
            throw new IllegalArgumentException("expression too large");
        }
    }

    private static void atom(long[] frame, long size) {
        frame[0] = add(frame[0], size);
        frame[1] = size;
    }

    /** An alternative that holds nothing still counts one, as Go counts an empty match. */
    private static void endAlternative(long[] frame) {
        long alternative = frame[0] - frame[3];
        if (alternative < 1) {
            frame[0] = add(frame[0], 1 - alternative);
        }
    }

    /** {@code *}, {@code +} or {@code ?} after the last atom, adding {@code size} to it. */
    private static void quantify(long[] frame, long size) {
        frame[0] = add(frame[0], size);
        frame[1] = add(Math.max(1, frame[1]), size);
    }

    /**
     * A counted repeat of the last atom, which replaces it: {@code x{n}} n copies, {@code x{n,m}} m copies and
     * {@code m - n} more, {@code x{0,}} two more than {@code x} and {@code x{n,}} n copies and one more.
     */
    private static void repeated(long[] frame, String body) {
        long last = Math.max(1, frame[1]);
        String[] bounds = body.split(",", -1);
        long min = count(bounds[0]);
        long total;
        if (bounds.length == 1) {
            total = multiply(min, last);
        } else if (bounds[1].isEmpty()) {
            total = min == 0 ? add(last, 2) : add(multiply(min, last), 1);
        } else {
            long max = count(bounds[1]);
            total = add(multiply(max, last), Math.max(0, max - min));
        }
        frame[0] = add(frame[0] - Math.min(frame[1], frame[0]), total);
        frame[1] = total;
    }

    private static long count(String digits) {
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return MAX_SIZE + 1;
        }
    }

    /**
     * Where a group's own syntax ends, and what it adds as a group: 2 for a capturing group, named or not, 0 for
     * {@code (?:...)} or {@code (?flags:...)}, and -1 for a {@code (?flags)} that sets flags and opens no group.
     */
    private static int[] groupStart(String regex, int start) {
        if (!regex.startsWith("(?", start)) {
            return new int[] {start + 1, 2};
        }
        if (regex.startsWith("(?P<", start) || regex.startsWith("(?<", start)) {
            int close = regex.indexOf('>', start);
            return new int[] {close < 0 ? regex.length() : close + 1, 2};
        }
        int i = start + 2;
        while (i < regex.length() && regex.charAt(i) != ':' && regex.charAt(i) != ')') {
            i++;
        }
        if (i < regex.length() && regex.charAt(i) == ')') {
            return new int[] {i + 1, -1};
        }
        return new int[] {Math.min(i + 1, regex.length()), 0};
    }

    /** Whether the escape at {@code start} names a Unicode class: {@code \pL}, {@code \p{Greek}}, {@code \PL}. */
    private static boolean isUnicodeClass(String regex, int start) {
        return start + 1 < regex.length() && (regex.charAt(start + 1) == 'p' || regex.charAt(start + 1) == 'P');
    }

    /**
     * What a bracket class from {@code start} to {@code end} counts: one, its ranges, at most one for every few
     * characters of it, and each Unicode class it names.
     */
    private static long classSize(String regex, int start, int end) {
        long size = 1 + (end - start) / 8;
        for (int i = start + 1; i < end - 1; i++) {
            if (regex.charAt(i) == '\\') {
                if (isUnicodeClass(regex, i)) {
                    size = add(size, UNICODE_CLASS_SIZE);
                }
                i++;
            }
        }
        return size;
    }

    /**
     * The index after an escape: {@code \Q...\E}, {@code \p{...}}, {@code \x{...}}, a one-letter class such as
     * {@code \pL}, or one character.
     */
    private static int escape(String regex, int start) {
        if (start + 1 >= regex.length()) {
            return regex.length();
        }
        char kind = regex.charAt(start + 1);
        if (kind == 'Q') {
            int end = regex.indexOf("\\E", start + 2);
            return end < 0 ? regex.length() : end + 2;
        }
        if ((kind == 'p' || kind == 'P' || kind == 'x') && start + 2 < regex.length()
                && regex.charAt(start + 2) == '{') {
            int end = regex.indexOf('}', start + 3);
            return end < 0 ? regex.length() : end + 1;
        }
        if ((kind == 'p' || kind == 'P') && start + 2 < regex.length()) {
            return start + 3;
        }
        return start + 2;
    }

    /** The index after a character class, its escapes and a leading {@code ]} taken as members. */
    private static int characterClass(String regex, int start) {
        int i = start + 1;
        if (i < regex.length() && regex.charAt(i) == '^') {
            i++;
        }
        if (i < regex.length() && regex.charAt(i) == ']') {
            i++;
        }
        while (i < regex.length() && regex.charAt(i) != ']') {
            if (regex.charAt(i) == '\\') {
                i++;
            } else if (regex.startsWith("[:", i)) {
                int end = regex.indexOf(":]", i + 2);
                i = end < 0 ? i : end + 1;
            }
            i++;
        }
        return Math.min(i + 1, regex.length());
    }

    /** The index after a counted repeat {@code {n}}, {@code {n,}} or {@code {n,m}} at {@code start}, or start. */
    private static int repeat(String regex, int start) {
        int i = start + 1;
        int digits = i;
        while (i < regex.length() && Character.isDigit(regex.charAt(i))) {
            i++;
        }
        if (i == digits) {
            return start;
        }
        if (i < regex.length() && regex.charAt(i) == ',') {
            i++;
            while (i < regex.length() && Character.isDigit(regex.charAt(i))) {
                i++;
            }
        }
        return i < regex.length() && regex.charAt(i) == '}' ? i + 1 : start;
    }

    private static long add(long a, long b) {
        long sum = a + b;
        return sum < 0 ? Long.MAX_VALUE : sum;
    }

    private static long multiply(long a, long b) {
        if (a == 0 || b == 0) {
            return 0;
        }
        return a > Long.MAX_VALUE / b ? Long.MAX_VALUE : a * b;
    }
}
