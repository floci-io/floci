package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.cognito.CognitoService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;

/** The providers that the users of a backend sign in with, as Better Auth takes them. */
@ApplicationScoped
public class Gen3AuthProviders {

    private static final String COGNITO = "cognito";
    private static final String SECRET = "clientSecret";

    private final CognitoService cognito;
    private final ContainerReachableEndpoint floci;

    @Inject
    public Gen3AuthProviders(CognitoService cognito, ContainerReachableEndpoint floci) {
        this.cognito = cognito;
        this.floci = floci;
    }

    /**
     * Adds the providers of the settings. Called as the account of the branch, whose user pools are those of Floci.
     *
     * @param secrets what the settings refer to as {@code ${env:NAME}}, by the names
     */
    void add(JsonNode settings, Map<String, String> secrets, ObjectNode options, ObjectNode plugins) {
        ObjectNode social = options.putObject("socialProviders");
        ArrayNode generic = plugins.arrayNode();
        // Before a pool of Floci's, since on AWS one named cognito hides the built-in provider of that name.
        settings.path("plugins").path("genericOAuth").path("providers")
                .forEach(provider -> generic.add(resolved(provider, secrets)));
        settings.path("socialProviders").properties().forEach(entry -> {
            ObjectNode provider = resolved(entry.getValue(), secrets);
            if (entry.getKey().equals(COGNITO) && isOwnPool(provider.path("userPoolId").stringValue(""))) {
                generic.add(ownPool(provider));
            } else {
                social.set(entry.getKey(), provider);
            }
        });
        if (!generic.isEmpty()) {
            plugins.putObject("genericOAuth").set("config", generic);
        }
    }

    /** Whether the settings name a user pool that Floci has now. Called as the account of the branch. */
    boolean haveOwnPool(JsonNode settings) {
        JsonNode pool = settings.path("socialProviders").path(COGNITO);
        return pool.isObject() && isOwnPool(pool.path("userPoolId").stringValue(""));
    }

    private static ObjectNode resolved(JsonNode provider, Map<String, String> secrets) {
        ObjectNode resolved = provider.deepCopy().asObject();
        Matcher reference = Gen3AuthSettings.REFERENCE.matcher(resolved.path(SECRET).stringValue(""));
        if (reference.matches()) {
            resolved.put(SECRET, secrets.getOrDefault(reference.group(1), ""));
        }
        return resolved;
    }

    private boolean isOwnPool(String id) {
        try {
            cognito.describeUserPool(id);
            return true;
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    /**
     * A user pool of Floci's under the key of Amazon Cognito. Better Auth's own provider of that name asks the host of
     * the pool on AWS. The browser opens the page of the pool where Floci says it is, and the container asks for the
     * tokens where it reaches Floci.
     */
    private ObjectNode ownPool(ObjectNode provider) {
        String id = provider.path("userPoolId").stringValue("");
        ObjectNode own = provider.objectNode().put("providerId", COGNITO)
                .put("clientId", provider.path("clientId").stringValue(""))
                .put(SECRET, provider.path(SECRET).stringValue(""))
                .put("authorizationUrl", cognito.getAuthorizationEndpoint(id))
                .put("tokenUrl", floci.baseUrl() + "/cognito-idp/oauth2/token");
        ArrayNode scopes = own.putArray("scopes");
        List.of("openid", "profile", "email").forEach(scopes::add);
        return own;
    }
}
