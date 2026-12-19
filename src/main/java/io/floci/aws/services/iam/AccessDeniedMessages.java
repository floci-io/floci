package io.floci.aws.services.iam;

import io.floci.aws.services.iam.IamPolicyEvaluator.Outcome;
import io.floci.aws.services.iam.IamPolicyEvaluator.Refusal;
import io.floci.aws.services.iam.IamPolicyEvaluator.SimulationDecision;
import io.floci.aws.services.iam.IamService.HeldPolicies;
import io.floci.aws.services.iam.IamService.HeldPolicy;
import io.floci.aws.services.iam.model.CallerContext;

import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The access denied message AWS returns when a policy refuses a call, and the end of it that names the
 * policy type that refused it (IAM User Guide, "Access denied error message examples").
 */
public final class AccessDeniedMessages {

    /** A policy type the end of the message names, as AWS words it. */
    public enum PolicyType {
        SERVICE_CONTROL_POLICY("a", "service control policy"),
        RESOURCE_BASED_POLICY("a", "resource-based policy"),
        ROLE_TRUST_POLICY("the", "role trust policy"),
        IDENTITY_BASED_POLICY("an", "identity-based policy"),
        PERMISSIONS_BOUNDARY("a", "permissions boundary"),
        SESSION_POLICY("a", "session policy");

        private final String article;
        private final String name;

        PolicyType(String article, String name) {
            this.article = article;
            this.name = name;
        }

        public String explicitDeny() {
            return explicitDeny(null);
        }

        /** Names the policy by its ARN too when one is given, as AWS names a managed policy or a boundary. */
        public String explicitDeny(String policyArn) {
            return "with an explicit deny in " + article + " " + name + (policyArn == null ? "" : ": " + policyArn);
        }

        public String noAllow(String action) {
            return "because no " + name + " allows the " + action + " action";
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
