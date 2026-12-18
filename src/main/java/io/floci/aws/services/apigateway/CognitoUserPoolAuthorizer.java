package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.model.Authorizer;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.cognito.CognitoService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Verifies Cognito user-pool tokens for REST execute-api methods. */
@ApplicationScoped
public class CognitoUserPoolAuthorizer {

    public enum Failure {
        UNAUTHORIZED
    }

    public record Result(Failure failure, String principalId, Map<String, Object> context) {}

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private final ApiGatewayService apiGatewayService;
    private final CognitoService cognitoService;

    @Inject
    public CognitoUserPoolAuthorizer(ApiGatewayService apiGatewayService, CognitoService cognitoService) {
        this.apiGatewayService = apiGatewayService;
        this.cognitoService = cognitoService;
    }

    public Result authorize(String region, String apiId, MethodConfig method, HttpHeaders headers) {
        if (method.getAuthorizerId() == null) {
            return new Result(Failure.UNAUTHORIZED, null, null);
        }
        try {
            Authorizer authorizer = apiGatewayService.getAuthorizer(region, apiId, method.getAuthorizerId());
            List<String> providerArns = authorizer.getProviderARNs();
            if (providerArns == null || providerArns.isEmpty()) {
                return new Result(Failure.UNAUTHORIZED, null, null);
            }
            String identitySource = authorizer.getIdentitySource();
            if (identitySource == null || !identitySource.startsWith("method.request.header.")) {
                return new Result(Failure.UNAUTHORIZED, null, null);
            }
            String headerName = identitySource.substring("method.request.header.".length());
            String authorization = headers.getHeaderString(headerName);
            if (authorization == null || authorization.isBlank()) {
                return new Result(Failure.UNAUTHORIZED, null, null);
            }
            String token = authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                    ? authorization.substring(7).trim() : authorization.trim();
            CognitoService.VerifiedApiGatewayToken verified = cognitoService.verifyApiGatewayToken(token);
            String verifiedPoolArn = cognitoService.describeUserPool(verified.poolId()).getArn();
            if (!providerArns.contains(verifiedPoolArn)) {
                return new Result(Failure.UNAUTHORIZED, null, null);
            }
            // Without authorizationScopes API Gateway expects an ID token, so an access token is refused.
            // With scopes it is the other way round: the access token must carry one of them.
            // AWS answers 401, not 403, in both cases.
            List<String> requiredScopes = method.getAuthorizationScopes();
            boolean scoped = requiredScopes != null && !requiredScopes.isEmpty();
            if (!scoped) {
                if (!"id".equals(verified.tokenUse())) {
                    return new Result(Failure.UNAUTHORIZED, null, null);
                }
            } else {
                if (!"access".equals(verified.tokenUse())) {
                    return new Result(Failure.UNAUTHORIZED, null, null);
                }
                Set<String> granted = new HashSet<>();
                Object scopeClaim = verified.claims().get("scope");
                if (scopeClaim instanceof String value) {
                    granted.addAll(Arrays.asList(value.trim().split("\\s+")));
                }
                if (requiredScopes.stream().noneMatch(granted::contains)) {
                    return new Result(Failure.UNAUTHORIZED, null, null);
                }
            }
            String principalId = String.valueOf(verified.claims().getOrDefault("sub", "unknown"));
            Map<String, Object> claims = new LinkedHashMap<>(verified.claims());
            claims.replaceAll((key, value) -> value instanceof List<?> items
                    ? items.stream().map(CognitoUserPoolAuthorizer::listItemText).collect(Collectors.joining(","))
                    : value);
            return new Result(null, principalId, Map.of("claims", claims));
        } catch (AwsException e) {
            return new Result(Failure.UNAUTHORIZED, null, null);
        }
    }

    /** An object in a list claim, such as an entry of {@code identities}, reaches the integration as JSON text. */
    private static String listItemText(Object item) {
        return item instanceof Map<?, ?> ? JSON.writeValueAsString(item) : String.valueOf(item);
    }
}
