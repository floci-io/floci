package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * Whether a policy document a write was handed is a policy document, and the sentence IAM refuses
 * one that is not with.
 *
 * <p>Every operation here models {@code MalformedPolicyDocument}, "the request was rejected because
 * the policy document was malformed", and nothing in this package answered it: a document that was
 * no policy at all was stored and only told apart later, when something tried to decide with it. A
 * trust policy that is not a policy is the sharpest case, since the evaluator reads one it cannot
 * parse as matching nothing, so a role written that way can no longer be assumed.
 *
 * <p>Two readings are applied, and which of them an operation asks for follows what the document
 * is rather than which operation writes it:
 *
 * <ul>
 *   <li>the <em>grammar</em>, which every policy document is held to: it has to parse as a JSON
 *       object and carry {@code Statement}, "the main element for a policy. This element is
 *       required.";</li>
 *   <li>the <em>values</em> the elements declare, which an identity-based document is held to: the
 *       version it declares has to be one the language defines, a statement's {@code Effect} has to
 *       be {@code Allow} or {@code Deny} compared literally, an action it names has to be prefaced
 *       by a vendor or be the bare wildcard, and a resource it names has to be named by ARN or by
 *       the wildcard.</li>
 * </ul>
 *
 * <p>A managed policy's document is held to its statements' own elements as well, each statement
 * naming the actions it is about and the resources those apply to. A trust policy is held to the
 * grammar alone, and to its own wording of it: IAM validates a role's trust policy with a validator
 * that tells a document which does not parse from one that parses and describes no statement, where
 * the identity validator answers one sentence for both.
 *
 * <p>The wordings are AWS's own, taken from its emulator's implementation rather than from a
 * capture or a published sentence, which {@code docs/services/iam.md} records. What is already
 * stored is not re-read: this answers what a request supplies.
 *
 * <p>A null document is nothing to judge and passes: a required member the request leaves out is
 * what the constraints ahead of the operation answer, and they answer it as absent. Every write
 * here reaches this through {@link IamService}, so a caller that never touches the Query front
 * door, a CloudFormation provisioner among them, is held to the same reading, and each write asks
 * for it where AWS answers it: before the name clash on a create, before the entity is resolved on
 * {@code UpdateAssumeRolePolicy} and {@code CreatePolicyVersion}, and after the holder is resolved
 * on the three inline writes, which answer {@code NoSuchEntity} for a principal that is not there
 * whatever document the request carried.
 */
final class IamPolicyDocuments {

    /** The two effects a statement may declare, compared as written. */
    private static final List<String> EFFECTS = List.of("Allow", "Deny");

    /** What every supplied document that is no policy document is refused with. */
    private static final String SYNTAX_ERRORS_IN_POLICY = "Syntax errors in policy.";

    /** The same for a role's trust policy, whose validator words the two cases apart. */
    private static final String TRUST_POLICY_INVALID_JSON = "This policy contains invalid Json";

    /** A trust policy that parses and describes no statement. */
    private static final String TRUST_POLICY_NO_STATEMENTS = "Policy has no statements";

    private static final String STATEMENT_WITHOUT_ACTIONS = "Policy statement must contain actions.";

    private static final String STATEMENT_WITHOUT_RESOURCES = "Policy statement must contain resources.";

    /**
     * What an INLINE write refuses a statement with whose effect is a case variant or no string
     * ("allow", true). The managed validator words that clause {@link #SYNTAX_ERRORS_IN_POLICY},
     * the one clause of an identity-based document the two validators still do not word alike, so
     * each passes the sentence its own callers are owed. A string no effect spells in any case
     * ("Maybe") is {@link #SYNTAX_ERRORS_IN_POLICY} on both.
     */
    private static final String POLICY_PARSE_FAILED = "The policy failed legacy parsing";

    /**
     * What a statement naming an action that no vendor prefaces is refused with. AWS words the
     * clause for actions and condition keys together, and only the actions are read here, a
     * condition key being a value neither validator reads yet.
     */
    private static final String ACTION_WITHOUT_VENDOR =
            "Actions/Conditions must be prefaced by a vendor, e.g., iam, sdb, ec2, etc.";

    /** Recorded for an identity policy carrying a {@code Principal}, wholly fixed text. */
    private static final String IDENTITY_WITH_PRINCIPAL = "Policy document should not specify a principal.";

    /** Recorded for a trust policy naming no principal. AWS writes it without a full stop. */
    private static final String TRUST_WITHOUT_PRINCIPAL = "Missing required field Principal";

