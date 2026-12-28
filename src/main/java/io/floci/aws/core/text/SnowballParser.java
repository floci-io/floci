package io.floci.aws.core.text;

import io.floci.aws.core.text.SnowballProgram.Command;
import io.floci.aws.core.text.SnowballProgram.Run;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntBinaryOperator;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a program in the Snowball language into the commands of a {@link SnowballProgram}, following the
 * <a href="https://snowballstem.org/compiler/snowman.html">Snowball manual</a>. It covers what the published
 * algorithms use; a program that uses anything else is refused rather than run wrongly.
 */
final class SnowballParser {

    private static final Pattern TOKEN = Pattern.compile(
            "\\s+|//[^\n]*|/\\*.*?\\*/|(?<string>'(?:\\{[^}]*}|[^'{])*')|(?<name>[A-Za-z][A-Za-z0-9_]*)|(?<number>[0-9]+)"
                    + "|(?<symbol><-|->|<\\+|<=|>=|==|!=|\\+=|-=|[-+*/()\\[\\]$=<>{}])", Pattern.DOTALL);
    private static final Pattern STRING_DEFINITION = Pattern.compile("\\s+(?<name>\\S+)\\s+(?:hex\\s+)?'(?<value>[^']*)'");
    private static final Pattern ESCAPED = Pattern.compile("\\{(?<name>'|\\{|[^}]+)}");
    private static final Set<String> DECLARATIONS =
            Set.of("strings", "integers", "booleans", "routines", "externals", "groupings");

    /** A routine, called by name before or after it is defined. */
    private static final class Routine {
        private Command body;

        private boolean run(Run run) {
            return body.run(run);
        }
    }

    /** A word of an {@code among}, what must hold after it, if anything, and what is done when it is matched. */
    private record Choice(String word, Command condition, int action) {
    }

    private final String source;
    private final List<String> tokens = new ArrayList<>();
    private final Map<String, String> escapes = new HashMap<>();
    private final Map<String, String> groupings = new HashMap<>();
    private final Map<String, Routine> routines = new HashMap<>();
    private final Map<String, Set<String>> declared = new HashMap<>();
    /** The {@code substring}s read whose {@code among} is still to come. */
    private final Deque<Command[]> substrings = new ArrayDeque<>();
    private int next;
    private int amongs;
    private boolean backward;

    SnowballParser(String source) {
        this.source = source;
        DECLARATIONS.forEach(kind -> declared.put(kind, new HashSet<>()));
    }

    SnowballProgram parse() {
        tokenize();
        while (next < tokens.size()) {
            declaration();
        }
        Routine stem = routines.get("stem");
        if (stem == null || routines.values().stream().anyMatch(routine -> routine.body == null)) {
            throw new IllegalArgumentException("The Snowball program leaves a routine undefined");
        }
        return new SnowballProgram(stem::run, amongs);
    }

    private void tokenize() {
        Matcher token = TOKEN.matcher(source);
        int at = 0;
        while (at < source.length()) {
            if (!token.find(at) || token.start() != at) {
                throw new IllegalArgumentException("Cannot read the Snowball program at: "
                        + source.substring(at, Math.min(source.length(), at + 40)));
            }
            at = token.end();
            String name = token.group("name");
            if ("stringdef".equals(name)) {
                Matcher definition = STRING_DEFINITION.matcher(source).region(at, source.length());
                if (!definition.lookingAt()) {
                    throw new IllegalArgumentException("Cannot read a string definition of the Snowball program");
                }
                escapes.put(definition.group("name"), unescape(definition.group("value")));
                at = definition.end();
            } else if ("stringescapes".equals(name)) {
                // Always the braces that unescape reads.
                at = source.indexOf("{}", at) + 2;
            } else if (token.group("string") != null) {
                String string = token.group("string");
                tokens.add("'" + unescape(string.substring(1, string.length() - 1)));
            } else if (name != null || token.group("number") != null || token.group("symbol") != null) {
                tokens.add(token.group());
            }
        }
    }

    private String unescape(String text) {
        return ESCAPED.matcher(text).replaceAll(escaped -> {
            String name = escaped.group("name");
            if (name.startsWith("U+")) {
                return Matcher.quoteReplacement(Character.toString(Integer.parseInt(name.substring(2), 16)));
            }
            String value = "'".equals(name) || "{".equals(name) ? name : escapes.get(name);
            if (value == null) {
                throw new IllegalArgumentException("The Snowball program does not define {" + name + "}");
            }
            return Matcher.quoteReplacement(value);
        });
    }

