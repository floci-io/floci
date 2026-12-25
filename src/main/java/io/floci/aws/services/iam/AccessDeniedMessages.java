package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.iam.IamPolicyEvaluator.Outcome;
import io.floci.aws.services.iam.IamPolicyEvaluator.Refusal;
import io.floci.aws.services.iam.IamPolicyEvaluator.SimulationDecision;
import io.floci.aws.services.iam.IamService.HeldPolicies;
import io.floci.aws.services.iam.IamService.HeldPolicy;
import io.floci.aws.services.iam.model.CallerContext;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The access denied message AWS returns when a policy refuses a call, and the end of it that names the
 * policy type that refused it (IAM User Guide, "Access denied error message examples").
 */
public final class AccessDeniedMessages {

    /**
     * What the guide's examples give a policy type: the reason an implicit denial ends with, the refused action at
     * {@code {action}}, or null when the guide gives none; the one an explicit denial ends with, and whether it then
     * names the denying policy by its ARN.
     */
    private record Wording(String noAllow, String explicitDeny, boolean namesPolicyArn) {}

    private static final String ACTION = "{action}";
    private static final Pattern NAMED_ACTION = Pattern.compile("[a-z0-9-]+:[A-Za-z0-9]+");

    /**
     * What the S3 user guide's 403 page's example of a denial by a Block Public Access setting itself says: the reason
     * it ends with, and, where the example says which call failed, the operation it calls and the action its message
     * names ({@code CopyObject} and {@code s3:CopyObject}); both null where it does not.
     */
    private record BlockPublicAccessExample(String reason, String operation, String action) {}

    /**
     * Each S3 Block Public Access setting's example, by the setting, as the S3 user guide's 403 page words it ("because
     * public ACLs are prevented by the BlockPublicAcls setting in S3 Block Public Access."); a setting whose example is
     * a denial by a policy type has none here. Vendored from the page by
     * {@code tools/aws/fetch_iam_access_denied_messages.py}.
     */
    private static final Map<String, BlockPublicAccessExample> BLOCK_PUBLIC_ACCESS_EXAMPLES = VendoredResources.read(
            "aws/iam-access-denied-messages.json", "S3 Block Public Access denial reasons", input -> {
                Map<String, BlockPublicAccessExample> examples = new HashMap<>();
                JacksonConfig.jsonMapper().readTree(input).path("blockPublicAccess").properties().forEach(setting -> {
                    JsonNode said = setting.getValue();
                    String reason = said.path("reason").asString(null);
                    String operation = said.path("operation").asString(null);
                    String action = said.path("action").asString(null);
                    if (reason == null || reason.isBlank() || (operation == null) != (action == null)
                            || action != null && !NAMED_ACTION.matcher(action).matches()) {
                        throw new IllegalStateException("Malformed S3 Block Public Access denial: " + setting);
                    }
                    if (said.path("policyType").isMissingNode()) {
                        examples.put(setting.getKey(), new BlockPublicAccessExample(reason, operation, action));
                    }
                });
                return Map.copyOf(examples);
            });

    /**
     * Each policy type the IAM user guide's access denied examples give, by its name as the guide words it, generated
     * from the guide's troubleshooting page by {@code tools/aws/fetch_iam_access_denied_messages.py}.
     */
    private static final Map<String, Wording> WORDINGS = VendoredResources.read(
            "aws/iam-access-denied-messages.json", "IAM access denied messages", input -> {
                JsonNode types = JacksonConfig.jsonMapper().readTree(input).path("policyTypes");
                if (!types.isObject() || types.isEmpty()) {
                    throw new IllegalStateException("Malformed IAM access denied message table");
                }
                Map<String, Wording> wordings = new HashMap<>();
                for (JsonNode type : types) {
                    JsonNode explicitDeny = type.path("explicitDeny");
                    String noAllow = type.path("noAllow").path("reason").asString(null);
                    if (!type.path("name").isString() || !explicitDeny.path("reason").isString()
                            || noAllow != null && !noAllow.contains(ACTION)) {
                        throw new IllegalStateException("Malformed IAM access denied message table: " + type);
                    }
                    wordings.put(type.get("name").asString(), new Wording(noAllow,
                            explicitDeny.get("reason").asString(), explicitDeny.path("namesPolicyArn").asBoolean()));
                }
                return Map.copyOf(wordings);
            });

    /**
     * A policy type the end of the message names, worded as the guide's example of it words it: each constant is the
     * guide's name of the type, upper-cased, with each run of other characters as an underscore.
     */
    public enum PolicyType {
        SERVICE_CONTROL_POLICY,
        RESOURCE_BASED_POLICY,
        ROLE_TRUST_POLICY,
        IDENTITY_BASED_POLICY,
        PERMISSIONS_BOUNDARY,
        SESSION_POLICY,
        VPC_ENDPOINT_POLICY;

        private final Wording wording;

        PolicyType() {
            this.wording = WORDINGS.entrySet().stream()
                    .filter(named -> named.getKey().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_")
                            .equals(name()))
                    .map(Map.Entry::getValue)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("The IAM access denied message table gives no "
                            + "policy type named as " + name()));
        }

        public String explicitDeny() {
            return explicitDeny(null);
        }

        /**
         * Names the policy by its ARN too when one is given and the guide's example of the type names the denying
         * policy so, as AWS names a managed policy or a boundary.
         */
        public String explicitDeny(String policyArn) {
            return wording.explicitDeny() + (policyArn == null || !wording.namesPolicyArn() ? "" : ": " + policyArn);
        }

