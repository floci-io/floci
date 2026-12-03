package io.floci.aws.services.cognito;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cognito.model.IdentityProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

@ApplicationScoped
public class CognitoOidcClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final String GOOGLE_ISSUER = "https://accounts.google.com";

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String googleIssuer;

    @Inject
    public CognitoOidcClient(ObjectMapper objectMapper, EmulatorConfig config) {
        this(defaultHttpClient(), objectMapper, config.services().cognito().googleIssuer());
    }

    CognitoOidcClient(ObjectMapper objectMapper) {
        this(defaultHttpClient(), objectMapper, GOOGLE_ISSUER);
    }

    CognitoOidcClient(ObjectMapper objectMapper, String googleIssuer) {
        this(defaultHttpClient(), objectMapper, googleIssuer);
    }

    CognitoOidcClient(HttpClient httpClient, ObjectMapper objectMapper, String googleIssuer) {
        this.httpClient = httpClient;
        this.objectMapper = objectMapper;
        this.googleIssuer = googleIssuer;
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    IdentityProvider googleProvider(IdentityProvider provider) {
        Map<String, String> details = new LinkedHashMap<>(provider.getProviderDetails());
        details.putAll(googleEndpoints(provider.getProviderName()));
        IdentityProvider resolved = new IdentityProvider();
        resolved.setUserPoolId(provider.getUserPoolId());
        resolved.setProviderName(provider.getProviderName());
        resolved.setProviderType(provider.getProviderType());
        resolved.setProviderDetails(details);
        resolved.setAttributeMapping(provider.getAttributeMapping());
        resolved.setIdpIdentifiers(provider.getIdpIdentifiers());
        resolved.setCreationDate(provider.getCreationDate());
        resolved.setLastModifiedDate(provider.getLastModifiedDate());
        return resolved;
    }

    private Map<String, String> googleEndpoints(String providerName) {
        if (GOOGLE_ISSUER.equals(googleIssuer)) {
            return Map.of("authorize_url", "https://accounts.google.com/o/oauth2/v2/auth",
                    "token_url", "https://oauth2.googleapis.com/token",
                    "attributes_url", "https://openidconnect.googleapis.com/v1/userinfo",
                    "oidc_issuer", GOOGLE_ISSUER);
        }
        validateGoogleIssuer(providerName);
        String discoveryUrl = googleIssuer + (googleIssuer.endsWith("/") ? "" : "/")
                + ".well-known/openid-configuration";
        HttpRequest request = buildRequest(discoveryUrl, providerName, "discovery", builder -> builder
                .header("Accept", "application/json").GET().build());
        JsonNode discovery = send(request, "discovery request");
        if (!googleIssuer.equals(JsonNodes.asText(discovery.path("issuer")))) {
            throw new AwsException("InvalidParameterException", "Identity provider discovery issuer does not match "
                    + "the configured Google issuer", 400);
        }
        Map<String, String> endpoints = new LinkedHashMap<>();
        endpoints.put("authorize_url", discoveryEndpoint(discovery, "authorization_endpoint", providerName));
        endpoints.put("token_url", discoveryEndpoint(discovery, "token_endpoint", providerName));
        endpoints.put("attributes_url", discoveryEndpoint(discovery, "userinfo_endpoint", providerName));
        endpoints.put("oidc_issuer", googleIssuer);
        return endpoints;
    }

    private void validateGoogleIssuer(String providerName) {
        try {
            URI issuer = URI.create(googleIssuer);
            if (issuer.getRawQuery() != null || issuer.getRawFragment() != null || issuer.getUserInfo() != null) {
                throw new IllegalArgumentException("Issuer must not contain query, fragment or user info");
            }
            buildRequest(googleIssuer, providerName, "issuer", builder -> builder.GET().build());
        } catch (IllegalArgumentException exception) {
            throw new AwsException("InvalidParameterException", "Identity provider " + providerName
                    + " has an invalid Google issuer configured", 400);
        }
    }

    private String discoveryEndpoint(JsonNode discovery, String name, String providerName) {
        JsonNode endpoint = discovery.get(name);
        if (endpoint == null || !endpoint.isString() || JsonNodes.asText(endpoint).isBlank()) {
            throw new AwsException("InvalidParameterException", "Identity provider discovery is missing " + name, 400);
        }
        String value = JsonNodes.asText(endpoint);
        buildRequest(value, providerName, name, builder -> builder.GET().build());
        return value;
    }

    public JsonNode exchangeCode(IdentityProvider provider, String code, String redirectUri) {
        String tokenEndpoint = requiredEndpoint(provider, "token_url", "token");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("client_id", requiredProviderDetail(provider, "client_id"));
        String clientSecret = provider.getProviderDetails().get("client_secret");
        if (clientSecret != null && !clientSecret.isBlank()) {
            form.put("client_secret", clientSecret);
        }
        form.put("code", code);
        form.put("redirect_uri", redirectUri);

        HttpRequest request = buildRequest(tokenEndpoint, provider.getProviderName(), "token", builder -> builder
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formEncode(form)))
                .build());
        return send(request, "token exchange");
    }

    public JsonNode fetchClaims(IdentityProvider provider, String accessToken) {
        String claimsEndpoint = requiredEndpoint(provider, "attributes_url", "claims");
        if (accessToken == null || accessToken.isBlank()) {
            throw new AwsException("NotAuthorizedException", "Identity provider did not return an access token", 400);
        }

        HttpRequest request = buildRequest(claimsEndpoint, provider.getProviderName(), "claims", builder -> builder
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + accessToken)
                .GET()
                .build());
        return send(request, "claims request");
    }

    private JsonNode send(HttpRequest request, String operation) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new AwsException("NotAuthorizedException", "Identity provider " + operation + " failed", 400);
            }
            JsonNode responseJson = objectMapper.readTree(response.body());
            if (responseJson == null || !responseJson.isObject()) {
                throw new AwsException("NotAuthorizedException", "Identity provider " + operation
                        + " returned an invalid response", 400);
            }
            return responseJson;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("NotAuthorizedException", "Identity provider " + operation + " was interrupted", 400);
        } catch ( JacksonException |IOException | IllegalArgumentException e) {
            throw new AwsException("NotAuthorizedException", "Identity provider " + operation + " failed", 400);
        }
    }

    private String requiredEndpoint(IdentityProvider provider, String detailName, String endpointName) {
        String endpoint = provider.getProviderDetails().get(detailName);
        if (endpoint == null || endpoint.isBlank()) {
            throw new AwsException("InvalidParameterException", "Identity provider " + provider.getProviderName()
                    + " does not have a " + endpointName + " endpoint configured", 400);
        }
        return endpoint;
    }

    private HttpRequest buildRequest(String endpoint, String providerName, String endpointName,
                                     Function<HttpRequest.Builder, HttpRequest> requestFactory) {
        try {
            URI uri = URI.create(endpoint);
            if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
                throw new IllegalArgumentException("Unsupported URI scheme");
            }
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT);
            return requestFactory.apply(builder);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "Identity provider " + providerName
                    + " has an invalid " + endpointName + " endpoint", 400);
        }
    }

    private String requiredProviderDetail(IdentityProvider provider, String detailName) {
        String value = provider.getProviderDetails().get(detailName);
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidParameterException", "Identity provider " + provider.getProviderName()
                    + " does not have " + detailName + " configured", 400);
        }
        return value;
    }

    private String formEncode(Map<String, String> form) {
        StringBuilder encoded = new StringBuilder();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            if (!encoded.isEmpty()) {
                encoded.append('&');
            }
            encoded.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
            encoded.append('=');
            encoded.append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return encoded.toString();
    }
}