    private void declaration() {
        String token = take();
        if (DECLARATIONS.contains(token)) {
            expect("(");
            while (!accept(")")) {
                declared.get(token).add(take());
            }
        } else if ("backwardmode".equals(token)) {
            expect("(");
            backward = true;
            while (!accept(")")) {
                declaration();
            }
            backward = false;
        } else if ("define".equals(token)) {
            String name = take();
            if (declared.get("groupings").contains(name)) {
                groupings.put(name, grouping());
            } else {
                expect("as");
                routine(name).body = command();
            }
        } else {
            throw unexpected(token);
        }
    }

    private String grouping() {
        String group = groupingPart();
        while (true) {
            if (accept("+")) {
                group += groupingPart();
            } else if (accept("-")) {
                String without = groupingPart();
                group = group.chars().filter(character -> without.indexOf(character) < 0)
                        .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
            } else {
                return group;
            }
        }
    }

    private String groupingPart() {
        String part = take();
        return part.startsWith("'") ? part.substring(1) : groupings.get(part);
    }

    private Routine routine(String name) {
        return routines.computeIfAbsent(name, ignored -> new Routine());
    }

    /** The commands up to the closing parenthesis, one after another; {@code or} and {@code and} join two of them. */
    private Command sequence() {
        List<Command> commands = new ArrayList<>();
        while (!accept(")")) {
            Command command = command();
            if ("or".equals(peek()) || "and".equals(peek())) {
                String joint = peek();
                List<Command> joined = new ArrayList<>(List.of(command));
                while (accept(joint)) {
                    joined.add(command());
                }
                command = "or".equals(joint) ? anyOf(joined) : allFromHere(joined);
            }
            commands.add(command);
        }
        Command[] sequence = commands.toArray(Command[]::new);
        return run -> {
            for (Command command : sequence) {
                if (!command.run(run)) {
                    return false;
                }
            }
            return true;
        };
    }

    private Command anyOf(List<Command> commands) {
        boolean back = backward;
        return run -> {
            int mark = run.mark(back);
            for (Command command : commands) {
                run.reset(back, mark);
                if (command.run(run)) {
                    return true;
                }
            }
            return false;
        };
    }

    private Command allFromHere(List<Command> commands) {
        boolean back = backward;
        return run -> {
            int mark = run.mark(back);
            for (Command command : commands) {
                run.reset(back, mark);
                if (!command.run(run)) {
                    return false;
                }
            }
            return true;
        };
    }

    private Command command() {
        boolean back = backward;
        String token = take();
        if (token.startsWith("'")) {
            String text = token.substring(1);
            return run -> run.literal(back, text);
        }
        return switch (token) {
            case "(" -> sequence();
            case "[" -> run -> slice(run, !back);
            case "]" -> run -> slice(run, back);
            case "<-" -> {
                ToText text = text();
                yield run -> {
                    run.replaceSlice(text.of(run));
                    return true;
                };
            }
            case "->" -> {
                String variable = take();
                yield run -> {
                    run.strings.put(variable, run.word.substring(run.sliceStart, run.sliceEnd));
                    return true;
                };
            }
            case "insert", "<+", "attach" -> {
                boolean cursorBefore = "attach".equals(token) != back;
                ToText text = text();
                yield run -> {
                    run.insert(text.of(run), cursorBefore);
                    return true;
                };
            }
            case "delete" -> run -> {
                run.replaceSlice("");
                return true;
            };
            case "true" -> run -> true;
            case "false" -> run -> false;
            case "set", "unset" -> {
                String variable = take();
                yield run -> {
                    run.booleans.put(variable, "set".equals(token));
                    return true;
                };
            }
            case "$" -> integerCommand();
            case "non" -> {
                accept("-");
                String group = groupings.get(take());
                yield run -> run.character(back, group, true);
            }
            case "among" -> among();
            case "substring" -> {
                Command[] search = new Command[1];
                substrings.addLast(search);
                yield run -> search[0].run(run);
            }
            case "next" -> run -> run.hop(back, 1);
            case "hop" -> {
                int count = Integer.parseInt(take());
                yield run -> run.hop(back, count);
            }
            case "atlimit" -> run -> run.atLimit(back);
            case "setmark" -> {
                String variable = take();
                yield run -> {
                    run.integers.put(variable, run.cursor);
                    return true;
                };
            }
            case "tomark" -> {
                String variable = take();
                yield run -> toMark(run, back, run.integers.getOrDefault(variable, 0));
            }
            case "atmark" -> {
                String variable = take();
                yield run -> run.cursor == run.integers.getOrDefault(variable, 0);
            }
            case "test", "do", "try", "not", "fail" -> trial(token, command());
            case "goto", "gopast" -> search("goto".equals(token), command());
            case "repeat" -> repeat(0, command());
            case "atleast" -> {
                int count = Integer.parseInt(take());
                yield repeat(count, command());
            }
            case "setlimit" -> {
                Command to = command();
                expect("for");
                yield withLimit(to, command());
            }
            case "backwards" -> {
                backward = true;
                Command command = command();
                backward = back;
                yield run -> {
                    run.backwardLimit = run.cursor;
                    run.cursor = run.limit;
                    boolean succeeded = command.run(run);
                    run.cursor = run.backwardLimit;
                    return succeeded;
                };
            }
            default -> named(token);
        };
    }

