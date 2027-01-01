package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What IAM does with an incomplete ARN in a policy's {@code Resource} or {@code NotResource}, as
 * {@code tools/aws/fetch_iam_incomplete_arns.py} vendors it into {@code aws/iam-incomplete-arns.json} from the IAM User
 * Guide and AWS's evaluation suite. The guide's note, given under the policy grammar's {@code resource_string}, which
 * both elements hold: "When you specify an incomplete ARN (one with fewer than the standard six fields) in an
 * identity-based policy, AWS automatically completes the ARN by adding wildcard characters (*) to all missing fields",
 * and "session policies passed to AWS STS AssumeRole, AssumeRoleWithWebIdentity, and AssumeRoleWithSAML requests, do
 * not support incomplete ARNs. Using an incomplete ARN in a session policy will result in a
 * MalformedPolicyDocumentException error". The guide's page on policies makes a managed policy identity-based
 * wherever it is used: "Managed policies – Standalone identity-based policies". The suite records the message each
 * refusing operation answers, where it has one.
 *
 * <p>A field is counted outside a policy variable, so the colon of {@code ${aws:username}} separates none.
 */
final class IamIncompleteArns {

    static final String RESOURCE_NAME = "aws/iam-incomplete-arns.json";
    private static final String PLACEHOLDER = "{resource}";

    /**
     * The completion rule: the fill, the fields of a complete ARN, the scheme an ARN begins with (the first field of
     * the guide's example, {@code arn:aws:sqs}), whether a managed policy is identity-based, and the refusal.
     */
    private record Rule(String fill, int fields, String scheme, boolean managedIdentityBased, Set<String> refusing,
                        String code, int status, Map<String, String> messages) {
    }

    private static final class Holder {
        static final Rule RULE = VendoredResources.read(RESOURCE_NAME, "IAM incomplete ARNs", IamIncompleteArns::rule);
    }

    private IamIncompleteArns() {
    }

    private static Rule rule(InputStream input) throws IOException {
        JsonNode read = JacksonConfig.jsonMapper().readTree(input);
        JsonNode completed = read.path("completed");
        JsonNode refused = read.path("refused");
        JsonNode identityBased = read.path("managedPolicies").path("identityBased");
        String incomplete = JsonNodes.asText(completed.path("example").path("incomplete"), "");
        String complete = JsonNodes.asText(completed.path("example").path("complete"), "");
        String scheme = incomplete.contains(":") ? incomplete.substring(0, incomplete.indexOf(':') + 1) : "";
        if (!completed.path("fill").isString() || !completed.path("fields").isInt()
                || scheme.length() < 2 || !complete.startsWith(scheme) || !identityBased.isBoolean()
                || !refused.path("operations").isArray() || !refused.path("code").isString()
                || !refused.path("status").isInt()) {
            throw new IllegalStateException("Malformed table of incomplete ARNs: " + read);
        }
        Set<String> refusing = new LinkedHashSet<>();
        refused.path("operations").forEach(operation -> refusing.add(JsonNodes.asText(operation)));
        Map<String, String> messages = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : read.path("messages").properties()) {
            String message = JsonNodes.asText(entry.getValue().path("message"), null);
            if (message == null || !message.contains(PLACEHOLDER)) {
                throw new IllegalStateException("Malformed message of incomplete ARNs: " + entry);
            }
            messages.put(entry.getKey(), message);
            refusing.add(entry.getKey());
        }
        return new Rule(JsonNodes.asText(completed.path("fill")), completed.path("fields").intValue(), scheme,
                identityBased.booleanValue(), Set.copyOf(refusing), JsonNodes.asText(refused.path("code")),
                refused.path("status").intValue(), Map.copyOf(messages));
    }

    /** Whether a managed policy is identity-based, so an incomplete ARN in it is completed wherever it is read. */
    static boolean managedPoliciesIdentityBased() {
        return Holder.RULE.managedIdentityBased();
    }

    /** {@code patterns} as an identity-based policy is read: each incomplete ARN completed, the rest as written. */
    static List<String> completed(List<String> patterns) {
        List<String> completed = new ArrayList<>(patterns.size());
        for (String pattern : patterns) {
            completed.add(completed(pattern));
        }
        return completed;
    }

    /** {@code pattern} with the fill in each field it lacks, where it is an incomplete ARN; as written otherwise. */
    static String completed(String pattern) {
        Rule rule = Holder.RULE;
        if (!incomplete(pattern)) {
            return pattern;
        }
        StringBuilder completed = new StringBuilder(pattern);
        for (int field = fields(pattern); field < rule.fields(); field++) {
            completed.append(':').append(rule.fill());
        }
        return completed.toString();
    }

    /** Whether {@code pattern} is an ARN with fewer fields than a complete one. */
    static boolean incomplete(String pattern) {
        return pattern != null && pattern.startsWith(Holder.RULE.scheme()) && fields(pattern) < Holder.RULE.fields();
    }

    /**
     * Refuses the session policy {@code policy} that {@code operation} is passed when it holds an incomplete ARN and
     * the operation refuses one, with the code and status botocore gives the error and the message AWS's suite records
     * of the operation, naming the first such ARN in the document; no message where the suite records none. The ARNs
     * are those of the elements the policy grammar's resource block names ({@link StoredPolicyForm#blockElements}). A
     * document that is not JSON is left to what reads it as a policy.
     */
    static void checkSessionPolicy(String operation, String policy) {
        Rule rule = Holder.RULE;
        if (policy == null || !rule.refusing().contains(operation)) {
            return;
        }
        JsonNode document;
        try {
            document = JacksonConfig.jsonMapper().readTree(policy);
        } catch (JacksonException e) {
            return;
        }
        JsonNode statements = document.path(StoredPolicyForm.blockElement("statement"));
        for (JsonNode statement : statements.isArray() ? statements : List.of(statements)) {
            for (String element : StoredPolicyForm.blockElements("resource")) {
                for (String pattern : JsonNodes.strings(statement.path(element))) {
                    if (incomplete(pattern)) {
                        String message = rule.messages().get(operation);
                        throw new AwsException(rule.code(),
                                message == null ? null : message.replace(PLACEHOLDER, pattern), rule.status());
                    }
                }
            }
        }
    }

    /** How many colon-separated fields {@code arn} has, a colon inside a policy variable separating none. */
    private static int fields(String arn) {
        int fields = 1;
        int depth = 0;
        for (int at = 0; at < arn.length(); at++) {
            char c = arn.charAt(at);
            if (c == '$' && at + 1 < arn.length() && arn.charAt(at + 1) == '{') {
                depth++;
                at++;
            } else if (c == '}' && depth > 0) {
                depth--;
            } else if (c == ':' && depth == 0) {
                fields++;
            }
        }
        return fields;
    }
}