    /** Recorded for a trust policy granting an action outside the STS namespace. */
    private static final String TRUST_WITH_FOREIGN_ACTION =
            "AssumeRole policy may only specify STS AssumeRole actions.";

    /** The namespace a trust policy's actions belong to. */
    private static final String STS_NAMESPACE = "sts:";

    private static final String ANY_ACTION = "*";

    private static final String ANY_RESOURCE = "*";

    private static final String ARN_PREFIX = "arn:";

    /** Parsing is a pure function of the text, and this reader holds no state of its own. */
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /**
     * Why a document is no policy document, which is what lets each caller word it as IAM does: a
     * text that is no JSON object failed to parse, where an object without {@code Statement}
     * parsed and described nothing.
     */
    private enum Grammar { SYNTAX, NO_STATEMENTS, NO_ACTIONS, NO_RESOURCES }

    private IamPolicyDocuments() {
    }

    /**
     * Holds {@code document} to what a role's trust policy must be. The grammar alone: a trust
     * policy names a principal and the actions it may take rather than resources, so the elements
     * an identity-based statement must carry are not asked of it, and neither are the values an
     * identity-based document declares.
     */
    static void checkTrustPolicy(String document) {
        if (document == null) {
            return;
        }
        Grammar defect = grammarDefect(document);
        if (defect == Grammar.SYNTAX) {
            throw malformed(TRUST_POLICY_INVALID_JSON);
        }
        if (defect == Grammar.NO_STATEMENTS) {
            throw malformed(TRUST_POLICY_NO_STATEMENTS);
        }
        checkTrustValues(document);
    }

    /**
     * The two rules a trust policy's statements are held to beyond the grammar, both recorded
     * against a real account on 2026-10-29 as 400 {@code MalformedPolicyDocument} and both applied
     * on {@code CreateRole} and {@code UpdateAssumeRolePolicy}, which AWS validates alike.
     *
     * <p>A statement has to name a principal, since a trust policy that names none can be assumed
     * by nobody and AWS refuses to store it. It has to name one rather than merely carry the
     * element, so a {@code Principal} that is null or an empty list is the element absent as far
     * as this rule reads it, which is how {@link #namesSomething} reads every element and what the
     * evaluator makes of such a value anyway. {@code NotPrincipal} names none either: the IAM
     * reference says "You cannot use the {@code NotPrincipal} element in an IAM identity-based
     * policy nor in an IAM role trust policy", so a statement carrying it and no {@code Principal}
     * is answered by the sentence recorded for a missing one.
     *
     * <p>And the actions it grants have to be STS's. The rule is read on the namespace, which is
     * what the recording tested, a document granting an action of another service: an
     * {@code sts:} action this emulator does not model still passes, because which actions AWS
     * refuses inside that namespace is not recorded, and {@code *} passes as the wildcard that
     * includes the assume actions. The namespace is read whatever its case, as AWS reads an action
     * at all: "The prefix and the action name are case insensitive." It is read on {@code Action}
     * alone, since a statement naming {@code NotAction} grants every action but the ones it names,
     * the assume actions among them, and no recording says what AWS makes of that. Refusing either
     * would be a refusal of this emulator's own invention, where the cost of being narrow is only
     * that a document AWS would refuse is stored.
     */
    private static void checkTrustValues(String document) {
        JsonNode root = parse(document);
        if (root == null || !root.isObject()) {
            return;
        }
        for (JsonNode statement : statements(root)) {
            if (!namesSomething(statement, "Principal")) {
                throw malformed(TRUST_WITHOUT_PRINCIPAL);
            }
            for (String action : elementValues(statement, "Action")) {
                if (!ANY_ACTION.equals(action) && !namesStsNamespace(action)) {
                    throw malformed(TRUST_WITH_FOREIGN_ACTION);
                }
            }
        }
    }

    /**
     * Whether an action value belongs to the namespace a trust policy's actions must come from,
     * read however the document spells it: AWS reads an action's prefix and name case
     * insensitively, so {@code STS:AssumeRole} is the action {@code sts:AssumeRole} is.
     */
    private static boolean namesStsNamespace(String action) {
        return action.regionMatches(true, 0, STS_NAMESPACE, 0, STS_NAMESPACE.length());
    }