    private Command named(String name) {
        boolean back = backward;
        if (declared.get("groupings").contains(name)) {
            String group = groupings.get(name);
            return run -> run.character(back, group, false);
        }
        if (declared.get("booleans").contains(name)) {
            return run -> run.booleans.getOrDefault(name, false);
        }
        if (declared.get("strings").contains(name)) {
            return run -> run.literal(back, run.strings.getOrDefault(name, ""));
        }
        if (declared.get("routines").contains(name) || declared.get("externals").contains(name)) {
            return routine(name)::run;
        }
        throw unexpected(name);
    }

    private static boolean slice(Run run, boolean start) {
        if (start) {
            run.sliceStart = run.cursor;
        } else {
            run.sliceEnd = run.cursor;
        }
        return true;
    }

    private static boolean toMark(Run run, boolean backward, int mark) {
        if (backward ? run.cursor < mark : run.cursor > mark) {
            return false;
        }
        run.cursor = mark;
        return true;
    }

    /** {@code command} tried from the cursor, which the result and the kind of trial leave where they do. */
    private Command trial(String kind, Command command) {
        boolean back = backward;
        return run -> {
            int mark = run.mark(back);
            boolean succeeded = command.run(run);
            if (!"fail".equals(kind) && !("try".equals(kind) && succeeded)) {
                run.reset(back, mark);
            }
            return switch (kind) {
                case "test" -> succeeded;
                case "not" -> !succeeded;
                case "fail" -> false;
                default -> true;
            };
        };
    }

    /** Moves on until {@code command} succeeds, then stays before what it matched or goes past it. */
    private Command search(boolean before, Command command) {
        boolean back = backward;
        return run -> {
            while (true) {
                int mark = run.mark(back);
                boolean found = command.run(run);
                if (!found || before) {
                    run.reset(back, mark);
                }
                if (found) {
                    return true;
                }
                if (!run.hop(back, 1)) {
                    return false;
                }
            }
        };
    }

    private Command repeat(int least, Command command) {
        boolean back = backward;
        return run -> {
            for (int i = 0; i < least; i++) {
                if (!command.run(run)) {
                    return false;
                }
            }
            int mark;
            do {
                mark = run.mark(back);
            } while (command.run(run));
            run.reset(back, mark);
            return true;
        };
    }

    private Command withLimit(Command to, Command command) {
        boolean back = backward;
        return run -> {
            int mark = run.mark(back);
            if (!to.run(run)) {
                return false;
            }
            if (back) {
                int outer = run.backwardLimit;
                run.backwardLimit = run.cursor;
                run.reset(true, mark);
                boolean succeeded = command.run(run);
                run.backwardLimit = outer;
                return succeeded;
            }
            int beyond = run.limit - run.cursor;
            run.limit = run.cursor;
            run.reset(false, mark);
            boolean succeeded = command.run(run);
            run.limit += beyond;
            return succeeded;
        };
    }

