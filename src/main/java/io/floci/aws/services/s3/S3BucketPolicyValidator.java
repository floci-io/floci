package io.floci.aws.services.s3;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.ResourcePolicyScope;
import io.floci.aws.services.iam.StoredPolicyForm;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.exc.UnexpectedEndOfInputException;
import tools.jackson.core.json.JsonFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rejects a bucket policy that breaks the
 * <a href="https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_grammar.html">IAM
 * JSON policy grammar</a> as S3 does: {@code MalformedPolicy} (400), with the message S3 gives for
 * that mistake, irregular wording, punctuation and trailing space included.
 *
 * <p>The messages, and which mistake S3 reports when a policy has several, are what S3
 * {@code PutBucketPolicy} answered to {@code tools/aws-capture/resource-policy}, replayed by
 * {@code S3BucketPolicyAwsCorpusTest}. Only the recorded combinations of mistakes are pinned; the
 * order below is inferred from them, and a few messages, such as the one for an empty
 * {@code NotPrincipal}, {@code NotAction} or {@code NotResource}, follow the pattern of a recorded
 * one without having been recorded themselves. S3 checks the document in this order: its {@code Version}
 * values, unknown elements, the type of {@code Id}, a missing {@code Statement}, content after the
 * document, repeated elements, the shape of {@code Statement}. Then every statement's structure
 * (unknown elements, then whether {@code Effect}, the principal and the action are present) before
 * any statement's values: {@code Effect}, repeated or conflicting elements, {@code Sid},
 * {@code Condition}, the principal, the action, then the resource, whose absence S3 reports only at
 * that point. Every occurrence of a repeated element is checked, not only the last. {@code Effect}
 * is matched case-insensitively, a {@code Sid} may be any string and may repeat, a condition
 * operator may carry no keys and a condition key an empty list.
 *
 * <p>A bucket policy is also checked for what it names, each in the place of the element it is in and
 * with the message S3 gives for that element's grammar, as S3 answered the recorded cases: an action
 * of S3's namespace has to match one the Service Reference lists, an {@code s3:} condition key has to
 * be one it lists, a resource of S3's has to be the bucket or one of its objects when it has the form
 * of either, a principal IAM resolves when the policy is saved (a role's or a user's ARN) has to exist,
 * a principal cannot be a group (the IAM User Guide: "You cannot identify a user group as a principal in a policy (such
 * as a resource-based policy)"; S3 refusing one with "Invalid principal in policy", as a check of AWS's evaluation
 * suite asserts), and, after the statement's resources, each of its actions has to act on one of them
 * ({@link ResourcePolicyScope}). A bucket policy past its size is refused before anything else is read, as
 * {@code PutBucketPolicy} answered AWS's evaluation suite ({@link S3PolicyRefusals}). An unlisted action, a resource
 * that is not the bucket's and a principal that does not exist are each refused with the detail S3 was recorded
 * locating it with, a principal's type written in capitals ({@code "SERVICE" : "cloudfront"}).
 *
 * <p>An access point policy is checked for its grammar, its actions, its resources and its principals the same
 * way, as S3 Control answered the policies AWS's evaluation suite recorded it refusing ({@link S3PolicyRefusals}'s
 * answers): an unlisted action ("Policy has invalid action"), a resource naming another access point ("Policy has
 * invalid resource") and a role that does not exist ("Invalid principal in policy"), each with the detail locating it,
 * and the guide saying "In access point policies, S3 policy
 * actions for bucket operations require you to use the access point ARN for the Resource element" and "When you use
 * access point policies, S3 policy actions for object operations require you to use the access point ARN for the
 * Resource element": a resource of the form of an access point or of its objects has to be the access point's. Its
 * condition keys, and whether its actions act on its resources, are not checked, no answer of S3 Control's to either
 * having been recorded.
 *
 * <p>A statement element that is {@code null} is refused as invalid syntax before its repeated elements are: S3
 * Control answered {@code "Action": null} beside a {@code NotAction} with "Invalid policy syntax.", not as a repeat of
 * {@code Action}. A bucket policy is read by the same grammar, so it is refused the same way, which no answer of
 * {@code PutBucketPolicy}'s recorded covers. Whether S3 reads another value of the wrong type before a repeat is not
 * recorded.
 */
final class S3BucketPolicyValidator {

    private static final String NOT_JSON = "Policies must be valid JSON and the first byte must be '{'";
    private static final String INVALID_SYNTAX = "Invalid policy syntax.";
    private static final JsonFactory JSON = new JsonFactory();
    private static final String WILDCARD = "*";
    private static final String INAPPLICABLE = "Action does not apply to any resource(s) in statement";
    /** The operations putting a policy, each by the service answering it, as botocore names both. */
    private static final String S3 = "s3";
    private static final String S3_CONTROL = "s3control";
    private static final String PUT_BUCKET_POLICY = "PutBucketPolicy";
    private static final String PUT_ACCESS_POINT_POLICY = "PutAccessPointPolicy";
    private static final String MALFORMED_POLICY = "MalformedPolicy";
    /** {@code service:action}: a service prefix such as {@code execute-api}, then a name that may use wildcards. */
    private static final Pattern ACTION = Pattern.compile("(?:[A-Za-z0-9_.-]+|\\*):[A-Za-z0-9_*?-]+");
    /**
     * A value of the refused statement a detail names, written {@code {name}}, or {@code {NAME}} where S3 writes it in
     * capitals ({@link S3PolicyRefusals#detail}).
     */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-z_]+|[A-Z_]+)}");

    private S3BucketPolicyValidator() {
    }

    /**
     * Throws {@code MalformedPolicy} when {@code policy} breaks the grammar or names what a policy of
     * {@code scope} cannot, a principal that has to exist included, which {@code principalExists} answers
     * for: one IAM resolves to its unique id, and a CloudFront origin access identity, which S3 resolves against
     * CloudFront ("S3 resolves an origin-access-identity principal against CloudFront: an unknown one is
     * MalformedPolicy", as a check of AWS's evaluation suite asserts).
     */
    static void validate(String policy, ResourcePolicyScope scope, Predicate<String> principalExists) {
        Optional<S3PolicyRefusals.Refusal> tooLarge = S3PolicyRefusals.refusal(PUT_BUCKET_POLICY)
                .filter(refusal -> policy != null && refusal.refuses(policy));
        if (tooLarge.isPresent()) {
            // The status S3 answers every MalformedPolicy with, as S3BucketPolicyAwsCorpusTest's records give it.
            throw new AwsException(tooLarge.get().code(), tooLarge.get().worded(), 400);
        }
        validate(policy, new Named(S3, PUT_BUCKET_POLICY, scope, S3BucketPolicyValidator::resolvedInABucketPolicy,
                principalExists, true));
    }

    /**
     * As {@link #validate(String, ResourcePolicyScope, Predicate)}, for an access point policy: its condition keys,
     * and whether its actions act on its resources, are left unchecked, and of the principals that have to exist only
     * the ones IAM resolves are asked for, AWS's evaluation suite checking a CloudFront origin access identity in a
     * bucket policy alone.
     */
    static void validateAccessPointPolicy(String policy, ResourcePolicyScope scope,
                                          Predicate<String> principalExists) {
        validate(policy, new Named(S3_CONTROL, PUT_ACCESS_POINT_POLICY, scope, StoredPolicyForm::resolvedOnSave,
                principalExists, false));
    }

    /**
     * Whether a bucket policy naming {@code principal} can be saved only if it exists: one IAM resolves to its unique
     * id, or a CloudFront origin access identity.
     */
    private static boolean resolvedInABucketPolicy(String principal) {
        return StoredPolicyForm.resolvedOnSave(principal)
                || StoredPolicyForm.originAccessIdentity(principal).isPresent();
    }

    private static void validate(String policy, Named named) {
        // S3 looks at the raw first byte before it parses: leading whitespace fails here too.
        if (policy == null || policy.isEmpty() || policy.charAt(0) != '{') {
            throw malformed(NOT_JSON);
        }
        Members document;
        boolean trailing;
        try (JsonParser parser = JSON.createParser(policy)) {
            parser.nextToken();
            document = (Members) read(parser);
            trailing = hasMore(parser);
        } catch (JacksonException e) {
            throw malformed("This policy contains invalid Json");
        }
        checkDocument(document, trailing, named);
    }

    private static void checkDocument(Members document, boolean trailing, Named named) {
        for (Value version : document.all("Version")) {
            if (!(isText(version) && StoredPolicyForm.VERSIONS.contains(textOf(version)))) {
                throw malformed("The policy must contain a valid version string");
            }
        }
        rejectUnknownElements(document, StoredPolicyForm.DOCUMENT_ELEMENTS);
        for (Value id : document.all("Id")) {
            if (!isText(id)) {
                throw malformed(INVALID_SYNTAX);
            }
        }
        if (!document.has("Statement")) {
            throw missing("Statement");
        }
        if (trailing) {
            throw malformed(INVALID_SYNTAX);
        }
        rejectRepeatedElements(document);
        List<Members> statements = statements(document.first("Statement"));
        for (Members statement : statements) {
            checkStructure(statement);
        }
        for (Members statement : statements) {
            checkValues(statement, named);
        }
    }

    /** {@code Statement} is one statement object or a nonempty list of them. */
    private static List<Members> statements(Value statement) {
        if (statement instanceof Members single) {
            return List.of(single);
        }
        String notWellFormatted = "Could not parse the policy: Statement is not well formatted.";
        if (!(statement instanceof Items list)) {
            throw malformed(notWellFormatted);
        }
        if (list.items().isEmpty()) {
            throw malformed("Could not parse the policy: Statement is empty!");
        }
        List<Members> statements = new ArrayList<>();
        for (Value entry : list.items()) {
            if (!(entry instanceof Members object)) {
                throw malformed(notWellFormatted);
            }
            statements.add(object);
        }
        return statements;
    }

    /** That a statement names only grammar elements and carries the required ones. */
    private static void checkStructure(Members statement) {
        rejectUnknownElements(statement, StoredPolicyForm.STATEMENT_ELEMENTS);
        if (!statement.has("Effect")) {
            throw missing("Effect");
        }
        if (!statement.has("Principal") && !statement.has("NotPrincipal")) {
            throw missing("Principal");
        }
        if (!statement.has("Action") && !statement.has("NotAction")) {
            throw missing("Action");
        }
    }

    private static void checkValues(Members statement, Named named) {
        for (Value effect : statement.all("Effect")) {
            checkEffect(effect);
        }
        for (Member member : statement.members()) {
            if (member.value() instanceof Scalar scalar && scalar.token() == JsonToken.VALUE_NULL) {
                throw malformed(INVALID_SYNTAX);
            }
        }
        rejectRepeatedElements(statement);
        for (Value sid : statement.all("Sid")) {
            if (!isText(sid)) {
                throw malformed(INVALID_SYNTAX);
            }
        }
        if (statement.has("Condition")) {
            checkCondition(statement.first("Condition"), named);
        }
        for (String name : List.of("Principal", "NotPrincipal")) {
            if (statement.has(name)) {
                checkPrincipal(name, statement.first(name), named);
            }
        }
        for (String name : List.of("Action", "NotAction")) {
            if (statement.has(name)) {
                checkStrings(name, statement.first(name),
                        action -> (WILDCARD.equals(action) || ACTION.matcher(action).matches())
                                && named.action(action),
                        action -> located(named, "Policy has invalid action", Map.of("action", action)));
            }
        }
        if (!statement.has("Resource") && !statement.has("NotResource")) {
            throw malformed("Statement is missing required element");
        }
        for (String name : List.of("Resource", "NotResource")) {
            if (statement.has(name)) {
                checkStrings(name, statement.first(name),
                        resource -> (WILDCARD.equals(resource) || AwsArnUtils.isArn(resource))
                                && named.resource(resource),
                        resource -> located(named, "Policy has invalid resource", Map.of("resource", resource)));
            }
        }
        boolean excluded = statement.has("NotResource");
        if (statement.has("Action")) {
            Optional<String> inapplicable = named.inapplicable(textsOf(statement.first("Action")),
                    textsOf(statement.first(excluded ? "NotResource" : "Resource")), excluded);
            if (inapplicable.isPresent()) {
                Map<String, String> values = new HashMap<>();
                values.put("action", inapplicable.get());
                values.put("sid", statement.has("Sid") ? textOf(statement.first("Sid")) : null);
                throw located(named, INAPPLICABLE, values);
            }
        }
    }

    private static void checkEffect(Value effect) {
        if (!isText(effect)) {
            throw malformed(INVALID_SYNTAX);
        }
        String value = textOf(effect);
        if (value.isEmpty()) {
            throw empty("Effect");
        }
        if (!"Allow".equalsIgnoreCase(value) && !"Deny".equalsIgnoreCase(value)) {
            throw malformed("Invalid effect: " + value);
        }
    }

    /** {@code "*"}, or an object mapping principal types to one identifier or a nonempty list of them. */
    private static void checkPrincipal(String name, Value principal, Named named) {
        if (principal instanceof Scalar && WILDCARD.equals(textOf(principal))) {
            return;
        }
        if (!(principal instanceof Members types)) {
            throw malformed(INVALID_SYNTAX);
        }
        if (types.members().isEmpty()) {
            throw empty(name);
        }
        for (Member entry : types.members()) {
            String type = entry.name();
            if (!StoredPolicyForm.principalTypes().contains(type)) {
                throw malformed(INVALID_SYNTAX);
            }
            checkStrings(name, entry.value(),
                    identifier -> !identifier.isBlank()
                            && (!"AWS".equals(type) || isAwsPrincipal(identifier) && named.principal(identifier)),
                    identifier -> located(named, "Invalid principal in policy",
                            Map.of("principal_type", type, "principal", identifier)));
        }
    }

    /** An {@code AWS} principal is everyone, an account id, or an ARN. */
    private static boolean isAwsPrincipal(String identifier) {
        return WILDCARD.equals(identifier) || AccountResolver.isAccountId(identifier)
                || AwsArnUtils.isArn(identifier);
    }

    /**
     * {@code "Condition": {"<operator>": {"<key>": <value or list of values>}}}, where each operator
     * is one IAM defines and appears once, every key is named and appears once in its operator, and
     * every value is a string, number or boolean.
     */
    private static void checkCondition(Value condition, Named named) {
        if (!(condition instanceof Members operators)) {
            throw malformed(INVALID_SYNTAX);
        }
        Set<String> seenOperators = new HashSet<>();
        for (Member block : operators.members()) {
            String operator = block.name();
            if (!seenOperators.add(operator)) {
                throw duplicateCondition(operator);
            }
            if (!IamPolicyEvaluator.isKnownConditionOperator(operator)
                    || IamPolicyEvaluator.isNullConditionOperatorWithIfExists(operator)) {
                throw malformed("Invalid Condition type : " + operator);
            }
            if (!(block.value() instanceof Members keys)) {
                throw malformed(INVALID_SYNTAX);
            }
            Set<String> seenKeys = new HashSet<>();
            for (Member key : keys.members()) {
                if (!seenKeys.add(key.name())) {
                    throw duplicateCondition(key.name());
                }
                if (key.name().isBlank() || !named.conditionKey(key.name())) {
                    throw malformed("Policy has an invalid condition key");
                }
                if (!isConditionValue(key.value())) {
                    throw malformed(INVALID_SYNTAX);
                }
            }
        }
    }

    private static boolean isConditionValue(Value value) {
        if (value instanceof Items list) {
            return list.items().stream().allMatch(S3BucketPolicyValidator::isScalarValue);
        }
        return isScalarValue(value);
    }

    private static boolean isScalarValue(Value value) {
        return value instanceof Scalar scalar && scalar.token() != JsonToken.VALUE_NULL;
    }

    /**
     * One string or a nonempty array of strings, each accepted by {@code valid}; else the refusal {@code invalid} gives
     * the first string it does not accept.
     */
    private static void checkStrings(String name, Value value, Predicate<String> valid,
                                     Function<String, AwsException> invalid) {
        if (isText(value)) {
            if (!valid.test(textOf(value))) {
                throw invalid.apply(textOf(value));
            }
            return;
        }
        if (!(value instanceof Items list)) {
            throw malformed(INVALID_SYNTAX);
        }
        if (list.items().isEmpty()) {
            throw empty(name);
        }
        for (Value entry : list.items()) {
            if (!isText(entry)) {
                throw malformed(INVALID_SYNTAX);
            }
            if (!valid.test(textOf(entry))) {
                throw invalid.apply(textOf(entry));
            }
        }
    }

    /** Element names match case-sensitively. */
    private static void rejectUnknownElements(Members object, Collection<String> allowed) {
        for (Member member : object.members()) {
            if (!allowed.contains(member.name())) {
                throw malformed("Unknown field " + member.name());
            }
        }
    }

    /**
     * Rejects the first element that repeats, in document order. {@code NotPrincipal},
     * {@code NotAction} and {@code NotResource} take the place of their positive form, so S3 reports
     * pairing one with the other as a repeat of the positive form, whichever comes first.
     */
    private static void rejectRepeatedElements(Members object) {
        Set<String> seen = new HashSet<>();
        for (Member member : object.members()) {
            String slot = switch (member.name()) {
                case "NotPrincipal", "NotAction", "NotResource" -> member.name().substring("Not".length());
                default -> member.name();
            };
            if (!seen.add(slot)) {
                throw malformed("Statement/policy already has instance of " + slot);
            }
        }
    }

    private static AwsException missing(String element) {
        return malformed("Missing required field " + element);
    }

    /** Only an empty principal or action; S3 words an empty resource as one that matches no action. */
    private static AwsException empty(String element) {
        return switch (element) {
            case "Resource", "NotResource" -> malformed(INAPPLICABLE);
            default -> malformed("Missing required field " + element + " cannot be empty!");
        };
    }

    private static AwsException duplicateCondition(String name) {
        return malformed("Duplicate condition element: " + name);
    }

    /**
     * A {@code MalformedPolicy} refusal worded {@code message}, carrying the {@code Detail} S3 locates it with where it
     * sends one for {@code message} in answer to the operation {@code named} checks a policy of
     * ({@link S3PolicyRefusals#detail}), each value of the refused statement the detail names written in as
     * {@code values} gives it: the action, the resource, the principal and its type, or the statement's {@code Sid}.
     * A value {@code values} gives as null, a {@code Sid} the statement does not name, leaves the refusal without the
     * detail: S3 names such a statement by a stand-in ({@code NO_ID-0}) the recordings give for one statement only. So
     * does a value capitals would change for a placeholder whose case no recording tells
     * ({@link S3PolicyRefusals.Detail#uncased}): S3 Control's principal type, recorded for {@code AWS} principals only.
     *
     * @throws IllegalStateException when the detail names a value {@code values} does not give
     */
    private static AwsException located(Named named, String message, Map<String, String> values) {
        return S3PolicyRefusals.detail(named.service(), named.operation(), MALFORMED_POLICY, message)
                .flatMap(detail -> filled(detail, values))
                .map(filled -> new AwsException(MALFORMED_POLICY, message, 400,
                        Map.<String, Object>of("Detail", filled)))
                .orElseGet(() -> malformed(message));
    }

    /**
     * {@code detail}, each placeholder written as the value {@code values} gives it, in capitals for one written in
     * capitals, in one pass; none where {@code values} gives a value as null, or one capitals would change for an
     * uncased placeholder.
     */
    private static Optional<String> filled(S3PolicyRefusals.Detail detail, Map<String, String> values) {
        Matcher placeholder = PLACEHOLDER.matcher(detail.template());
        StringBuilder filled = new StringBuilder();
        while (placeholder.find()) {
            String name = placeholder.group(1);
            String lower = name.toLowerCase(Locale.ROOT);
            if (!values.containsKey(lower)) {
                throw new IllegalStateException(S3PolicyRefusals.RESOURCE + " locates a refusal by "
                        + placeholder.group() + ", which the refused statement gives no value for");
            }
            String held = values.get(lower);
            if (held == null || detail.uncased().contains(name) && !held.equals(held.toUpperCase(Locale.ROOT))) {
                return Optional.empty();
            }
            placeholder.appendReplacement(filled, Matcher.quoteReplacement(name.equals(lower) ? held
                    : held.toUpperCase(Locale.ROOT)));
        }
        placeholder.appendTail(filled);
        return Optional.of(filled.toString());
    }

    private static AwsException malformed(String message) {
        return new AwsException(MALFORMED_POLICY, message, 400);
    }

    /** A JSON value as written: an object keeps every member, repeats included, in document order. */
    private sealed interface Value permits Members, Items, Scalar {
    }

    private record Member(String name, Value value) {
    }

    private record Members(List<Member> members) implements Value {

        List<Value> all(String name) {
            return members.stream().filter(member -> member.name().equals(name)).map(Member::value).toList();
        }

        Value first(String name) {
            return all(name).getFirst();
        }

        boolean has(String name) {
            return members.stream().anyMatch(member -> member.name().equals(name));
        }
    }

    private record Items(List<Value> items) implements Value {
    }

    private record Scalar(JsonToken token, String text) implements Value {
    }

    /** Reads the value at the parser's current token, leaving the parser on its last token. */
    private static Value read(JsonParser parser) {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.START_OBJECT) {
            List<Member> members = new ArrayList<>();
            for (JsonToken next = advance(parser); next != JsonToken.END_OBJECT; next = advance(parser)) {
                String name = parser.currentName();
                advance(parser);
                members.add(new Member(name, read(parser)));
            }
            return new Members(members);
        }
        if (token == JsonToken.START_ARRAY) {
            List<Value> items = new ArrayList<>();
            for (JsonToken next = advance(parser); next != JsonToken.END_ARRAY; next = advance(parser)) {
                items.add(read(parser));
            }
            return new Items(items);
        }
        return new Scalar(token, parser.getString());
    }

    private static JsonToken advance(JsonParser parser) {
        JsonToken next = parser.nextToken();
        if (next == null) {
            throw new UnexpectedEndOfInputException(parser, null, "Unexpected end of policy document");
        }
        return next;
    }

    /** Whether anything but whitespace follows the document; unparseable content counts. */
    private static boolean hasMore(JsonParser parser) {
        try {
            return parser.nextToken() != null;
        } catch (JacksonException expected) {
            // Content after the document that does not even tokenize is still content after it.
            return true;
        }
    }

    private static boolean isText(Value value) {
        return value instanceof Scalar scalar && scalar.token() == JsonToken.VALUE_STRING;
    }

    private static String textOf(Value value) {
        return isText(value) ? ((Scalar) value).text() : null;
    }

    /** The strings of an element the grammar has read as one string or a list of them. */
    private static List<String> textsOf(Value value) {
        if (value instanceof Items list) {
            return list.items().stream().map(S3BucketPolicyValidator::textOf).toList();
        }
        return List.of(textOf(value));
    }

    /**
     * What a policy put by {@code operation} of {@code service} names, checked on top of the grammar against what
     * {@code scope} says it can name, a principal no policy can name refused, and a principal {@code resolved} when the
     * policy is saved where {@code principalExists} says it exists; its condition keys, and whether its actions act on
     * its resources, only where {@code keysAndApplicability}.
     */
    private record Named(String service, String operation, ResourcePolicyScope scope, Predicate<String> resolved,
                         Predicate<String> principalExists, boolean keysAndApplicability) {

        boolean action(String action) {
            return scope.namesAction(action);
        }

        boolean conditionKey(String key) {
            return !keysAndApplicability || scope.namesConditionKey(key);
        }

        boolean resource(String resource) {
            return scope.namesResource(resource);
        }

        boolean principal(String principal) {
            return !StoredPolicyForm.neverPrincipal(principal)
                    && (!resolved.test(principal) || principalExists.test(principal));
        }

        Optional<String> inapplicable(List<String> actions, List<String> resources, boolean excluded) {
            return keysAndApplicability ? scope.inapplicableAction(actions, resources, excluded) : Optional.empty();
        }
    }
}