    /**
     * Holds {@code document} to what an inline identity policy must be: the grammar, worded as the
     * identity validator words it, and the values the language defines.
     */
    static void checkInlinePolicy(String document) {
        if (document == null) {
            return;
        }
        checkIdentityGrammar(document, false);
        checkIdentityValues(document, POLICY_PARSE_FAILED);
    }

    /**
     * Holds {@code document} to what a managed policy must be, which is an inline policy's reading
     * and its statements' own elements besides: every statement of an identity-based policy names
     * the actions it is about and the resources they apply to.
     */
    static void checkManagedPolicy(String document) {
        if (document == null) {
            return;
        }
        checkIdentityGrammar(document, true);
        checkIdentityValues(document, SYNTAX_ERRORS_IN_POLICY);
    }

    /**
     * Whether {@code document} reads as a policy document at all, which is the grammar above
     * answered as a boolean for a caller that needs no sentence of its own.
     * {@link IamPolicyEvaluator} asks this of a document a request supplied, the four operations
     * taking one answering the input rather than deciding from a text they cannot read, so the
     * writes here and that gate hold a document to the same top-level shape.
     */
    static boolean readsAsPolicyDocument(String document) {
        return document != null && grammarDefect(document) == null;
    }

    private static void checkIdentityGrammar(String document, boolean statementElements) {
        Grammar defect = grammarDefect(document);
        if (defect == null) {
            defect = statementElementDefect(document, statementElements);
        }
        if (defect == null) {
            return;
        }
        throw malformed(switch (defect) {
            case SYNTAX, NO_STATEMENTS -> SYNTAX_ERRORS_IN_POLICY;
            case NO_ACTIONS -> STATEMENT_WITHOUT_ACTIONS;
            case NO_RESOURCES -> STATEMENT_WITHOUT_RESOURCES;
        });
    }

    /**
     * The values an identity-based document declares, read after the grammar and only for a
     * document the grammar accepted, so a text that is no policy is answered as one rather than
     * through whichever value it happens to carry.
     */
    private static void checkIdentityValues(String document, String unreadableEffect) {
        JsonNode root = parse(document);
        if (root == null || !root.isObject()) {
            return;
        }
        JsonNode version = root.get("Version");
        if (version != null && !version.isNull() && !StoredPolicyForm.VERSIONS.contains(JsonNodes.asText(version))) {
            throw malformed(SYNTAX_ERRORS_IN_POLICY);
        }
        for (JsonNode statement : statements(root)) {
            JsonNode effect = statement.get("Effect");
            if (effect != null && !EFFECTS.contains(JsonNodes.asText(effect))) {
                // Recorded against AWS: a string no effect spells ("Maybe") is a syntax error on every
                // write; any other miss (a case variant, a non-string) takes the caller's sentence.
                boolean undefinedName = effect.isTextual()
                        && EFFECTS.stream().noneMatch(JsonNodes.asText(effect)::equalsIgnoreCase);
                throw malformed(undefinedName ? SYNTAX_ERRORS_IN_POLICY : unreadableEffect);
            }
            // Recorded on CreatePolicy and on the inline writes: an identity policy says who it
            // is attached to by being attached, so a principal inside it is a document AWS
            // refuses. Either spelling of the element is one: the IAM reference puts them in one
            // sentence, "You cannot use the NotPrincipal element in an IAM identity-based policy
            // nor in an IAM role trust policy", and the recorded sentence is this package's answer
            // to both, the one AWS gives for the element it was recorded on.
            if (statement.has("Principal") || statement.has("NotPrincipal")) {
                throw malformed(IDENTITY_WITH_PRINCIPAL);
            }
            for (String action : elementValues(statement, "Action", "NotAction")) {
                if (!prefacedByVendor(action)) {
                    throw malformed(ACTION_WITHOUT_VENDOR);
                }
            }
            for (String resource : elementValues(statement, "Resource", "NotResource")) {
                if (!resource.startsWith(ARN_PREFIX) && !ANY_RESOURCE.equals(resource)) {
                    throw malformed("Resource " + resource + " must be in ARN format or \""
                            + ANY_RESOURCE + "\".");
                }
            }
        }
    }

    /**
     * Why {@code document} is no policy document at all, or null when it is one. The one place the
     * top-level grammar is read, so every operation taking a document refuses the same texts.
     */
    private static Grammar grammarDefect(String document) {
        JsonNode root = parse(document);
        if (root == null || !root.isObject()) {
            return Grammar.SYNTAX;
        }
        return root.has("Statement") ? null : Grammar.NO_STATEMENTS;
    }

