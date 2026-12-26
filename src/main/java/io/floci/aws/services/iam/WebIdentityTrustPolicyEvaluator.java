package io.floci.aws.services.iam;

import io.floci.aws.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Evaluates a role's trust policy for {@code sts:AssumeRoleWithWebIdentity}, matching the
 * {@code Federated} principal and the {@code Condition} block that pins an OIDC subject and
 * audience, and the session name the request passes.
 *
 * <p>Separate from {@link AssumeRolePolicyEvaluator} on purpose. That evaluator serves the
 * {@code sts:AssumeRole} path, hardcodes that action, reads only {@code Principal.AWS}, and ignores
 * conditions — widening it would risk regressing a path that already works. The two are
 * complementary: this one only ever considers federated principals.
 *
 * <p>Condition values are compared with exact, case-sensitive equality rather than
 * {@link IamPolicyEvaluator#globMatches} (which lowercases both operands). An OIDC subject like
 * {@code system:serviceaccount:apps:My-Account} must not match a policy naming {@code my-account}:
 * case-folding here would silently grant a different service account.
 */
@ApplicationScoped
public class WebIdentityTrustPolicyEvaluator {

    private static final Logger LOG = Logger.getLogger(WebIdentityTrustPolicyEvaluator.class);
    private static final String WEB_IDENTITY_ACTION = IamAuthorizedActions.actionFor("sts", "AssumeRoleWithWebIdentity");
    private static final String ROLE_SESSION_NAME_KEY = "sts:RoleSessionName";

    private final ObjectMapper objectMapper;
    private final IamPolicyEvaluator policyEvaluator;

    @Inject
    public WebIdentityTrustPolicyEvaluator(ObjectMapper objectMapper, IamPolicyEvaluator policyEvaluator) {
        this.objectMapper = objectMapper;
        this.policyEvaluator = policyEvaluator;
    }

    /**
     * Returns true if {@code trustPolicyDocument} allows a web-identity token from
     * {@code oidcProviderArn} with the given claim context to assume the role.
     *
     * <p>{@code claims} holds the OIDC condition context keyed <em>without</em> the provider
     * prefix — {@code sub}, {@code aud} — which this evaluator resolves against policy keys of the
     * form {@code <provider-host-and-path>:sub}. {@code roleSessionName} is the request's
     * {@code RoleSessionName}, which a policy reads as {@code sts:RoleSessionName}. {@code roleTags} holds
     * the tags of the role being assumed under the keys the generated table gives its type
     * ({@code aws:ResourceTag/<key>}, {@code iam:ResourceTag/<key>}), which a policy reads on it as on the
     * resource of the request, as AWS includes them when the resource already has tags, beside the
     * source identity the token sets, as {@code sts:SourceIdentity}, and whether the token's roles claim
     * lists the role, as {@code sts:RoleAuthorizedByIdp}. An explicit {@code Deny} wins over any
     * {@code Allow}, per AWS precedence.
     */
    public boolean allows(String trustPolicyDocument, String oidcProviderArn, String issuerKeyPrefix,
                          Map<String, List<String>> claims, String roleSessionName,
                          Map<String, List<String>> roleTags) {
        return allows(WEB_IDENTITY_ACTION, trustPolicyDocument, oidcProviderArn, issuerKeyPrefix, claims,
                roleSessionName, roleTags);
    }

    /**
     * Whether the trust policy lets this token's holder perform {@code action} beside the assume, an action
     * the generated {@code iam-authorized-actions.json} gives it for a value the token sets
     * ({@code sts:SetSourceIdentity}, {@code sts:TagSession}), read on the same document with the same principal
     * and the same conditions as the assume itself.
     */
    public boolean allowsCompanion(String action, String trustPolicyDocument, String oidcProviderArn,
                                   String issuerKeyPrefix, Map<String, List<String>> claims, String roleSessionName,
                                   Map<String, List<String>> roleTags) {
        return allows(action, trustPolicyDocument, oidcProviderArn, issuerKeyPrefix, claims, roleSessionName,
                roleTags);
    }


    private boolean allows(String action, String trustPolicyDocument, String oidcProviderArn,
                           String issuerKeyPrefix, Map<String, List<String>> claims,
                           String roleSessionName, Map<String, List<String>> roleTags) {
        if (trustPolicyDocument == null || trustPolicyDocument.isBlank()) {
            return false;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(trustPolicyDocument);
        } catch (JacksonException e) {
            LOG.warnv("Failed to parse web-identity trust policy: {0}", e.getMessage());
            return false;
        }
        JsonNode statements = root.path("Statement");
        if (!TrustPolicyStatements.wellFormed(statements)) {
            return false;
        }
        Map<String, List<String>> context = context(issuerKeyPrefix, claims, roleSessionName, roleTags);
        String version = JsonNodes.asText(root.path("Version"), null);

        boolean allow = false;
        if (statements.isArray()) {
            for (JsonNode stmt : statements) {
                switch (evaluate(action, stmt, oidcProviderArn, context, version)) {
                    case DENY -> { return false; }
                    case ALLOW -> allow = true;
                    case NO_MATCH -> { }
                }
            }
            return allow;
        }
        if (statements.isObject()) {
            return evaluate(action, statements, oidcProviderArn, context, version) == Match.ALLOW;
        }
        return false;
    }

    private enum Match { ALLOW, DENY, NO_MATCH }

    private Match evaluate(String action, JsonNode stmt, String oidcProviderArn, Map<String, List<String>> context,
                           String version) {
        if (!actionApplies(stmt, action)) {
            return Match.NO_MATCH;
        }
        if (!matchesFederatedPrincipal(stmt.get("Principal"), oidcProviderArn)) {
            return Match.NO_MATCH;
        }
        if (!policyEvaluator.conditionMatches(stmt, context, version)) {
            return Match.NO_MATCH;
        }
        return TrustPolicyStatements.denies(stmt) ? Match.DENY : Match.ALLOW;
    }

    /**
     * True when the statement's action element covers {@code action}, the assume itself or the
     * {@code sts:TagSession} a tagged assume also needs. Action names are case-insensitive in AWS
     * policy documents, and wildcards are honoured.
     */
    private boolean actionApplies(JsonNode stmt, String action) {
        JsonNode element = stmt.get("Action");
        if (element != null) {
            return matchesAction(element, action);
        }
        JsonNode notAction = stmt.get("NotAction");
        if (notAction != null) {
            return !matchesAction(notAction, action);
        }
        return false;
    }

    private boolean matchesAction(JsonNode actionNode, String action) {
        if (actionNode.isString()) {
            return IamPolicyEvaluator.globMatches(JsonNodes.asText(actionNode), action);
        }
        if (actionNode.isArray()) {
            for (JsonNode entry : actionNode) {
                if (entry.isString() && IamPolicyEvaluator.globMatches(JsonNodes.asText(entry), action)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Matches {@code Principal.Federated} against the OIDC provider ARN. Only the federated
     * principal type can match a web-identity caller — an {@code AWS} principal never does.
     */
    private boolean matchesFederatedPrincipal(JsonNode principalNode, String oidcProviderArn) {
        if (principalNode == null || oidcProviderArn == null) {
            return false;
        }
        if (principalNode.isString()) {
            return "*".equals(JsonNodes.asText(principalNode));
        }
        if (!principalNode.isObject()) {
            return false;
        }
        JsonNode federated = principalNode.get("Federated");
        if (federated == null) {
            return false;
        }
        if (federated.isString()) {
            return federatedMatches(JsonNodes.asText(federated), oidcProviderArn);
        }
        if (federated.isArray()) {
            for (JsonNode entry : federated) {
                if (entry.isString() && federatedMatches(JsonNodes.asText(entry), oidcProviderArn)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean federatedMatches(String declared, String oidcProviderArn) {
        return "*".equals(declared) || declared.equals(oidcProviderArn);
    }

    /**
     * The request context the trust policy is read with: the keys given in full ({@code roleTags}: the role's tags,
     * the token's request tags and source identity, and {@code sts:RoleAuthorizedByIdp}), each claim under the issuer's
     * key prefix
     * ({@code <provider-host-and-path>:sub}), and the session name as {@code sts:RoleSessionName}.
     */
    private static Map<String, List<String>> context(String issuerKeyPrefix, Map<String, List<String>> claims,
                                                     String roleSessionName, Map<String, List<String>> roleTags) {
        Map<String, List<String>> context = new HashMap<>(roleTags);
        claims.forEach((name, values) -> context.put(issuerKeyPrefix + ":" + name, values));
        if (roleSessionName != null) {
            context.put(ROLE_SESSION_NAME_KEY, List.of(roleSessionName));
        }
        return context;
    }
}
