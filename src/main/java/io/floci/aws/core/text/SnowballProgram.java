package io.floci.aws.core.text;

import java.util.HashMap;
import java.util.Map;

/**
 * A stemming algorithm written in <a href="https://snowballstem.org/compiler/snowman.html">Snowball</a>, the
 * language the Snowball project publishes its stemmers in, read by {@link SnowballParser} and run as it stands.
 * A program is immutable and can be shared between threads.
 */
public final class SnowballProgram {

    /** A command: works on the string of {@code run} from its cursor on, and gives whether it succeeded. */
    @FunctionalInterface
    interface Command {
        boolean run(Run run);
    }

    /** One application of a program to a word: the string, the cursor and the slice, and the program's variables. */
    static final class Run {
        final StringBuilder word;
        final Map<String, Integer> integers = new HashMap<>();
        final Map<String, Boolean> booleans = new HashMap<>();
        final Map<String, String> strings = new HashMap<>();
        final int[] matched;
        int cursor;
        int limit;
        int backwardLimit;
        int sliceStart;
        int sliceEnd;

        Run(String word, int amongs) {
            this.word = new StringBuilder(word);
            this.limit = word.length();
            this.sliceEnd = limit;
            this.matched = new int[amongs];
        }

        /** The cursor as its distance from the end that commands in this direction leave alone. */
        int mark(boolean backward) {
            return backward ? limit - cursor : cursor;
        }

        void reset(boolean backward, int mark) {
            cursor = backward ? limit - mark : mark;
        }

        boolean atLimit(boolean backward) {
            return backward ? cursor <= backwardLimit : cursor >= limit;
        }

        boolean hop(boolean backward, int count) {
            int moved = backward ? cursor - count : cursor + count;
            if (backward ? moved < backwardLimit : moved > limit) {
                return false;
            }
            cursor = moved;
            return true;
        }

        /** Moves over the next character when it is in {@code group}, or with {@code outside} when it is not. */
        boolean character(boolean backward, String group, boolean outside) {
            if (atLimit(backward)) {
                return false;
            }
            char next = word.charAt(backward ? cursor - 1 : cursor);
            return (group.indexOf(next) >= 0) != outside && hop(backward, 1);
        }

        boolean literal(boolean backward, String text) {
            int length = text.length();
            int start = backward ? cursor - length : cursor;
            if (backward ? start < backwardLimit : start + length > limit) {
                return false;
            }
            for (int i = 0; i < length; i++) {
                if (word.charAt(start + i) != text.charAt(i)) {
                    return false;
                }
            }
            return hop(backward, length);
        }

        void replaceSlice(String text) {
            replace(sliceStart, sliceEnd, text);
            sliceEnd = sliceStart + text.length();
        }

        /** Inserts {@code text} at the cursor, which ends before it or after it. */
        void insert(String text, boolean cursorBefore) {
            int at = cursor;
            replace(at, at, text);
            if (at <= sliceStart) {
                sliceStart += text.length();
            }
            if (at <= sliceEnd) {
                sliceEnd += text.length();
            }
            if (cursorBefore) {
                cursor = at;
            }
        }

        private void replace(int start, int end, String text) {
            word.replace(start, end, text);
            int grown = text.length() - (end - start);
            limit += grown;
            if (cursor >= end) {
                cursor += grown;
            } else if (cursor > start) {
                cursor = start;
            }
        }
    }

    private final Command stem;
    private final int amongs;

    SnowballProgram(Command stem, int amongs) {
        this.stem = stem;
        this.amongs = amongs;
    }

    /** The program {@code source} gives, whose entry point is its {@code stem} routine. */
    public static SnowballProgram parse(String source) {
        return new SnowballParser(source).parse();
    }

    /** The stem of {@code word}, which is expected in lower case as every Snowball algorithm expects it. */
    public String stem(String word) {
        Run run = new Run(word, amongs);
        stem.run(run);
        return run.word.toString();
    }
}
