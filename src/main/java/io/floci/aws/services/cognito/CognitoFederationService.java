package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cognito.model.CognitoAuthorizationCode;
import io.floci.aws.services.cognito.model.CognitoAuthorizationTransaction;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.IdentityProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@ApplicationScoped
public class CognitoFederationService {

    private static final Duration TRANSACTION_LIFETIME = Duration.ofMinutes(5);
    private static final Duration AUTHORIZATION_CODE_LIFETIME = Duration.ofMinutes(5);
    private static final String OIDC_PROVIDER_TYPE = "OIDC";

    private final CognitoService cognitoService;
    private final CognitoFederationStateStore stateStore;
    private final CognitoOidcClient oidcClient;
    private final Clock clock;

    @Inject
    public CognitoFederationService(CognitoService cognitoService, CognitoFederationStateStore stateStore,
                                    CognitoOidcClient oidcClient, Clock clock) {
        this.cognitoService = cognitoService;
        this.stateStore = stateStore;
        this.oidcClient = oidcClient;
        this.clock = clock;
    }

    /** Grants exactly the requested {@code scopes}. */
    public String beginAuthorization(String userPoolId, String clientId, String redirectUri, List<String> scopes,
                                     String nonce, String providerName) {
        return beginAuthorization(userPoolId, clientId, redirectUri, scopes, scopes, nonce, providerName, null, null);
    }

    /**
     * @param requestedScopes the scopes the authorization request named, which the provider is asked
     *                        for when it has no {@code authorize_scopes}
     * @param grantedScopes   the scopes Cognito granted the request, which the transaction and then
     *                        the authorization code keep; they never reach the provider
     * @param codeChallenge   the relying party's S256 PKCE challenge, or null. It stays with Cognito:
     *                        the relying party proves it at Cognito's token endpoint, not the provider's.
     */
    public String beginAuthorization(String userPoolId, String clientId, String redirectUri,
                                     List<String> requestedScopes, List<String> grantedScopes, String nonce,
                                     String providerName, String relyingPartyState, String codeChallenge) {
        IdentityProvider stored = cognitoService.describeIdentityProvider(userPoolId, providerName);
        if (CognitoSamlProtocol.PROVIDER_TYPE.equals(stored.getProviderType())) {
            return beginSamlAuthorization(stored, clientId, redirectUri, grantedScopes, nonce,
                    relyingPartyState, codeChallenge);
        }
        IdentityProvider provider = federationProvider(userPoolId, providerName);
        String authorizeEndpoint = requiredProviderDetail(provider, "authorize_url", "authorize endpoint");
        String providerClientId = requiredProviderDetail(provider, "client_id", "client_id");
        validateAuthorizeEndpoint(authorizeEndpoint, provider.getProviderName());
        Instant expiresAt = clock.instant().plus(TRANSACTION_LIFETIME);
        CognitoAuthorizationTransaction transaction = new CognitoAuthorizationTransaction(userPoolId, clientId,
                redirectUri, grantedScopes, nonce, providerName, relyingPartyState, codeChallenge,
                provider.getProviderDetails(), expiresAt);
        String state = stateStore.putTransaction(transaction);

        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("response_type", "code");
        parameters.put("client_id", providerClientId);
        parameters.put("redirect_uri", cognitoService.getIdentityProviderCallbackEndpoint(userPoolId));
        parameters.put("scope", providerScopes(provider, requestedScopes));
        parameters.put("state", state);
        if (nonce != null && !nonce.isBlank()) {
            parameters.put("nonce", nonce);
        }
        return appendQuery(authorizeEndpoint, parameters);
    }

    public String completeAuthorization(String state, String providerCode) {
        CognitoAuthorizationTransaction transaction = stateStore.consumeTransaction(state)
                .orElseThrow(() -> new AwsException("InvalidParameterException", "Invalid federation state", 400));
        return completeAuthorization(transaction, providerCode);
    }

