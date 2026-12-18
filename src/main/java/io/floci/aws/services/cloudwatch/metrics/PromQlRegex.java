package io.floci.aws.services.cloudwatch.metrics;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.Re2jRegex;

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
    static final long UNICODE_CLASS_SIZE = Re2jRegex.UNICODE_CLASS_SIZE;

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

    static long size(String regex) {
        return Re2jRegex.size(regex, MAX_SIZE, MAX_HEIGHT);
    }
}
