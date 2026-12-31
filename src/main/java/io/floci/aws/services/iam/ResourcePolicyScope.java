package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestResources;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a resource policy attached to one resource may name, as the generated request-resources table gives it: the
 * actions of the namespace of the operation the policy is put with, each with the resource types it acts on, and the
 * namespace's condition keys, as the Service Reference lists them ({@code policyActions}, {@code policyConditionKeys}),
 * and the resources the policy's own resource holds: itself, and those of each type whose ARN format extends its own
 * (a bucket's objects).
 *
 * <p>A policy writes patterns, {@code *} standing for any run of characters and {@code ?} for any one, and each is
 * read as the pattern it is: an action of the namespace names the actions it matches, and a resource the resources
 * whose ARN it can match. A resource holding a variable of its type's ARN format matches any nonempty text in its
 * place, one in a segment before the resource ({@code arn:partition:service:region:account-id:resource-id}, the
 * segments separated by colons) holding no colon.
 */
public final class ResourcePolicyScope {

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(\\w+)}");
    private static final String ANY = "*";

    private final String namespace;
    private final String service;
    private final Map<String, List<String>> actions;
    private final Map<String, String> formats;
    private final Map<String, String> held;

    private ResourcePolicyScope(String namespace, String service, Map<String, List<String>> actions,
                                Map<String, String> formats, Map<String, String> held) {
        this.namespace = namespace;
        this.service = service;
        this.actions = actions;
        this.formats = formats;
        this.held = held;
    }

    /**
     * The scope of a policy {@code operation}, as {@code <namespace>:<Operation>}, puts on the resource
     * {@code resourceArn}, one of the one type the operation acts on.
     */
    public static ResourcePolicyScope of(String operation, String resourceArn) {
        String namespace = operation.substring(0, operation.indexOf(':'));
        List<String> own = RequestResources.arnFormatsOf(operation);
        if (own.size() != 1) {
            throw new IllegalStateException(operation + " acts on " + own + ", not on one resource type");
        }
        String format = own.getFirst();
        Map<String, String> values = RequestResources.variablesOf(format, resourceArn)
                .orElseThrow(() -> new IllegalStateException(resourceArn + " is no resource " + operation
                        + " acts on"));
        Map<String, String> formats = RequestResources.typeFormats(namespace);
        Map<String, String> held = new LinkedHashMap<>();
        formats.forEach((type, typeFormat) -> {
            if (typeFormat.startsWith(format)) {
                held.put(type, filled(typeFormat, values));
            }
        });
        return new ResourcePolicyScope(namespace, AwsArnUtils.parse(resourceArn).service(),
                RequestResources.policyActions(namespace), formats, Map.copyOf(held));
    }

    /**
     * Whether {@code action} names an action the policy can name: every action, or one of another namespace by a
     * pattern of namespaces, or else one of the policy's namespace whose name matches an action it lists.
     */
    public boolean namesAction(String action) {
        int colon = action.indexOf(':');
        if (colon < 0) {
            return ANY.equals(action);
        }
        String prefix = action.substring(0, colon);
        if (PublicAccessConditions.hasWildcard(prefix)) {
            return true;
        }
        return prefix.equalsIgnoreCase(namespace) && !actionsMatching(action.substring(colon + 1)).isEmpty();
    }

    /**
     * Whether {@code key} is one the policy can compare: one of another namespace, or of a pattern of namespaces, or
     * else one the Service Reference lists for the policy's namespace.
     */
    public boolean namesConditionKey(String key) {
        int colon = key.indexOf(':');
        if (colon < 0 || !key.substring(0, colon).equalsIgnoreCase(namespace)) {
            return true;
        }
        return RequestResources.listsConditionKey(namespace, key);
    }

    /**
     * Whether {@code resource} names a resource the policy can name: every resource, a resource of another
     * service by a pattern of services, or one of the policy's service that has none of the forms of the resources its
     * own resource holds, or else one of them.
     */
    public boolean namesResource(String resource) {
        if (ANY.equals(resource)) {
            return true;
        }
        if (!AwsArnUtils.isArn(resource)) {
            return false;
        }
        String named = AwsArnUtils.parse(resource).service();
        if (PublicAccessConditions.hasWildcard(named)) {
            return true;
        }
        if (!named.equals(service)) {
            return false;
        }
        boolean heldForm = held.keySet().stream().anyMatch(type -> intersects(resource, formats.get(type)));
        return !heldForm || held.values().stream().anyMatch(arn -> intersects(resource, arn));
    }

    /**
     * Whether a statement naming {@code actions} on {@code resources}, the ones {@code Resource} names or, when
     * {@code excluded}, those {@code NotResource} leaves out, names an action that acts on none of its resources. An
     * action of another namespace, or of a pattern of namespaces, is not judged, nor is a statement naming every
     * resource or a resource that is not one its own resource holds. Of the resources its own resource holds,
     * {@code NotResource} leaves the types no pattern of it covers every resource of, and an action acting on no
     * resource type, which is checked on every resource, acts on what a statement leaving some out names.
     */
    public boolean namesInapplicableAction(Collection<String> actions, Collection<String> resources, boolean excluded) {
        return inapplicableAction(actions, resources, excluded).isPresent();
    }

    /**
     * The first of {@code actions}, in their order, that acts on none of the statement's resources, as
     * {@link #namesInapplicableAction} judges it; none when every action it judges acts on one.
     */
    public Optional<String> inapplicableAction(Collection<String> actions, Collection<String> resources,
                                               boolean excluded) {
        Set<String> types = new HashSet<>();
        boolean every = excluded;
        if (excluded) {
            held.forEach((type, arn) -> {
                if (resources.stream().noneMatch(resource -> covers(resource, arn))) {
                    types.add(type);
                }
            });
        } else {
            for (String resource : resources) {
                if (ANY.equals(resource)) {
                    return Optional.empty();
                }
                List<String> named = held.entrySet().stream()
                        .filter(type -> intersects(resource, type.getValue())).map(Map.Entry::getKey).toList();
                if (named.isEmpty()) {
                    return Optional.empty();
                }
                types.addAll(named);
            }
        }
        for (String action : actions) {
            int colon = action.indexOf(':');
            if (colon < 0 || !action.substring(0, colon).equalsIgnoreCase(namespace)) {
                continue;
            }
            List<List<String>> matched = actionsMatching(action.substring(colon + 1));
            if (!matched.isEmpty() && matched.stream().noneMatch(acted -> acted.isEmpty() ? every
                    : acted.stream().anyMatch(types::contains))) {
                return Optional.of(action);
            }
        }
        return Optional.empty();
    }

    /** The resource types of each action of the namespace whose name {@code name}, a pattern, matches. */
    private List<List<String>> actionsMatching(String name) {
        if (!PublicAccessConditions.hasWildcard(name)) {
            List<String> types = actions.get(name.toLowerCase(Locale.ROOT));
            return types == null ? List.of() : List.of(types);
        }
        List<List<String>> matched = new ArrayList<>();
        actions.forEach((listed, types) -> {
            if (IamPolicyEvaluator.globMatches(name, listed)) {
                matched.add(types);
            }
        });
        return matched;
    }

    /** The format with each variable {@code values} gives a value in its place. */
    private static String filled(String format, Map<String, String> values) {
        return VARIABLE.matcher(format).replaceAll(variable -> {
            String value = values.get(variable.group(1));
            return Matcher.quoteReplacement(value == null ? variable.group() : value);
        });
    }

    /**
     * {@code arn}, an ARN format partly filled, as tokens: each character, and each variable as a token for one
     * character ({@link Kind#ONE}) and one for any run of them ({@link Kind#RUN}), a variable standing for any
     * nonempty text, without a colon in a segment before the resource.
     */
    private static List<Token> tokens(String arn) {
        List<Token> tokens = new ArrayList<>();
        int resource = arn.length() - AwsArnUtils.parse(arn).resource().length();
        Matcher variable = VARIABLE.matcher(arn);
        int at = 0;
        while (variable.find()) {
            arn.substring(at, variable.start()).chars().forEach(c -> tokens.add(new Token((char) c, Kind.CHAR, false)));
            boolean segment = variable.start() < resource;
            tokens.add(new Token('\0', Kind.ONE, segment));
            tokens.add(new Token('\0', Kind.RUN, segment));
            at = variable.end();
        }
        arn.substring(at).chars().forEach(c -> tokens.add(new Token((char) c, Kind.CHAR, false)));
        return tokens;
    }

    /**
     * Whether some ARN both {@code pattern}, a pattern a policy writes, and {@code arn}, a filled format, match. The
     * pattern is read a character at a time, keeping only the tokens reached before and after it, so a long one costs
     * no more memory than the format.
     */
    static boolean intersects(String pattern, String arn) {
        List<Token> tokens = tokens(arn);
        int length = pattern.length();
        boolean[] reached = new boolean[tokens.size() + 1];
        boolean[] next = new boolean[tokens.size() + 1];
        reached[0] = true;
        for (int i = 0; i < length; i++) {
            char written = pattern.charAt(i);
            Arrays.fill(next, false);
            for (int j = 0; j <= tokens.size(); j++) {
                if (!reached[j]) {
                    continue;
                }
                Token token = j < tokens.size() ? tokens.get(j) : null;
                if (written == '*') {
                    next[j] = true;
                    if (token != null) {
                        reached[j + 1] = true;
                    }
                }
                if (token != null && token.kind() == Kind.RUN) {
                    reached[j + 1] = true;
                    if (written != '*' && token.holds(written)) {
                        next[j] = true;
                    }
                }
                if (token != null && token.kind() != Kind.RUN && written != '*'
                        && (written == '?' || token.kind() == Kind.ONE && token.holds(written)
                        || token.c() == written)) {
                    next[j + 1] = true;
                }
            }
            boolean[] read = reached;
            reached = next;
            next = read;
        }
        for (int j = 0; j < tokens.size(); j++) {
            if (reached[j] && tokens.get(j).kind() == Kind.RUN) {
                reached[j + 1] = true;
            }
        }
        return reached[tokens.size()];
    }

    /**
     * Whether {@code pattern}, a pattern a policy writes, matches every ARN {@code arn}, a filled format, matches. Each
     * run of wildcards is read with its {@code ?}s first, as {@code *?} matches what {@code ?*} does, and the pattern a
     * character at a time, as {@link #intersects} reads it.
     */
    static boolean covers(String pattern, String arn) {
        List<Token> tokens = tokens(arn);
        String read = questionMarksFirst(pattern);
        boolean[] covered = new boolean[tokens.size() + 1];
        boolean[] next = new boolean[tokens.size() + 1];
        covered[0] = true;
        for (int i = 0; i < read.length(); i++) {
            char written = read.charAt(i);
            Arrays.fill(next, false);
            for (int j = 0; j <= tokens.size(); j++) {
                if (!covered[j]) {
                    continue;
                }
                if (written == '*') {
                    next[j] = true;
                    if (j < tokens.size()) {
                        covered[j + 1] = true;
                    }
                } else if (j < tokens.size() && tokens.get(j).kind() != Kind.RUN
                        && (written == '?' || tokens.get(j).kind() == Kind.CHAR && tokens.get(j).c() == written)) {
                    next[j + 1] = true;
                }
            }
            boolean[] done = covered;
            covered = next;
            next = done;
        }
        return covered[tokens.size()];
    }

    /** {@code pattern} with each run of {@code *} and {@code ?} written as its {@code ?}s, then a {@code *} if any. */
    private static String questionMarksFirst(String pattern) {
        StringBuilder read = new StringBuilder(pattern.length());
        int i = 0;
        while (i < pattern.length()) {
            int ones = 0;
            boolean any = false;
            while (i < pattern.length() && (pattern.charAt(i) == '*' || pattern.charAt(i) == '?')) {
                if (pattern.charAt(i) == '?') {
                    ones++;
                } else {
                    any = true;
                }
                i++;
            }
            read.append("?".repeat(ones)).append(any ? "*" : "");
            if (i < pattern.length()) {
                read.append(pattern.charAt(i));
                i++;
            }
        }
        return read.toString();
    }

    /**
     * A character of a filled format, or a part of a variable's place in it, one in a {@code segment} before the
     * resource holding no colon.
     */
    private record Token(char c, Kind kind, boolean segment) {

        boolean holds(char written) {
            return !segment || written != ':';
        }
    }

    /** A character as it is, any one character, or any run of characters. */
    private enum Kind {
        CHAR, ONE, RUN
    }
}
