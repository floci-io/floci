package io.floci.aws.services.iam;

import io.floci.aws.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Evaluates the federated principal and SAML action in a role trust policy, and hands each statement's
 * {@code Condition} to {@link IamPolicyEvaluator#conditionMatches}, the condition engine every other policy is read
 * with, so a trust policy reads every operator AWS gives (the set operators, {@code ...IfExists}, {@code Null}) as an
 * identity policy does.
 */
@ApplicationScoped
public class SAMLTrustPolicyEvaluator {
    private static final String SAML_ACTION = IamAuthorizedActions.actionFor("sts", "AssumeRoleWithSAML");
    /** The prefix of the keys the Service Authorization Reference gives a SAML assertion's claims, {@code saml:aud}. */
    private static final String SAML_KEY_PREFIX = "saml:";
    private final ObjectMapper mapper;
    private final IamPolicyEvaluator policyEvaluator;

    @Inject
    public SAMLTrustPolicyEvaluator(ObjectMapper mapper, IamPolicyEvaluator policyEvaluator) {
        this.mapper = mapper;
        this.policyEvaluator = policyEvaluator;
    }

    /**
     * {@code claims} are the assertion's claims by name, which a policy reads under the
     * Service Authorization Reference's {@code saml:} keys ({@code saml:aud}, {@code saml:sub}).
     * {@code roleSessionName} is the assertion's {@code RoleSessionName} attribute, which a policy
     * reads as {@code sts:RoleSessionName}, or null when the assertion carries none. {@code requestKeys}
     * holds every other key of the request under its full name: its global keys and its connection's,
     * none of them a signer's, the tags of the role being assumed under the keys the generated table
     * gives its type ({@code aws:ResourceTag/<key>}, {@code iam:ResourceTag/<key>}), the session tags
     * the assertion passes, as {@code aws:RequestTag/<key>} and {@code aws:TagKeys}, and the source
     * identity it sets, as {@code sts:SourceIdentity}.
     */
    public boolean allows(String document, String providerArn, Map<String, List<String>> claims,
                          String roleSessionName, Map<String, List<String>> requestKeys) {
        return allows(SAML_ACTION, document, providerArn, claims, roleSessionName, requestKeys);
    }

    /**
     * Whether the trust policy lets this assertion's holder perform {@code action} beside the assume, an action
     * the generated {@code iam-authorized-actions.json} gives it for a value the assertion sets
     * ({@code sts:SetSourceIdentity}, {@code sts:TagSession}), read on the same document with the same principal
     * and the same conditions as the assume itself.
     */
    public boolean allowsCompanion(String action, String document, String providerArn,
                                   Map<String, List<String>> claims, String roleSessionName,
                                   Map<String, List<String>> requestKeys) {
        return allows(action, document, providerArn, claims, roleSessionName, requestKeys);
    }


    private boolean allows(String action, String document, String providerArn,
                           Map<String, List<String>> claims, String roleSessionName,
                           Map<String, List<String>> requestKeys) {
        try {
            JsonNode root = mapper.readTree(document);
            JsonNode statements = root.path("Statement");
            if (!TrustPolicyStatements.wellFormed(statements)) {
                return false;
            }
            Map<String, List<String>> context = context(claims, roleSessionName, requestKeys);
            String version = JsonNodes.asText(root.path("Version"), null);
            if (statements.isArray()) {
                boolean allowed = false;
                for (JsonNode statement : statements) {
                    int result = evaluate(action, statement, providerArn, context, version);
                    if (result < 0) {
                        return false;
                    }
                    if (result > 0) {
                        allowed = true;
                    }
                }
                return allowed;
            }
            return statements.isObject() && evaluate(action, statements, providerArn, context, version) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private int evaluate(String action, JsonNode statement, String providerArn, Map<String, List<String>> context,
                         String version) {
        if (!actionApplies(statement, action) || !principal(statement.path("Principal"), providerArn)
                || !policyEvaluator.conditionMatches(statement, context, version)) {
            return 0;
        }
        return TrustPolicyStatements.denies(statement) ? -1 : 1;
    }

    /**
     * The request context the trust policy is read with: {@code requestKeys} as given, each claim under its
     * {@code saml:} key, and the session name as {@code sts:RoleSessionName} where the assertion names one.
     */
    private static Map<String, List<String>> context(Map<String, List<String>> claims, String roleSessionName,
                                                     Map<String, List<String>> requestKeys) {
        Map<String, List<String>> context = new HashMap<>(requestKeys);
        claims.forEach((name, values) -> context.put(SAML_KEY_PREFIX + name, values));
        return TrustPolicyStatements.withRoleSessionName(context, roleSessionName);
    }

    private boolean actionApplies(JsonNode statement, String action) {
        JsonNode element = statement.get("Action");
        if (element != null) {
            return action(element, action);
        }
        JsonNode notAction = statement.get("NotAction");
        return notAction != null && !action(notAction, action);
    }

    private boolean action(JsonNode node, String action) {
        if (node.isString()) {
            return matches(JsonNodes.asText(node), action);
        }
        if (node.isArray()) {
            for (JsonNode value : node) {
                if (value.isString() && matches(JsonNodes.asText(value), action)) {
                    return true;
                }
            }
        }
        return false;
    }
    private boolean matches(String pattern, String action) {
        String regex = pattern.replace(".", "\\.").replace("*", ".*").replace("?", ".");
        return action.matches("(?i)^" + regex + "$");
    }
    private boolean principal(JsonNode node, String providerArn) {
        JsonNode federated = node.isObject() ? node.get("Federated") : null;
        if (federated == null) {
            return "*".equals(JsonNodes.asText(node));
        }
        if (federated.isString()) {
            return "*".equals(JsonNodes.asText(federated)) || providerArn.equals(JsonNodes.asText(federated));
        }
        if (federated.isArray()) {
            for (JsonNode value : federated) {
                if (value.isString()
                        && ("*".equals(JsonNodes.asText(value)) || providerArn.equals(JsonNodes.asText(value)))) {
                    return true;
                }
            }
        }
        return false;
    }
}