    /** {@code $name = value} sets an integer, {@code $name < value} and its like compare it. */
    private Command integerCommand() {
        String variable = take();
        String operator = take();
        ToIntFunction<Run> value = number();
        IntBinaryOperator result = switch (operator) {
            case "=" -> (left, right) -> right;
            case "+=" -> (left, right) -> left + right;
            case "-=" -> (left, right) -> left - right;
            case "==" -> (left, right) -> left == right ? 1 : 0;
            case "!=" -> (left, right) -> left != right ? 1 : 0;
            case "<" -> (left, right) -> left < right ? 1 : 0;
            case "<=" -> (left, right) -> left <= right ? 1 : 0;
            case ">" -> (left, right) -> left > right ? 1 : 0;
            case ">=" -> (left, right) -> left >= right ? 1 : 0;
            default -> throw unexpected(operator);
        };
        boolean assigns = Set.of("=", "+=", "-=").contains(operator);
        return run -> {
            int applied = result.applyAsInt(run.integers.getOrDefault(variable, 0), value.applyAsInt(run));
            if (assigns) {
                run.integers.put(variable, applied);
            }
            return assigns || applied != 0;
        };
    }

    private ToIntFunction<Run> number() {
        boolean back = backward;
        String token = take();
        if (Character.isDigit(token.charAt(0))) {
            int number = Integer.parseInt(token);
            return run -> number;
        }
        return switch (token) {
            case "cursor" -> run -> run.cursor;
            case "limit" -> run -> back ? run.backwardLimit : run.limit;
            default -> {
                if (!declared.get("integers").contains(token)) {
                    throw unexpected(token);
                }
                yield run -> run.integers.getOrDefault(token, 0);
            }
        };
    }

    @FunctionalInterface
    private interface ToText {
        String of(Run run);
    }

    private ToText text() {
        String token = take();
        if (token.startsWith("'")) {
            String text = token.substring(1);
            return run -> text;
        }
        if (!declared.get("strings").contains(token)) {
            throw unexpected(token);
        }
        return run -> run.strings.getOrDefault(token, "");
    }

    /**
     * An {@code among}: does what goes with the longest of its words at the cursor. The word is looked for by the
     * {@code substring} before it, if it has one, so that commands can come between.
     */
    private Command among() {
        Command[] substring = substrings.pollLast();
        boolean back = backward;
        int slot = amongs++;
        List<Choice> choices = new ArrayList<>();
        List<Command> actions = new ArrayList<>(List.of(run -> true));
        int undecided = 0;
        expect("(");
        while (!accept(")")) {
            String token = take();
            if ("(".equals(token)) {
                actions.add(sequence());
                for (int i = undecided; i < choices.size(); i++) {
                    Choice choice = choices.get(i);
                    choices.set(i, new Choice(choice.word(), choice.condition(), actions.size() - 1));
                }
                undecided = choices.size();
            } else if (token.startsWith("'")) {
                String following = peek();
                Command condition = following.startsWith("'") || "(".equals(following) || ")".equals(following)
                        ? null : routine(take())::run;
                choices.add(new Choice(token.substring(1), condition, 0));
            } else {
                throw unexpected(token);
            }
        }
        choices.sort(Comparator.comparingInt((Choice choice) -> choice.word().length()).reversed());
        Command search = run -> longest(run, back, choices, slot);
        Command action = run -> actions.get(run.matched[slot]).run(run);
        if (substring == null) {
            return run -> search.run(run) && action.run(run);
        }
        substring[0] = search;
        return action;
    }

    private static boolean longest(Run run, boolean backward, List<Choice> choices, int slot) {
        int mark = run.mark(backward);
        for (Choice choice : choices) {
            run.reset(backward, mark);
            if (!run.literal(backward, choice.word())) {
                continue;
            }
            int after = run.mark(backward);
            if (choice.condition() == null || choice.condition().run(run)) {
                run.reset(backward, after);
                run.matched[slot] = choice.action();
                return true;
            }
        }
        return false;
    }

    private String peek() {
        return next < tokens.size() ? tokens.get(next) : "";
    }

    private String take() {
        if (next >= tokens.size()) {
            throw new IllegalArgumentException("The Snowball program ends too early");
        }
        return tokens.get(next++);
    }

    private boolean accept(String token) {
        if (!token.equals(peek())) {
            return false;
        }
        next++;
        return true;
    }

    private void expect(String token) {
        String found = take();
        if (!token.equals(found)) {
            throw unexpected(found);
        }
    }

    private static IllegalArgumentException unexpected(String token) {
        return new IllegalArgumentException("Unexpected " + token + " in the Snowball program");
    }
}