    String completeAuthorization(CognitoAuthorizationTransaction transaction, String providerCode) {
        IdentityProvider provider = transactionProvider(transaction);
        String providerCallback = cognitoService.getIdentityProviderCallbackEndpoint(transaction.userPoolId());
        JsonNode tokenResponse = oidcClient.exchangeCode(provider, providerCode, providerCallback);
        String accessToken = requiredText(tokenResponse, "access_token", "access token");
        JsonNode claims = oidcClient.fetchClaims(provider, accessToken);
        String subject = requiredText(claims, "sub", "subject");
        String issuer = optionalText(claims, "iss");
        CognitoUser user = cognitoService.provisionFederatedUser(transaction.userPoolId(), provider,
                subject, issuer, mapAttributes(provider, claims), transaction.clientId());
        Instant signedInAt = clock.instant();
        CognitoAuthorizationCode authorizationCode = new CognitoAuthorizationCode(
                transaction.userPoolId(), transaction.clientId(), user.getUsername(), transaction.redirectUri(),
                transaction.scopes(), transaction.nonce(), transaction.codeChallenge(),
                signedInAt, signedInAt.plus(AUTHORIZATION_CODE_LIFETIME));
        return stateStore.putAuthorizationCode(authorizationCode);
    }

    /**
     * Sends the browser to the SAML provider's sign-in endpoint with an {@code AuthnRequest} whose
     * id is derived from the transaction's state, which also travels as the {@code RelayState}.
     */
    private String beginSamlAuthorization(IdentityProvider provider, String clientId, String redirectUri,
                                          List<String> grantedScopes, String nonce, String relyingPartyState,
                                          String codeChallenge) {
        String userPoolId = provider.getUserPoolId();
        CognitoSamlProtocol.Metadata metadata = CognitoSamlProtocol.metadata(provider.getProviderDetails(),
                provider.getProviderName());
        Instant now = clock.instant();
        CognitoAuthorizationTransaction transaction = new CognitoAuthorizationTransaction(userPoolId, clientId,
                redirectUri, grantedScopes, nonce, provider.getProviderName(), relyingPartyState, codeChallenge,
                now.plus(TRANSACTION_LIFETIME));
        String state = stateStore.putTransaction(transaction);
        return CognitoSamlProtocol.authnRequestUrl(metadata, provider.getProviderName(), userPoolId,
                CognitoSamlProtocol.requestId(state), cognitoService.getSamlResponseEndpoint(userPoolId), state, now);
    }

    /**
     * Verifies the provider's {@code SAMLResponse} for the transaction its {@code RelayState} named,
     * reconciles the user its {@code NameID} identifies, and issues the authorization code the
     * relying party redeems at the token endpoint.
     */
    String completeSamlAuthorization(CognitoAuthorizationTransaction transaction, String relayState,
                                     String samlResponse) {
        IdentityProvider provider = cognitoService.describeIdentityProvider(transaction.userPoolId(),
                transaction.providerName());
        if (!CognitoSamlProtocol.PROVIDER_TYPE.equals(provider.getProviderType())) {
            throw new AwsException("InvalidParameterException", "Identity provider " + provider.getProviderName()
                    + " must have ProviderType SAML", 400);
        }
        CognitoSamlProtocol.Metadata metadata = CognitoSamlProtocol.metadata(provider.getProviderDetails(),
                provider.getProviderName());
        CognitoSamlProtocol.Assertion assertion = CognitoSamlProtocol.verify(samlResponse, metadata,
                transaction.userPoolId(), CognitoSamlProtocol.requestId(relayState),
                cognitoService.getSamlResponseEndpoint(transaction.userPoolId()), clock.instant());
        Map<String, String> attributes = new LinkedHashMap<>();
        for (Map.Entry<String, String> mapping : provider.getAttributeMapping().entrySet()) {
            List<String> values = assertion.attributes().get(mapping.getValue());
            if (values != null && !values.isEmpty()) {
                attributes.put(mapping.getKey(), CognitoSamlProtocol.mappedValue(values));
            }
        }
        CognitoUser user = cognitoService.provisionFederatedUser(transaction.userPoolId(), provider,
                assertion.nameId(), assertion.issuer(), attributes, transaction.clientId());
        Instant signedInAt = clock.instant();
        CognitoAuthorizationCode authorizationCode = new CognitoAuthorizationCode(
                transaction.userPoolId(), transaction.clientId(), user.getUsername(), transaction.redirectUri(),
                transaction.scopes(), transaction.nonce(), transaction.codeChallenge(),
                signedInAt, signedInAt.plus(AUTHORIZATION_CODE_LIFETIME));
        return stateStore.putAuthorizationCode(authorizationCode);
    }