    /**
     * The element a statement of an identity-based policy names nothing for, or null when every
     * statement names both. A statement that is not an object is no statement, which is the syntax
     * defect rather than a missing element.
     */
    private static Grammar statementElementDefect(String document, boolean managed) {
        JsonNode root = parse(document);
        JsonNode declared = root == null ? null : root.get("Statement");
        if (declared == null) {
            return null;
        }
        // Statement is one statement object or a list of them: a string, a number or null is no
        // statement, for an inline policy as much as a managed one.
        if (!declared.isObject() && !declared.isArray()) {
            return Grammar.SYNTAX;
        }
        // A managed policy with no statement at all is refused; an inline one pinned as accepted.
        if (managed && declared.isArray() && declared.isEmpty()) {
            return Grammar.SYNTAX;
        }
        for (JsonNode statement : declared.isArray() ? declared : List.of(declared)) {
            if (!statement.isObject()) {
                return Grammar.SYNTAX;
            }
            if (!managed) {
                continue;
            }
            if (!namesSomething(statement, "Action", "NotAction")) {
                return Grammar.NO_ACTIONS;
            }
            if (!namesSomething(statement, "Resource", "NotResource")) {
                return Grammar.NO_RESOURCES;
            }
        }
        return null;
    }

    /** The statements of a document the grammar accepted, a lone statement object included. */
    private static List<JsonNode> statements(JsonNode root) {
        JsonNode declared = root.get("Statement");
        if (declared == null) {
            return List.of();
        }
        List<JsonNode> statements = new ArrayList<>();
        for (JsonNode statement : declared.isArray() ? declared : List.of(declared)) {
            if (statement.isObject()) {
                statements.add(statement);
            }
        }
        return statements;
    }

    /**
     * Whether a statement names anything under any of {@code spellings}. An element that is absent,
     * null or an empty list names nothing, so it satisfies no requirement of the grammar.
     */
    private static boolean namesSomething(JsonNode statement, String... spellings) {
        for (String spelling : spellings) {
            JsonNode element = statement.get(spelling);
            if (element == null || element.isNull()) {
                continue;
            }
            if (element.isArray() && element.isEmpty()) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * Every value a statement names under {@code spellings}, in the order the document carries
     * them, which is how both pattern elements are read: the actions a statement is about and the
     * resources they apply to. A value that is no string names the text of that value, which is
     * how the {@code Version} and the {@code Effect} above are already read: a number or a boolean
     * is held to naming a value of its element rather than passed over, so {@code 123} and
     * {@code "123"} are refused alike. A null names nothing, as {@link #namesSomething} reads it,
     * and a list or an object is no value of these elements at all.
     */
    private static List<String> elementValues(JsonNode statement, String... spellings) {
        List<String> values = new ArrayList<>();
        for (String spelling : spellings) {
            JsonNode element = statement.get(spelling);
            if (element == null) {
                continue;
            }
            for (JsonNode value : element.isArray() ? element : List.of(element)) {
                if (value.isValueNode() && !value.isNull()) {
                    values.add(JsonNodes.asText(value));
                }
            }
        }
        return values;
    }

    /**
     * Whether an action value names the vendor the language asks for. The grammar writes an action
     * as "a service namespace, a colon, and the name of an action", and an action element may name
     * the bare wildcard instead, which stands for every action there is. So a value is prefaced
     * when it carries a namespace before a colon, whatever the name after it spells, the wildcards
     * the reference admits in an action name included ({@code s3:*} and {@code iam:*AccessKey*} are
     * its own examples). The namespace is asked for rather than looked up: no sentence says AWS
     * refuses an action whose vendor it does not publish, and refusing one here would turn a
     * service this emulator has yet to model into a document nobody can store.
     */
    private static boolean prefacedByVendor(String action) {
        return ANY_ACTION.equals(action) || action.indexOf(':') > 0;
    }

    private static JsonNode parse(String document) {
        if (document == null) {
            return null;
        }
        try {
            // The WHOLE text has to be the document: a member taking one takes "the complete,
            // valid JSON text of an IAM policy", so an object with anything after it is no policy
            // document, which is what FAIL_ON_TRAILING_TOKENS answers here.
            return MAPPER.readTree(document);
        } catch (JacksonException unreadable) {
            // Not JSON, so no policy document either, and the caller's sentence says so.
            return null;
        }
    }

    private static AwsException malformed(String message) {
        return new AwsException("MalformedPolicyDocument", message, 400);
    }
}
