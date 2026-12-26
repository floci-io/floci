package io.floci.aws.services.athena;

import io.trino.grammar.sql.SqlBaseLexer;
import io.trino.grammar.sql.SqlBaseParser;
import io.trino.grammar.sql.SqlBaseParser.SingleStatementContext;
import org.antlr.v4.runtime.BailErrorStrategy;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.atn.PredictionMode;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.antlr.v4.runtime.tree.ErrorNode;
import org.antlr.v4.runtime.tree.ParseTreeListener;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Function;

/**
 * Reads a statement with the grammar Trino itself uses.
 *
 * <p>The parser calls itself for each level a statement nests. How many levels fit a thread's stack depends on the
 * thread and on how far the JVM has compiled the parser, so the same statement could be read once and not the next
 * time. It therefore runs on a thread of its own, with a stack that holds more than {@link #MAX_NESTING} and
 * {@link #MAX_RULE_DEPTH} let through.
 */
final class TrinoStatementParser {

    /**
     * How deep parentheses, square brackets and {@code CASE} may nest. Checked before parsing, since what the parser
     * caches about them for the life of the process grows faster than the nesting does: about 40 MB at this limit.
     * The angle brackets of a type cost far less and are left to {@link #MAX_RULE_DEPTH}.
     */
    static final int MAX_NESTING = 500;
    /** How deep the parser may call itself, which {@code NOT} and signs nest too. */
    static final int MAX_RULE_DEPTH = 8000;
    private static final long STACK_BYTES = 16L * 1024 * 1024;

    private TrinoStatementParser() {
    }

    /**
     * What {@code read} makes of the tree of {@code sql}, on the thread that parsed it.
     *
     * @throws ParseCancellationException when the grammar does not read {@code sql}
     * @throws NestingLimitException      when {@code sql} nests deeper than the limits
     */
    static <T> T read(String sql, Function<SingleStatementContext, T> read) {
        FutureTask<T> task = new FutureTask<>(() -> read.apply(parse(sql)));
        new Thread(null, task, "floci-athena-parser", STACK_BYTES).start();
        try {
            return task.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while parsing a statement", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            if (e.getCause() instanceof StackOverflowError) {
                // A JVM may ignore the stack size a thread asks for.
                throw new NestingLimitException();
            }
            throw new IllegalStateException("Could not parse a statement", e.getCause());
        }
    }

    private static SingleStatementContext parse(String sql) {
        SqlBaseLexer lexer = new SqlBaseLexer(CharStreams.fromString(sql));
        lexer.removeErrorListeners();
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        requireNestingWithinLimit(tokens);
        try {
            return parse(tokens, PredictionMode.SLL);
        } catch (ParseCancellationException retried) {
            // SLL, the faster prediction, may refuse what LL reads, so only LL's answer counts.
            return parse(tokens, PredictionMode.LL);
        }
    }

    private static SingleStatementContext parse(CommonTokenStream tokens, PredictionMode mode) {
        tokens.seek(0);
        SqlBaseParser parser = new SqlBaseParser(tokens);
        parser.removeErrorListeners();
        parser.setErrorHandler(new BailErrorStrategy());
        parser.addParseListener(new RuleDepthLimit());
        parser.getInterpreter().setPredictionMode(mode);
        return parser.singleStatement();
    }

    private static void requireNestingWithinLimit(CommonTokenStream tokens) {
        tokens.fill();
        int depth = 0;
        for (Token token : tokens.getTokens()) {
            depth += switch (token.getType()) {
                case SqlBaseLexer.CASE -> 1;
                case SqlBaseLexer.END -> -1;
                default -> switch (token.getText()) {
                    case "(", "[" -> 1;
                    case ")", "]" -> -1;
                    default -> 0;
                };
            };
            if (depth > MAX_NESTING) {
                throw new NestingLimitException();
            }
        }
    }

    /** Thrown for a statement that nests deeper than the limits. */
    static final class NestingLimitException extends RuntimeException {
        private NestingLimitException() {
            super("The statement nests too deep to parse", null, false, false);
        }
    }

    /** Counts the rules the parser is inside of. A chain such as {@code a OR b OR c} is read in a loop and adds none. */
    private static final class RuleDepthLimit implements ParseTreeListener {
        private int depth;

        @Override
        public void enterEveryRule(ParserRuleContext rule) {
            if (++depth > MAX_RULE_DEPTH) {
                throw new NestingLimitException();
            }
        }

        @Override
        public void exitEveryRule(ParserRuleContext rule) {
            depth--;
        }

        @Override
        public void visitTerminal(TerminalNode node) {
        }

        @Override
        public void visitErrorNode(ErrorNode node) {
        }
    }
}