    private IdentityProvider transactionProvider(CognitoAuthorizationTransaction transaction) {
        IdentityProvider stored = cognitoService.describeIdentityProvider(transaction.userPoolId(),
                transaction.providerName());
        if ("Google".equals(stored.getProviderType())) {
            if (transaction.providerDetails() != null && !transaction.providerDetails().isEmpty()) {
                Map<String, String> details = new LinkedHashMap<>(stored.getProviderDetails());
                details.putAll(transaction.providerDetails());
                IdentityProvider resolved = new IdentityProvider();
                resolved.setUserPoolId(stored.getUserPoolId());
                resolved.setProviderName(stored.getProviderName());
                resolved.setProviderType(stored.getProviderType());
                resolved.setProviderDetails(details);
                resolved.setAttributeMapping(stored.getAttributeMapping());
                resolved.setIdpIdentifiers(stored.getIdpIdentifiers());
                resolved.setCreationDate(stored.getCreationDate());
                resolved.setLastModifiedDate(stored.getLastModifiedDate());
                return resolved;
            }
            return oidcClient.googleProvider(stored);
        }
        if (!OIDC_PROVIDER_TYPE.equals(stored.getProviderType())) {
            throw new AwsException("InvalidParameterException", "Identity provider " + stored.getProviderName()
                    + " must have ProviderType OIDC or Google", 400);
        }
        return stored;
    }

    private Map<String, String> mapAttributes(IdentityProvider provider, JsonNode claims) {
        Map<String, String> attributes = new LinkedHashMap<>();
        for (Map.Entry<String, String> mapping : provider.getAttributeMapping().entrySet()) {
            JsonNode claim = claims.get(mapping.getValue());
            if (claim != null && !claim.isNull() && claim.isValueNode()) {
                attributes.put(mapping.getKey(), JsonNodes.asText(claim));
            }
        }
        return attributes;
    }

    private String providerScopes(IdentityProvider provider, List<String> scopes) {
        String configuredScopes = provider.getProviderDetails().get("authorize_scopes");
        return configuredScopes != null && !configuredScopes.isBlank()
                ? configuredScopes : String.join(" ", scopes);
    }

    private String requiredText(JsonNode json, String fieldName, String description) {
        String value = optionalText(json, fieldName);
        if (value == null) {
            throw new AwsException("InvalidParameterException", "Identity provider response is missing " + description, 400);
        }
        return value;
    }

    private String optionalText(JsonNode json, String fieldName) {
        if (json == null) {
            return null;
        }
        JsonNode value = json.get(fieldName);
        if (value == null || value.isNull() || !value.isValueNode() || JsonNodes.asText(value).isBlank()) {
            return null;
        }
        return JsonNodes.asText(value);
    }

    private String requiredProviderDetail(IdentityProvider provider, String detailName, String description) {
        String value = provider.getProviderDetails().get(detailName);
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidParameterException", "Identity provider " + provider.getProviderName()
                    + " does not have a " + description + " configured", 400);
        }
        return value;
    }

    private IdentityProvider federationProvider(String userPoolId, String providerName) {
        IdentityProvider provider = cognitoService.describeIdentityProvider(userPoolId, providerName);
        if ("Google".equals(provider.getProviderType())) {
            return oidcClient.googleProvider(provider);
        }
        if (!OIDC_PROVIDER_TYPE.equals(provider.getProviderType())) {
            throw new AwsException("InvalidParameterException", "Identity provider " + provider.getProviderName()
                    + " must have ProviderType OIDC or Google", 400);
        }
        return provider;
    }

    private void validateAuthorizeEndpoint(String endpoint, String providerName) {
        try {
            URI uri = URI.create(endpoint);
            if (!uri.isAbsolute()) {
                throw new IllegalArgumentException("URI must be absolute");
            }
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "Identity provider " + providerName
                    + " has an invalid authorize endpoint", 400);
        }
    }

    private String appendQuery(String endpoint, Map<String, String> parameters) {
        StringBuilder result = new StringBuilder(endpoint);
        result.append(endpoint.contains("?") ? '&' : '?');
        boolean first = true;
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            if (!first) {
                result.append('&');
            }
            result.append(URLEncoder.encode(parameter.getKey(), StandardCharsets.UTF_8));
            result.append('=');
            result.append(URLEncoder.encode(parameter.getValue(), StandardCharsets.UTF_8));
            first = false;
        }
        return result.toString();
    }
}