        /**
         * @throws IllegalStateException when the guide gives no implicit denial of the type
         */
        public String noAllow(String action) {
            if (wording.noAllow() == null) {
                throw new IllegalStateException("The IAM access denied message table gives no implicit denial by "
                        + "a " + name());
            }
            return wording.noAllow().replace(ACTION, action);
        }

        public String refusal(SimulationDecision decision, String action, String policyArn) {
            return decision == SimulationDecision.EXPLICIT_DENY ? explicitDeny(policyArn) : noAllow(action);
        }
    }

    private static final String USER = "User: ";
    private static final String NOT_AUTHORIZED = " is not authorized to perform: ";

    private AccessDeniedMessages() {
    }

    /** The message, ending with {@code reason} when there is one. */
    public static String notAuthorized(String callerArn, String action, String resource, String reason) {
        return USER + callerArn + NOT_AUTHORIZED + action + " on resource: " + resource
                + (reason == null ? "" : " " + reason);
    }

    /**
     * The reason a denial by the S3 Block Public Access setting {@code setting} ends with where the setting itself
     * refused the call, as the S3 user guide's 403 page words it; none for a setting it gives no such example of.
     */
    public static Optional<String> blockPublicAccessReason(String setting) {
        return Optional.ofNullable(BLOCK_PUBLIC_ACCESS_EXAMPLES.get(setting)).map(BlockPublicAccessExample::reason);
    }

    /**
     * The action a denial by the S3 Block Public Access setting {@code setting} of the call {@code operation} names,
     * where the S3 user guide's 403 page's example of that setting is a refusal of that call: its CopyObject example
     * names {@code s3:CopyObject}, not the action IAM authorizes the copy as. None for another call.
     */
    public static Optional<String> blockPublicAccessAction(String setting, String operation) {
        return Optional.ofNullable(BLOCK_PUBLIC_ACCESS_EXAMPLES.get(setting))
                .filter(example -> operation != null && operation.equals(example.operation()))
                .map(BlockPublicAccessExample::action);
    }

    /** {@code message}, a {@link #notAuthorized} message, naming {@code callerArn} as its caller instead. */
    public static String withCaller(String message, String callerArn) {
        int end = message.indexOf(NOT_AUTHORIZED);
        return message.startsWith(USER) && end > 0 ? USER + callerArn + message.substring(end) : message;
    }

    /** {@code message}, a {@link #notAuthorized} message, writing the action it names as {@code spelling} gives it. */
    public static String withAction(String message, UnaryOperator<String> spelling) {
        int start = message.indexOf(NOT_AUTHORIZED);
        if (!message.startsWith(USER) || start < 0) {
            return message;
        }
        start += NOT_AUTHORIZED.length();
        int end = message.indexOf(" on resource: ", start);
        if (end < 0) {
            return message;
        }
        String action = message.substring(start, end);
        return message.replace(action, spelling.apply(action));
    }

    /**
     * The end of the message naming {@code refusal}, the policy type that refused {@code action} as the decision
     * record gives it ({@link IamPolicyEvaluator.DecisionRecord#refusal}), by its explicit deny or by the allow it
     * lacks; null for no refusal. An identity policy's explicit deny names the managed policy that holds the denying
     * statement by its ARN, and a boundary's names the boundary's, as AWS does; an inline policy, and a document
     * {@code held} does not hold by ARN, name none. AWS names one of several denying identity policies at random, and
     * this names the one the record's statement is in.
     */
    public static String reason(Refusal refusal, CallerContext caller, HeldPolicies held, String action) {
        if (refusal == null) {
            return null;
        }
        SimulationDecision decision = refusal.outcome() == Outcome.EXPLICIT_DENY
                ? SimulationDecision.EXPLICIT_DENY : SimulationDecision.IMPLICIT_DENY;
        return switch (refusal.layer()) {
            case SERVICE_CONTROL -> PolicyType.SERVICE_CONTROL_POLICY.refusal(decision, action, null);
            case IDENTITY -> PolicyType.IDENTITY_BASED_POLICY.refusal(decision, action,
                    decision == SimulationDecision.EXPLICIT_DENY ? heldArn(refusal, caller, held) : null);
            case RESOURCE -> PolicyType.RESOURCE_BASED_POLICY.refusal(decision, action, null);
            case PERMISSIONS_BOUNDARY -> PolicyType.PERMISSIONS_BOUNDARY.refusal(decision, action,
                    held == null ? null : held.permissionsBoundaryArn());
            case SESSION -> PolicyType.SESSION_POLICY.refusal(decision, action, null);
            case VPC_ENDPOINT -> PolicyType.VPC_ENDPOINT_POLICY.refusal(decision, action, null);
        };
    }

    /**
     * The ARN of the held policy whose document holds the refusal's statement, or null for none held by ARN: the one
     * at the statement's position, as a user's or role's policies are collected in the order {@code held} lists them,
     * and otherwise the first held with the same document, for a caller whose documents are collected differently.
     */
    private static String heldArn(Refusal refusal, CallerContext caller, HeldPolicies held) {
        int document = refusal.statement() == null ? -1 : refusal.statement().document();
        List<String> documents = caller.identityPolicies();
        if (held == null || documents == null || document < 0 || document >= documents.size()) {
            return null;
        }
        String denying = documents.get(document);
        if (document < held.identity().size() && denying.equals(held.identity().get(document).document())) {
            return held.identity().get(document).arn();
        }
        return held.identity().stream()
                .filter(policy -> denying.equals(policy.document()))
                .findFirst()
                .map(HeldPolicy::arn)
                .orElse(null);
    }
}
